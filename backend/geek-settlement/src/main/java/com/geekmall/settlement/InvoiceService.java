package com.geekmall.settlement;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

@Service
class InvoiceService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TradeInvoiceClient trade;
    private final TransactionTemplate tx;
    private final InvoiceAdjustments adjustments;

    InvoiceService(JdbcTemplate jdbc, ObjectMapper mapper, TradeInvoiceClient trade,
                   PlatformTransactionManager transactionManager, InvoiceAdjustments adjustments) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.trade = trade;
        this.tx = new TransactionTemplate(transactionManager);
        this.adjustments = adjustments;
    }

    @Transactional(propagation = Propagation.NEVER)
    public List<TradeInvoiceClient.Eligibility> eligibility(long buyer, String orderNo) {
        var rows = tradeEligibility(orderNo, buyer);
        if (legacyOrder(orderNo)) return rows.stream().map(row -> row.blocked("LEGACY_REVIEW_REQUIRED")).toList();
        var fenced = new HashSet<>(jdbc.queryForList("""
                SELECT fenced_sub_order_no FROM invoice_application
                WHERE user_id=? AND order_no=? AND fenced_sub_order_no IS NOT NULL
                """, String.class, buyer, orderNo));
        return rows.stream().map(row -> fenced.contains(row.subOrderNo()) ? row.blocked("ALREADY_CLAIMED") : row).toList();
    }

    @Transactional(propagation = Propagation.NEVER)
    public ApplicationView apply(long buyer, String idempotencyKey, InvoiceController.Apply body) {
        byte[] key = idempotencyKey.getBytes(StandardCharsets.UTF_8);
        if (idempotencyKey.isBlank() || key.length > 128) throw new BusinessException("ST40012", "无效的幂等键");

        String requestedSuborder = body.subOrderNo();
        if (requestedSuborder != null && requestedSuborder.isBlank()) throw conflict("必须选择有效的子订单");
        BigDecimal assertion = assertedAmount(body.amount());
        Application application = byKey(buyer, key);
        if (application == null) {
            try {
                var eligible = select(buyer, body.orderNo(), requestedSuborder);
                if (assertion != null && assertion.compareTo(eligible.eligibleAmount()) != 0) throw amountConflict();
                application = tx.execute(status -> stage(buyer, key, body, assertion, eligible));
            } catch (DuplicateKeyException duplicate) {
                application = byKey(buyer, key);
                if (application == null) throw conflict("子订单已有发票申请");
            } catch (BusinessException rejected) {
                // A concurrent request may have staged or claimed the invoice during eligibility lookup.
                application = byKey(buyer, key);
                if (application == null) throw rejected;
            }
        }

        if (!application.view().orderNo().equals(body.orderNo()) || application.titleId() != body.titleId()
                || !Objects.equals(application.requestedSuborder(), requestedSuborder)
                || !Objects.equals(application.assertion(), assertion)) {
            throw conflict("同一幂等键的申请参数不一致");
        }
        if ("REQUESTED".equals(application.view().status())) application = claim(buyer, application);
        if ("FAILED".equals(application.view().status())) {
            throw new BusinessException(application.failureCode(), application.failureMessage());
        }
        return application.view();
    }

    private Application claim(long buyer, Application application) {
        ApplicationView view = application.view();
        BigDecimal claimed;
        try {
            claimed = trade.claim(view.applicationNo(), view.orderNo(), view.subOrderNo(), buyer, view.merchantId());
        } catch (TradeInvoiceClient.Rejected rejected) {
            return tx.execute(status -> finish(view.applicationNo(), null, rejected.asBusinessException(), true));
        }
        if (application.assertion() != null && claimed.compareTo(application.assertion()) != 0) {
            // Trade already owns the claim. Retain the fence for reconciliation.
            return tx.execute(status -> finish(view.applicationNo(), null, amountConflict(), false));
        }
        return tx.execute(status -> finish(view.applicationNo(), claimed, null, false));
    }

    private Application stage(long buyer, byte[] key, InvoiceController.Apply body, BigDecimal assertion,
                              TradeInvoiceClient.Eligibility eligible) {
        if (legacyOrder(body.orderNo())) throw conflict("历史发票申请需人工核对");
        String snapshot = jdbc.query("""
                SELECT title_type,title,tax_no FROM invoice_title WHERE id=? AND user_id=? AND status='ACTIVE' FOR UPDATE
                """, rs -> rs.next() ? titleSnapshot(rs) : null, body.titleId(), buyer);
        if (snapshot == null) throw new BusinessException("ST40412", "发票抬头不存在或已停用");
        long id = DistributedId.next();
        String no = "IV" + id;
        jdbc.update("""
                INSERT INTO invoice_application(id,application_no,user_id,order_no,sub_order_no,merchant_id,title_id,
                    amount,currency,status,legacy,title_snapshot,idempotency_key,request_sub_order_no,asserted_amount,
                    fenced_sub_order_no,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,'REQUESTED',FALSE,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, no, buyer, body.orderNo(), eligible.subOrderNo(), eligible.merchantId(), body.titleId(),
                eligible.eligibleAmount(), eligible.currency(), snapshot, key, body.subOrderNo(), assertion, eligible.subOrderNo());
        return byNumber(no);
    }

    private Application finish(String no, BigDecimal amount, BusinessException failure, boolean releaseFence) {
        adjustments.lock(no);
        Application application = byNumber(no);
        if (!"REQUESTED".equals(application.view().status())) return application;
        if (failure != null) {
            jdbc.update("""
                    UPDATE invoice_application SET status='FAILED', failure_code=?, failure_message=?,
                        fenced_sub_order_no=CASE WHEN ? THEN NULL ELSE fenced_sub_order_no END,
                        updated_at=CURRENT_TIMESTAMP WHERE application_no=?
                    """, failure.code(), failure.getMessage(), releaseFence, no);
        } else {
            jdbc.update("""
                    UPDATE invoice_application SET status='ISSUED', amount=?, remaining_amount=?, updated_at=CURRENT_TIMESTAMP
                    WHERE application_no=?
                    """, amount, amount, no);
            adjustments.applyPending(no);
        }
        return byNumber(no);
    }

    private TradeInvoiceClient.Eligibility select(long buyer, String orderNo, String suborder) {
        var rows = tradeEligibility(orderNo, buyer);
        if (legacyOrder(orderNo)) throw conflict("历史发票申请需人工核对");
        if (suborder == null && rows.size() != 1) throw conflict("请选择要开票的子订单");
        var selected = suborder == null ? rows.getFirst() : rows.stream().filter(row -> suborder.equals(row.subOrderNo()))
                .findFirst().orElseThrow(() -> new BusinessException("ST40411", "订单或子订单不存在"));
        if (!selected.eligible()) throw conflict("子订单当前不可开票");
        return selected;
    }

    private List<TradeInvoiceClient.Eligibility> tradeEligibility(String orderNo, long buyer) {
        try {
            return trade.eligibility(orderNo, buyer);
        } catch (TradeInvoiceClient.Rejected rejected) {
            throw rejected.asBusinessException();
        }
    }

    private boolean legacyOrder(String orderNo) {
        return Boolean.TRUE.equals(jdbc.query("""
                SELECT 1 FROM invoice_application WHERE order_no=? AND legacy=TRUE LIMIT 1
                """, ResultSet::next, orderNo));
    }

    private String titleSnapshot(ResultSet rs) throws SQLException {
        try {
            return mapper.writeValueAsString(new Title(rs.getString("title_type"), rs.getString("title"), rs.getString("tax_no")));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize invoice title", e);
        }
    }

    private Application byKey(long buyer, byte[] key) {
        return jdbc.query("SELECT * FROM invoice_application WHERE user_id=? AND idempotency_key=?",
                rs -> rs.next() ? application(rs) : null, buyer, key);
    }

    private Application byNumber(String no) {
        return jdbc.query("SELECT * FROM invoice_application WHERE application_no=?",
                rs -> rs.next() ? application(rs) : null, no);
    }

    List<ApplicationView> mine(long buyer) {
        return jdbc.query("""
                SELECT * FROM invoice_application WHERE user_id=? ORDER BY created_at DESC,id DESC LIMIT 50
                """, (rs, n) -> view(rs), buyer);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page queue(int page, int size) {
        if (page < 1 || size < 1 || size > 100) throw new BusinessException("ST40013", "无效的分页参数");
        var rows = jdbc.query("SELECT * FROM invoice_application ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?",
                (rs, n) -> view(rs), size, ((long) page - 1) * size);
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM invoice_application", Long.class);
        return new Page(page, size, total, rows);
    }

    private static Application application(ResultSet rs) throws SQLException {
        return new Application(view(rs), rs.getLong("title_id"), rs.getString("request_sub_order_no"),
                rs.getBigDecimal("asserted_amount"), rs.getString("failure_code"), rs.getString("failure_message"));
    }

    private static ApplicationView view(ResultSet rs) throws SQLException {
        return new ApplicationView(rs.getString("application_no"), rs.getString("order_no"), rs.getString("sub_order_no"),
                rs.getObject("merchant_id", Long.class), rs.getBigDecimal("amount"), rs.getString("currency"),
                rs.getString("status"), "SIMULATED", rs.getBoolean("legacy"), rs.getBigDecimal("remaining_amount"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static BigDecimal assertedAmount(BigDecimal amount) {
        if (amount == null) return null;
        try {
            BigDecimal value = amount.setScale(2);
            if (value.signum() <= 0 || value.precision() > 18) throw amountConflict();
            return value;
        } catch (ArithmeticException e) {
            throw amountConflict();
        }
    }

    private static BusinessException amountConflict() {
        return conflict("申请金额与交易服务确认的金额不符");
    }

    private static BusinessException conflict(String detail) {
        return new BusinessException("ST40912", detail);
    }

    record ApplicationView(String applicationNo, String orderNo, String subOrderNo, Long merchantId, BigDecimal amount,
                           String currency, String status, String provider, boolean legacy, BigDecimal remainingAmount,
                           Instant createdAt) {}
    record Page(int page, int size, long total, List<ApplicationView> rows) {}
    private record Application(ApplicationView view, long titleId, String requestedSuborder, BigDecimal assertion,
                               String failureCode, String failureMessage) {}
    private record Title(String type, String title, String taxNo) {}
}
