package com.geekmall.settlement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
class SettlementController {
    static final ZoneId BIZ_ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final String internalKey;
    private final BigDecimal defaultRate;
    private final AnalyticsDailyCarryJob analyticsDailyCarryJob;
    private final TransactionTemplate tx;
    private final Clock clock;

    @Autowired
    SettlementController(JdbcTemplate jdbc, ObjectMapper mapper,
                         AnalyticsDailyCarryJob analyticsDailyCarryJob,
                         PlatformTransactionManager txManager,
                         @Value("${geek.internal-key}") String internalKey,
                         @Value("${geek.commission-rate:0.05}") BigDecimal defaultRate) {
        this(jdbc, mapper, analyticsDailyCarryJob, txManager, internalKey, defaultRate, Clock.system(BIZ_ZONE));
    }

    SettlementController(JdbcTemplate jdbc, ObjectMapper mapper,
                         AnalyticsDailyCarryJob analyticsDailyCarryJob,
                         String internalKey,
                         BigDecimal defaultRate) {
        this(jdbc, mapper, analyticsDailyCarryJob,
                new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())),
                internalKey, defaultRate, Clock.system(BIZ_ZONE));
    }

    SettlementController(JdbcTemplate jdbc, ObjectMapper mapper,
                         AnalyticsDailyCarryJob analyticsDailyCarryJob,
                         String internalKey,
                         BigDecimal defaultRate,
                         Clock clock) {
        this(jdbc, mapper, analyticsDailyCarryJob,
                new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())),
                internalKey, defaultRate, clock);
    }

    private SettlementController(JdbcTemplate jdbc, ObjectMapper mapper,
                                 AnalyticsDailyCarryJob analyticsDailyCarryJob,
                                 PlatformTransactionManager txManager,
                                 String internalKey,
                                 BigDecimal defaultRate,
                                 Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.analyticsDailyCarryJob = analyticsDailyCarryJob;
        this.tx = new TransactionTemplate(txManager);
        this.internalKey = internalKey;
        this.defaultRate = defaultRate;
        this.clock = clock;
    }

    @PostMapping("/internal/settlement/order-completed")
    @Transactional
    ApiResponse<Map<String, Object>> orderCompleted(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                                                    @Valid @RequestBody OrderCompleted body,
                                                    HttpServletRequest r) {
        requireInternal(key);
        lockOrderItem(body.orderItemId());
        BigDecimal rate = resolveRate(body.merchantId());
        BigDecimal commission = SettlementCalculator.commission(body.income(), rate);
        long id = DistributedId.next();
        Instant now = clock.instant();
        LocalDate bizDate = body.metricDate() != null ? body.metricDate() : currentBizDate();
        if (!jdbc.queryForList("SELECT id FROM settlement_pending_item WHERE order_item_id=? FOR UPDATE", body.orderItemId()).isEmpty()) {
            return ok(Map.of("status", "IDEMPOTENT", "orderItemId", body.orderItemId()), r);
        }
        BigDecimal rawRefund = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM settlement_refund_application WHERE order_item_id=?
                """, BigDecimal.class, body.orderItemId());
        BigDecimal refund = SettlementCalculator.applyRefund(BigDecimal.ZERO, rawRefund, body.income());
        String status = refund.signum() > 0 && refund.compareTo(body.income()) >= 0 ? "REFUNDED" : "PENDING";
        jdbc.update("""
                INSERT INTO settlement_pending_item(id,merchant_id,user_id,order_no,order_item_id,income,commission,refund_amount,status,metric_date,data_source,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,'LIVE',?,?)
                """, id, body.merchantId(), body.userId(), body.orderNo(), body.orderItemId(), body.income(), commission,
                refund, status, Date.valueOf(bizDate), Timestamp.from(now), Timestamp.from(now));
        recomputeLiveDailyMetrics(bizDate);
        return ok(Map.of("pendingId", id, "commission", commission, "status", status, "metricDate", bizDate.toString()), r);
    }

    @PostMapping("/internal/settlement/refund")
    ApiResponse<Map<String, Object>> refundAffect(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                                                  @Valid @RequestBody RefundBody body,
                                                  HttpServletRequest r) {
        requireInternal(key);
        return ok(tx.execute(s -> refundAffectInternal(body)), r);
    }

    private Map<String, Object> refundAffectInternal(RefundBody body) {
        lockOrderItem(body.orderItemId());
        String aftersaleNo = body.aftersaleNo() == null || body.aftersaleNo().isBlank()
                ? null
                : body.aftersaleNo().trim();

        Map<String, Object> idempotent = checkExistingRefundApplication(body.refundNo(), body.orderItemId(), body.refundAmount(), aftersaleNo);
        if (idempotent != null) {
            return idempotent;
        }

        LocalDate bizDate = body.metricDate() != null ? body.metricDate() : currentBizDate();
        Instant now = clock.instant();
        try {
            jdbc.update("""
                    INSERT INTO settlement_refund_application(refund_no,order_item_id,amount,aftersale_no,metric_date,data_source,created_at)
                    VALUES(?,?,?,?,?,'LIVE',?)
                    """, body.refundNo(), body.orderItemId(), body.refundAmount(), aftersaleNo, Date.valueOf(bizDate), Timestamp.from(now));
        } catch (DuplicateKeyException e) {
            Map<String, Object> raceReplay = checkExistingRefundApplication(body.refundNo(), body.orderItemId(), body.refundAmount(), aftersaleNo);
            if (raceReplay != null) {
                return raceReplay;
            }
            throw new BusinessException("ST40904", "退款编号或售后单已用于其他请求");
        }

        var rows = jdbc.queryForList("SELECT * FROM settlement_pending_item WHERE order_item_id=? FOR UPDATE", body.orderItemId());
        recomputeLiveDailyMetrics(bizDate);
        if (rows.isEmpty()) {
            return Map.of("status", "RECORDED", "orderItemId", body.orderItemId());
        }
        Map<String, Object> row = rows.getFirst();
        BigDecimal income = (BigDecimal) row.get("income");
        BigDecimal current = (BigDecimal) row.get("refund_amount");
        BigDecimal next = SettlementCalculator.applyRefund(current, body.refundAmount(), income);
        BigDecimal delta = next.subtract(current);
        String status = String.valueOf(row.get("status"));
        if ("SETTLED".equals(status)) {
            updateStatementRefund(body.orderItemId(), body.refundNo(), delta);
        } else if (next.compareTo(income) >= 0) {
            status = "REFUNDED";
        }
        jdbc.update("UPDATE settlement_pending_item SET refund_amount=?, status=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                next, status, row.get("id"));
        return Map.of("orderItemId", body.orderItemId(), "refundAmount", next, "status", status);
    }

    private Map<String, Object> checkExistingRefundApplication(String refundNo, long orderItemId,
                                                               BigDecimal refundAmount, String aftersaleNo) {
        var previous = jdbc.queryForList("""
                SELECT refund_no,order_item_id,amount,aftersale_no FROM settlement_refund_application WHERE refund_no=? FOR UPDATE
                """, refundNo);
        if (!previous.isEmpty()) {
            var applied = previous.getFirst();
            long appliedItem = ((Number) applied.get("order_item_id")).longValue();
            BigDecimal appliedAmount = (BigDecimal) applied.get("amount");
            String appliedAftersale = applied.get("aftersale_no") == null ? null : String.valueOf(applied.get("aftersale_no"));
            if (appliedItem != orderItemId
                    || appliedAmount.compareTo(refundAmount) != 0
                    || (aftersaleNo != null && appliedAftersale != null && !aftersaleNo.equals(appliedAftersale))) {
                throw new BusinessException("ST40904", "退款编号已用于其他请求");
            }
            return Map.of("status", "IDEMPOTENT", "orderItemId", orderItemId);
        }
        if (aftersaleNo != null) {
            var byAftersale = jdbc.queryForList("""
                    SELECT refund_no,order_item_id,amount FROM settlement_refund_application
                    WHERE aftersale_no=? AND order_item_id=? FOR UPDATE
                    """, aftersaleNo, orderItemId);
            if (!byAftersale.isEmpty()) {
                var applied = byAftersale.getFirst();
                BigDecimal appliedAmount = (BigDecimal) applied.get("amount");
                if (appliedAmount.compareTo(refundAmount) != 0) {
                    throw new BusinessException("ST40904", "售后退款记录金额不一致");
                }
                return Map.of("status", "IDEMPOTENT", "orderItemId", orderItemId);
            }
        }
        return null;
    }

    private void lockOrderItem(long itemId) {
        jdbc.update("""
                INSERT INTO settlement_order_item_lock(order_item_id) VALUES(?)
                ON DUPLICATE KEY UPDATE order_item_id=order_item_id
                """, itemId);
        jdbc.queryForList("SELECT order_item_id FROM settlement_order_item_lock WHERE order_item_id=? FOR UPDATE", itemId);
    }

    private void updateStatementRefund(long itemId, String refundNo, BigDecimal delta) {
        var statements = jdbc.queryForList("""
                SELECT s.id,s.income,s.commission,s.refund,s.adjustment
                FROM settlement_statement s JOIN settlement_statement_item i ON i.statement_id=s.id
                WHERE i.source_type='ORDER_ITEM' AND i.source_id=? FOR UPDATE
                """, String.valueOf(itemId));
        if (statements.isEmpty()) {
            return;
        }
        Map<String, Object> statement = statements.getFirst();
        long statementId = ((Number) statement.get("id")).longValue();
        if (!jdbc.queryForList(
                "SELECT id FROM settlement_statement_item WHERE source_type='REFUND' AND source_id=? FOR UPDATE",
                refundNo).isEmpty()) {
            return;
        }
        if (delta.signum() > 0) {
            try {
                jdbc.update(
                        "INSERT INTO settlement_statement_item(id,statement_id,source_type,source_id,amount) VALUES(?,?,?,?,?)",
                        DistributedId.next(), statementId, "REFUND", refundNo, delta);
            } catch (DuplicateKeyException ignored) {
                return;
            }
            BigDecimal refund = ((BigDecimal) statement.get("refund")).add(delta);
            BigDecimal payable = SettlementCalculator.payable((BigDecimal) statement.get("income"),
                    (BigDecimal) statement.get("commission"), refund, (BigDecimal) statement.get("adjustment"));
            jdbc.update("UPDATE settlement_statement SET refund=?,payable=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",
                    refund, payable, statementId);
        }
    }

    @PostMapping("/merchant/settlements/generate")
    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional
    ApiResponse<Map<String, Object>> generate(@RequestParam(required = false) String periodEnd,
                                              @AuthenticationPrincipal AuthPrincipal p,
                                              HttpServletRequest r) {
        long merchantId = TenantContext.requireMerchantId();
        LocalDate end = periodEnd == null ? LocalDate.now() : LocalDate.parse(periodEnd);
        LocalDate start = end.minusDays(6);
        var items = jdbc.queryForList("""
                SELECT * FROM settlement_pending_item
                WHERE merchant_id=? AND status='PENDING' AND created_at < ?
                FOR UPDATE
                """, merchantId, Timestamp.from(end.plusDays(1).atStartOfDay().toInstant(java.time.ZoneOffset.ofHours(8))));
        if (items.isEmpty()) {
            throw new BusinessException("ST40001", "无可结算明细");
        }
        BigDecimal income = BigDecimal.ZERO;
        BigDecimal commission = BigDecimal.ZERO;
        BigDecimal refund = BigDecimal.ZERO;
        for (var item : items) {
            income = income.add((BigDecimal) item.get("income"));
            commission = commission.add((BigDecimal) item.get("commission"));
            refund = refund.add((BigDecimal) item.get("refund_amount"));
        }
        BigDecimal payable = SettlementCalculator.payable(income, commission, refund, BigDecimal.ZERO);
        long sid = DistributedId.next();
        String no = "ST" + sid;
        Instant now = Instant.now();
        jdbc.update("""
                INSERT INTO settlement_statement(id,settlement_no,merchant_id,period_start,period_end,income,commission,refund,adjustment,payable,status,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,0,?, 'PENDING',?,?)
                """, sid, no, merchantId, Date.valueOf(start), Date.valueOf(end), income, commission, refund, payable,
                Timestamp.from(now), Timestamp.from(now));
        for (var item : items) {
            long orderItemId = ((Number) item.get("order_item_id")).longValue();
            jdbc.update("INSERT INTO settlement_statement_item(id,statement_id,source_type,source_id,amount) VALUES(?,?,?,?,?)",
                    DistributedId.next(), sid, "ORDER_ITEM", String.valueOf(orderItemId), item.get("income"));

            BigDecimal itemRefundTotal = (BigDecimal) item.get("refund_amount");
            if (itemRefundTotal != null && itemRefundTotal.signum() > 0) {
                BigDecimal remainingCap = itemRefundTotal;
                var refundApps = jdbc.queryForList("""
                        SELECT refund_no, amount FROM settlement_refund_application
                        WHERE order_item_id=? ORDER BY created_at, refund_no
                        """, orderItemId);
                for (var app : refundApps) {
                    if (remainingCap.signum() <= 0) break;
                    String refundNo = String.valueOf(app.get("refund_no"));
                    BigDecimal appAmount = ((BigDecimal) app.get("amount")).min(remainingCap);
                    if (appAmount.signum() > 0 && jdbc.queryForList(
                            "SELECT id FROM settlement_statement_item WHERE source_type='REFUND' AND source_id=?",
                            refundNo).isEmpty()) {
                        try {
                            jdbc.update(
                                    "INSERT INTO settlement_statement_item(id,statement_id,source_type,source_id,amount) VALUES(?,?,?,?,?)",
                                    DistributedId.next(), sid, "REFUND", refundNo, appAmount);
                            remainingCap = remainingCap.subtract(appAmount);
                        } catch (DuplicateKeyException ignored) {
                            // Already recorded on statement
                        }
                    }
                }
            }

            jdbc.update("UPDATE settlement_pending_item SET status='SETTLED', settle_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                    item.get("id"));
        }
        return ok(statementDetail(no, merchantId, true), r);
    }

    @GetMapping("/merchant/settlements")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<List<Map<String, Object>>> list(HttpServletRequest r) {
        long merchantId = TenantContext.requireMerchantId();
        var rows = jdbc.queryForList("""
                SELECT settlement_no, period_start, period_end,
                       income, commission, refund, payable, status, created_at
                FROM settlement_statement WHERE merchant_id=? ORDER BY created_at DESC LIMIT 50
                """, merchantId);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (var row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("settlementNo", row.get("settlement_no"));
            item.put("periodStart", row.get("period_start"));
            item.put("periodEnd", row.get("period_end"));
            item.put("income", row.get("income"));
            item.put("commission", row.get("commission"));
            item.put("refund", row.get("refund"));
            item.put("payable", row.get("payable"));
            item.put("status", row.get("status"));
            item.put("createdAt", row.get("created_at"));
            out.add(item);
        }
        return ok(out, r);
    }

    @GetMapping("/merchant/settlements/balance")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<Map<String, Object>> balance(HttpServletRequest r) {
        long merchantId = TenantContext.requireMerchantId();
        BigDecimal confirmed = nz(jdbc.queryForObject(
                "SELECT COALESCE(SUM(payable),0) FROM settlement_statement WHERE merchant_id=? AND status='CONFIRMED'",
                BigDecimal.class, merchantId));
        BigDecimal pending = nz(jdbc.queryForObject(
                "SELECT COALESCE(SUM(payable),0) FROM settlement_statement WHERE merchant_id=? AND status='PENDING'",
                BigDecimal.class, merchantId));
        BigDecimal refundTotal = nz(jdbc.queryForObject(
                "SELECT COALESCE(SUM(refund),0) FROM settlement_statement WHERE merchant_id=?",
                BigDecimal.class, merchantId));
        BigDecimal withdrawn = nz(jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount),0) FROM withdrawal_request WHERE merchant_id=? AND status IN ('PENDING','APPROVED','PAID')",
                BigDecimal.class, merchantId));
        BigDecimal netBalance = confirmed.subtract(withdrawn).setScale(2, RoundingMode.HALF_UP);
        BigDecimal available = netBalance.max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("merchantId", merchantId);
        out.put("confirmedPayable", confirmed);
        out.put("pendingPayable", pending);
        out.put("refundTotal", refundTotal);
        out.put("withdrawnAmount", withdrawn);
        out.put("netBalance", netBalance);
        out.put("availableBalance", available);
        return ok(out, r);
    }

    @GetMapping("/merchant/settlements/{settlementNo}")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<Map<String, Object>> detail(@PathVariable String settlementNo, HttpServletRequest r) {
        return ok(statementDetail(settlementNo, TenantContext.requireMerchantId(), true), r);
    }

    @PostMapping("/merchant/settlements/{settlementNo}/confirm")
    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional
    ApiResponse<Map<String, Object>> confirm(@PathVariable String settlementNo, HttpServletRequest r) {
        long merchantId = TenantContext.requireMerchantId();
        Map<String, Object> st = loadStatement(settlementNo, merchantId, true);
        if (!"PENDING".equals(String.valueOf(st.get("status")))) {
            throw new BusinessException("ST40002", "结算单状态不可确认");
        }
        jdbc.update("UPDATE settlement_statement SET status='CONFIRMED', confirmed_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                st.get("id"));
        return ok(statementDetail(settlementNo, merchantId, true), r);
    }

    @PostMapping("/merchant/withdrawals")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<Map<String, Object>> withdraw(@Valid @RequestBody WithdrawBody body, HttpServletRequest r) {
        long merchantId = TenantContext.requireMerchantId();
        return ok(tx.execute(s -> {
            jdbc.queryForList("SELECT id FROM settlement_statement WHERE merchant_id=? AND status='CONFIRMED' FOR UPDATE", merchantId);
            jdbc.queryForList("SELECT id FROM withdrawal_request WHERE merchant_id=? FOR UPDATE", merchantId);
            BigDecimal available = availableBalance(merchantId);
            if (body.amount().compareTo(available) > 0) {
                throw new BusinessException("ST40003", "可提现余额不足");
            }
            long id = DistributedId.next();
            String no = "WD" + id;
            Instant now = Instant.now();
            jdbc.update("""
                    INSERT INTO withdrawal_request(id,withdrawal_no,merchant_id,amount,status,bank_snapshot,created_at,updated_at)
                    VALUES(?,?,?,?,'PENDING',?,?,?)
                    """, id, no, merchantId, body.amount(), body.bankSnapshot(), Timestamp.from(now), Timestamp.from(now));
            return Map.of("withdrawalNo", no, "status", "PENDING", "amount", body.amount());
        }), r);
    }

    @GetMapping("/merchant/withdrawals")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<List<Map<String, Object>>> withdrawals(HttpServletRequest r) {
        long merchantId = TenantContext.requireMerchantId();
        var rows = jdbc.queryForList("""
                SELECT withdrawal_no, amount, status, created_at, approved_at
                FROM withdrawal_request WHERE merchant_id=? ORDER BY created_at DESC LIMIT 50
                """, merchantId);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (var row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("withdrawalNo", row.get("withdrawal_no"));
            item.put("amount", row.get("amount"));
            item.put("status", row.get("status"));
            item.put("createdAt", row.get("created_at"));
            item.put("approvedAt", row.get("approved_at"));
            out.add(item);
        }
        return ok(out, r);
    }

    @PostMapping("/admin/withdrawals/{withdrawalNo}/approve")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    @Transactional
    ApiResponse<Map<String, Object>> approveWithdraw(@PathVariable String withdrawalNo,
                                                     @RequestParam boolean pass,
                                                     HttpServletRequest r) {
        var rows = jdbc.queryForList("SELECT * FROM withdrawal_request WHERE withdrawal_no=? FOR UPDATE", withdrawalNo);
        if (rows.isEmpty()) throw new BusinessException("ST40401", "提现单不存在");
        Map<String, Object> w = rows.getFirst();
        if (!"PENDING".equals(String.valueOf(w.get("status")))) {
            throw new BusinessException("ST40902", "提现单状态不可审核");
        }
        String status = pass ? "APPROVED" : "REJECTED";
        jdbc.update("UPDATE withdrawal_request SET status=?, approved_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                status, w.get("id"));
        return ok(Map.of("withdrawalNo", withdrawalNo, "status", status), r);
    }

    @GetMapping("/admin/withdrawals")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    ApiResponse<List<Map<String, Object>>> adminWithdrawals(@RequestParam(required = false) String status,
                                                            HttpServletRequest r) {
        String sql = """
                SELECT withdrawal_no AS withdrawalNo, merchant_id AS merchantId, amount, status,
                       created_at AS createdAt, approved_at AS approvedAt
                FROM withdrawal_request
                """ + (status == null || status.isBlank() ? "" : " WHERE status=?")
                + " ORDER BY created_at DESC LIMIT 100";
        return ok(status == null || status.isBlank() ? jdbc.queryForList(sql) : jdbc.queryForList(sql, status), r);
    }

    @GetMapping("/admin/settlements")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    ApiResponse<List<Map<String, Object>>> adminSettlements(@RequestParam(required = false) String status,
                                                            HttpServletRequest r) {
        String sql = """
                SELECT settlement_no AS settlementNo, merchant_id AS merchantId,
                       period_start AS periodStart, period_end AS periodEnd,
                       income, commission, refund, adjustment, payable, status, created_at AS createdAt
                FROM settlement_statement
                """ + (status == null || status.isBlank() ? "" : " WHERE status=?")
                + " ORDER BY created_at DESC LIMIT 100";
        return ok(status == null || status.isBlank() ? jdbc.queryForList(sql) : jdbc.queryForList(sql, status), r);
    }

    @GetMapping("/merchant/deposit")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<Map<String, Object>> deposit(HttpServletRequest r) {
        long merchantId = TenantContext.requireMerchantId();
        var rows = jdbc.queryForList("SELECT total_amount AS totalAmount, frozen_amount AS frozenAmount, status FROM merchant_deposit WHERE merchant_id=?", merchantId);
        if (rows.isEmpty()) {
            return ok(Map.of("totalAmount", BigDecimal.ZERO, "frozenAmount", BigDecimal.ZERO, "status", "NONE"), r);
        }
        return ok(rows.getFirst(), r);
    }

    @PostMapping("/user/invoices/titles")
    @PreAuthorize("hasRole('USER')")
    @Transactional
    ApiResponse<Map<String, Object>> saveTitle(@Valid @RequestBody TitleBody body,
                                               @AuthenticationPrincipal AuthPrincipal p,
                                               HttpServletRequest r) {
        long id = DistributedId.next();
        jdbc.update("""
                INSERT INTO invoice_title(id,user_id,title_type,title,tax_no,status,created_at)
                VALUES(?,?,?,?,?,'ACTIVE',?)
                """, id, p.userId(), body.titleType(), body.title(), body.taxNo(), Timestamp.from(Instant.now()));
        return ok(Map.of("titleId", id, "title", body.title()), r);
    }

    @PostMapping("/user/invoices")
    @PreAuthorize("hasRole('USER')")
    @Transactional
    ApiResponse<Map<String, Object>> applyInvoice(@Valid @RequestBody InvoiceBody body,
                                                  @AuthenticationPrincipal AuthPrincipal p,
                                                  HttpServletRequest r) {
        long id = DistributedId.next();
        String no = "IV" + id;
        Instant now = Instant.now();
        jdbc.update("""
                INSERT INTO invoice_application(id,application_no,user_id,order_no,title_id,amount,status,created_at,updated_at)
                VALUES(?,?,?,?,?,?,'ISSUED',?,?)
                """, id, no, p.userId(), body.orderNo(), body.titleId(), body.amount(), Timestamp.from(now), Timestamp.from(now));
        return ok(Map.of("applicationNo", no, "status", "ISSUED", "provider", "SIMULATED"), r);
    }

    @GetMapping("/user/invoices")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<List<Map<String, Object>>> myInvoices(@AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        return ok(jdbc.queryForList("""
                SELECT application_no AS applicationNo, order_no AS orderNo, amount, status, created_at AS createdAt
                FROM invoice_application WHERE user_id=? ORDER BY created_at DESC LIMIT 50
                """, p.userId()), r);
    }

    @GetMapping("/user/invoices/titles")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<List<Map<String, Object>>> myInvoiceTitles(@AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        return ok(jdbc.queryForList("""
                SELECT id AS titleId, title_type AS titleType, title, tax_no AS taxNo, status, created_at AS createdAt
                FROM invoice_title WHERE user_id=? AND status='ACTIVE' ORDER BY created_at DESC LIMIT 50
                """, p.userId()), r);
    }

    @GetMapping("/merchant/analytics/dashboard")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<Map<String, Object>> merchantDashboard(HttpServletRequest r) {
        long merchantId = TenantContext.requireMerchantId();
        Map<String, Object> totals = jdbc.queryForMap("""
                SELECT COALESCE(SUM(income),0) AS gmv,
                       COALESCE(SUM(refund_amount),0) AS refund,
                       COALESCE(SUM(income - commission - refund_amount),0) AS payable,
                       COUNT(DISTINCT order_no) AS orderCount,
                       COUNT(DISTINCT order_item_id) AS lineCount,
                       COUNT(DISTINCT user_id) AS paidUsers,
                       COUNT(DISTINCT CASE WHEN user_id IS NULL THEN order_no END) AS unattributedOrderCount
                FROM settlement_pending_item
                WHERE merchant_id=? AND data_source='LIVE'
                """, merchantId);
        List<Map<String, Object>> rawByStatus = jdbc.queryForList("""
                SELECT status AS dimension, COALESCE(SUM(income),0) AS metricValue
                FROM settlement_pending_item
                WHERE merchant_id=? AND data_source='LIVE'
                GROUP BY status ORDER BY COALESCE(SUM(income),0) DESC
                """, merchantId);
        List<Map<String, Object>> byStatus = new ArrayList<>(rawByStatus.size());
        for (var row : rawByStatus) {
            byStatus.add(Map.of("dimension", row.get("dimension"), "value", row.get("metricValue")));
        }
        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("GMV", nz((BigDecimal) totals.get("gmv")));
        overview.put("ORDER_COUNT", ((Number) totals.get("orderCount")).longValue());
        overview.put("SETTLEMENT_LINE_COUNT", ((Number) totals.get("lineCount")).longValue());
        overview.put("PAID_USERS", ((Number) totals.get("paidUsers")).longValue());
        overview.put("REFUND", nz((BigDecimal) totals.get("refund")));
        overview.put("REFUND_AMOUNT", nz((BigDecimal) totals.get("refund")));
        overview.put("PAYABLE_AMOUNT", nz((BigDecimal) totals.get("payable")));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("overview", overview);
        data.put("categories", byStatus);
        data.put("metricDate", currentBizDate().toString());
        data.put("timezone", BIZ_ZONE.getId());
        data.put("carryForward", false);
        data.put("dataSource", "LIVE");
        data.put("seedExcluded", true);
        data.put("recomputable", true);
        data.put("scope", "MERCHANT");
        data.put("merchantId", merchantId);
        data.put("updatedAt", clock.instant().toString());
        data.put("lineCount", ((Number) totals.get("lineCount")).longValue());
        data.put("unattributedOrderCount", ((Number) totals.get("unattributedOrderCount")).longValue());
        return ok(data, r);
    }

    @GetMapping("/merchant/analytics/metrics")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<List<Map<String, Object>>> merchantMetrics(@RequestParam(required = false) String from,
                                                           @RequestParam(required = false) String to,
                                                           HttpServletRequest r) {
        long merchantId = TenantContext.requireMerchantId();
        LocalDate today = currentBizDate();
        LocalDate f = from == null ? today.minusDays(6) : LocalDate.parse(from);
        LocalDate t = to == null ? today : LocalDate.parse(to);
        List<Map<String, Object>> rawRows = jdbc.queryForList("""
                SELECT COALESCE(metric_date, DATE(created_at)) AS metricDate,
                       'GMV' AS metricCode,
                       'ALL' AS dimension,
                       COALESCE(SUM(income),0) AS metricValue
                FROM settlement_pending_item
                WHERE merchant_id=? AND data_source='LIVE'
                  AND COALESCE(metric_date, DATE(created_at)) BETWEEN ? AND ?
                GROUP BY COALESCE(metric_date, DATE(created_at))
                UNION ALL
                SELECT COALESCE(metric_date, DATE(created_at)), 'ORDER_COUNT', 'ALL', COUNT(DISTINCT order_no)
                FROM settlement_pending_item
                WHERE merchant_id=? AND data_source='LIVE'
                  AND COALESCE(metric_date, DATE(created_at)) BETWEEN ? AND ?
                GROUP BY COALESCE(metric_date, DATE(created_at))
                UNION ALL
                SELECT COALESCE(metric_date, DATE(created_at)), 'SETTLEMENT_LINE_COUNT', 'ALL', COUNT(DISTINCT order_item_id)
                FROM settlement_pending_item
                WHERE merchant_id=? AND data_source='LIVE'
                  AND COALESCE(metric_date, DATE(created_at)) BETWEEN ? AND ?
                GROUP BY COALESCE(metric_date, DATE(created_at))
                UNION ALL
                SELECT COALESCE(metric_date, DATE(created_at)), 'PAID_USERS', 'ALL', COUNT(DISTINCT user_id)
                FROM settlement_pending_item
                WHERE merchant_id=? AND data_source='LIVE'
                  AND COALESCE(metric_date, DATE(created_at)) BETWEEN ? AND ?
                GROUP BY COALESCE(metric_date, DATE(created_at))
                UNION ALL
                SELECT COALESCE(ra.metric_date, DATE(ra.created_at)), 'REFUND_AMOUNT', 'ALL', COALESCE(SUM(ra.amount),0)
                FROM settlement_refund_application ra
                JOIN settlement_pending_item p ON p.order_item_id = ra.order_item_id
                WHERE p.merchant_id=? AND ra.data_source='LIVE' AND p.data_source='LIVE'
                  AND COALESCE(ra.metric_date, DATE(ra.created_at)) BETWEEN ? AND ?
                GROUP BY COALESCE(ra.metric_date, DATE(ra.created_at))
                ORDER BY metricDate DESC, metricCode
                """,
                merchantId, Date.valueOf(f), Date.valueOf(t),
                merchantId, Date.valueOf(f), Date.valueOf(t),
                merchantId, Date.valueOf(f), Date.valueOf(t),
                merchantId, Date.valueOf(f), Date.valueOf(t),
                merchantId, Date.valueOf(f), Date.valueOf(t));
        List<Map<String, Object>> rows = new ArrayList<>(rawRows.size());
        for (var row : rawRows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("metricDate", toIsoDate(row.get("metricDate")));
            m.put("metricCode", String.valueOf(row.get("metricCode")));
            m.put("dimension", String.valueOf(row.get("dimension")));
            m.put("metricValue", row.get("metricValue"));
            rows.add(m);
        }
        return ok(rows, r);
    }

    @GetMapping("/admin/analytics/dashboard")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS','PRODUCT_ADMIN')")
    ApiResponse<Map<String, Object>> dashboard(HttpServletRequest r) {
        LocalDate today = currentBizDate();
        Date todaySql = Date.valueOf(today);
        Map<String, Object> lineTotals = jdbc.queryForMap("""
                SELECT COALESCE(SUM(income),0) AS gmv,
                       COALESCE(SUM(income - commission - refund_amount),0) AS payable,
                       COUNT(DISTINCT order_no) AS orderCount,
                       COUNT(DISTINCT order_item_id) AS lineCount,
                       COUNT(DISTINCT user_id) AS paidUsers,
                       COUNT(DISTINCT CASE WHEN user_id IS NULL THEN order_no END) AS unattributedOrderCount
                FROM settlement_pending_item
                WHERE data_source='LIVE' AND COALESCE(metric_date, DATE(created_at))=?
                """, todaySql);
        BigDecimal refundToday = nz(jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount),0)
                FROM settlement_refund_application
                WHERE data_source='LIVE' AND COALESCE(metric_date, DATE(created_at))=?
                """, BigDecimal.class, todaySql));

        long orderCount = ((Number) lineTotals.get("orderCount")).longValue();
        long lineCount = ((Number) lineTotals.get("lineCount")).longValue();
        long paidUsers = ((Number) lineTotals.get("paidUsers")).longValue();
        long unattributedOrders = ((Number) lineTotals.get("unattributedOrderCount")).longValue();
        BigDecimal gmv = nz((BigDecimal) lineTotals.get("gmv"));
        BigDecimal payable = nz((BigDecimal) lineTotals.get("payable"));
        boolean hasLiveActivity = lineCount > 0 || refundToday.signum() > 0;

        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("GMV", gmv);
        overview.put("ORDER_COUNT", orderCount);
        overview.put("SETTLEMENT_LINE_COUNT", lineCount);
        overview.put("PAID_USERS", paidUsers);
        overview.put("REFUND_AMOUNT", refundToday);
        overview.put("PAYABLE_AMOUNT", payable);

        List<Map<String, Object>> rawCats = jdbc.queryForList("""
                SELECT status AS dimension, COALESCE(SUM(income),0) AS metricValue
                FROM settlement_pending_item
                WHERE data_source='LIVE' AND COALESCE(metric_date, DATE(created_at))=?
                GROUP BY status ORDER BY COALESCE(SUM(income),0) DESC
                """, todaySql);
        List<Map<String, Object>> categories = new ArrayList<>(rawCats.size());
        for (var c : rawCats) {
            categories.add(Map.of("dimension", c.get("dimension"), "value", c.get("metricValue")));
        }

        AnalyticsDailyCarryJob.ReferenceSnapshot ref = analyticsDailyCarryJob.inspectReference(today);
        Map<String, Object> seedOverview = new LinkedHashMap<>();
        var seedRows = jdbc.queryForList("""
                SELECT metric_code AS metricCode, metric_value AS metricValue
                FROM analytics_metric_daily
                WHERE metric_date=? AND dimension='ALL' AND data_source='SEED'
                """, todaySql);
        for (var sr : seedRows) {
            seedOverview.put(String.valueOf(sr.get("metricCode")), sr.get("metricValue"));
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("overview", overview);
        data.put("categories", categories);
        data.put("metricDate", today.toString());
        data.put("timezone", BIZ_ZONE.getId());
        data.put("carryForward", false);
        data.put("dataSource", hasLiveActivity ? "LIVE" : "EMPTY");
        data.put("seedExcluded", true);
        data.put("recomputable", true);
        data.put("unattributedOrderCount", unattributedOrders);
        data.put("referenceDate", ref.referenceDate() != null ? ref.referenceDate().toString() : null);
        data.put("referenceOverview", ref.referenceOverview());
        if (!seedOverview.isEmpty()) {
            data.put("seedOverview", seedOverview);
        }
        data.put("updatedAt", clock.instant().toString());
        return ok(data, r);
    }

    @PostMapping("/admin/analytics/carry-forward")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    ApiResponse<Map<String, Object>> carryForward(HttpServletRequest r) {
        LocalDate today = currentBizDate();
        int inserted = analyticsDailyCarryJob.runOnce();
        var ref = analyticsDailyCarryJob.inspectReference(today);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("inserted", inserted);
        res.put("targetDate", today.toString());
        res.put("referenceDate", ref.referenceDate() != null ? ref.referenceDate().toString() : null);
        res.put("referenceOverview", ref.referenceOverview());
        return ok(res, r);
    }

    @GetMapping("/admin/analytics/metrics")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS','PRODUCT_ADMIN')")
    ApiResponse<List<Map<String, Object>>> metrics(@RequestParam(required = false) String from,
                                                   @RequestParam(required = false) String to,
                                                   @RequestParam(defaultValue = "LIVE") String dataSource,
                                                   HttpServletRequest r) {
        LocalDate today = currentBizDate();
        LocalDate f = from == null ? today.minusDays(7) : LocalDate.parse(from);
        LocalDate t = to == null ? today : LocalDate.parse(to);
        String sourceFilter = "SEED".equalsIgnoreCase(dataSource) ? "SEED" : "LIVE";
        var rawRows = jdbc.queryForList("""
                SELECT metric_date AS metricDate, metric_code AS metricCode, dimension,
                       metric_value AS metricValue, data_source AS dataSource
                FROM analytics_metric_daily
                WHERE metric_date BETWEEN ? AND ? AND data_source=?
                ORDER BY metric_date, metric_code
                """, Date.valueOf(f), Date.valueOf(t), sourceFilter);
        List<Map<String, Object>> rows = new ArrayList<>(rawRows.size());
        for (var row : rawRows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("metricDate", toIsoDate(row.get("metricDate")));
            m.put("metricCode", String.valueOf(row.get("metricCode")));
            m.put("dimension", String.valueOf(row.get("dimension")));
            m.put("metricValue", row.get("metricValue"));
            m.put("dataSource", String.valueOf(row.get("dataSource")));
            rows.add(m);
        }
        return ok(rows, r);
    }

    private static String toIsoDate(Object v) {
        if (v instanceof Date d) return d.toLocalDate().toString();
        if (v instanceof Timestamp ts) return ts.toInstant().atZone(BIZ_ZONE).toLocalDate().toString();
        return v == null ? null : String.valueOf(v);
    }

    private BigDecimal resolveRate(long merchantId) {
        var rows = jdbc.queryForList("""
                SELECT rate FROM settlement_commission_rule
                WHERE status='ENABLED' AND (merchant_id IS NULL OR merchant_id=?)
                ORDER BY merchant_id IS NULL, id DESC LIMIT 1
                """, merchantId);
        if (rows.isEmpty()) return defaultRate;
        return (BigDecimal) rows.getFirst().get("rate");
    }

    private BigDecimal availableBalance(long merchantId) {
        BigDecimal confirmed = nz(jdbc.queryForObject(
                "SELECT COALESCE(SUM(payable),0) FROM settlement_statement WHERE merchant_id=? AND status='CONFIRMED'",
                BigDecimal.class, merchantId));
        BigDecimal withdrawn = nz(jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount),0) FROM withdrawal_request WHERE merchant_id=? AND status IN ('PENDING','APPROVED','PAID')",
                BigDecimal.class, merchantId));
        return confirmed.subtract(withdrawn).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : v.setScale(2, RoundingMode.HALF_UP);
    }

    private Map<String, Object> loadStatement(String no, long merchantId, boolean forUpdate) {
        String sql = "SELECT * FROM settlement_statement WHERE settlement_no=? AND merchant_id=?"
                + (forUpdate ? " FOR UPDATE" : "");
        var rows = jdbc.queryForList(sql, no, merchantId);
        if (rows.isEmpty()) throw new BusinessException("ST40402", "结算单不存在");
        return rows.getFirst();
    }

    private Map<String, Object> statementDetail(String no, long merchantId, boolean merchantScoped) {
        Map<String, Object> st = merchantScoped ? loadStatement(no, merchantId, false) : loadStatementAny(no);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("settlementNo", st.get("settlement_no"));
        d.put("periodStart", st.get("period_start"));
        d.put("periodEnd", st.get("period_end"));
        d.put("income", st.get("income"));
        d.put("commission", st.get("commission"));
        d.put("refund", st.get("refund"));
        d.put("payable", st.get("payable"));
        d.put("status", st.get("status"));
        var itemRows = jdbc.queryForList(
                "SELECT source_type, source_id, amount FROM settlement_statement_item WHERE statement_id=? ORDER BY id",
                st.get("id"));
        List<Map<String, Object>> items = new ArrayList<>(itemRows.size());
        for (var ir : itemRows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sourceType", ir.get("source_type"));
            m.put("sourceId", ir.get("source_id"));
            m.put("amount", ir.get("amount"));
            items.add(m);
        }
        d.put("items", items);
        return d;
    }

    private Map<String, Object> loadStatementAny(String no) {
        var rows = jdbc.queryForList("SELECT * FROM settlement_statement WHERE settlement_no=?", no);
        if (rows.isEmpty()) throw new BusinessException("ST40402", "结算单不存在");
        return rows.getFirst();
    }

    private LocalDate currentBizDate() {
        return LocalDate.now(clock.withZone(BIZ_ZONE));
    }

    private void recomputeLiveDailyMetrics(LocalDate bizDate) {
        Date d = Date.valueOf(bizDate);
        Map<String, Object> lineAgg = jdbc.queryForMap("""
                SELECT COALESCE(SUM(income),0) AS gmv,
                       COUNT(DISTINCT order_no) AS orderCount,
                       COUNT(DISTINCT order_item_id) AS lineCount,
                       COUNT(DISTINCT user_id) AS paidUsers
                FROM settlement_pending_item
                WHERE data_source='LIVE' AND COALESCE(metric_date, DATE(created_at))=?
                """, d);
        BigDecimal refundAmount = nz(jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount),0)
                FROM settlement_refund_application
                WHERE data_source='LIVE' AND COALESCE(metric_date, DATE(created_at))=?
                """, BigDecimal.class, d));

        upsertLiveMetric(d, "GMV", nz((BigDecimal) lineAgg.get("gmv")));
        upsertLiveMetric(d, "ORDER_COUNT", BigDecimal.valueOf(((Number) lineAgg.get("orderCount")).longValue()));
        upsertLiveMetric(d, "SETTLEMENT_LINE_COUNT", BigDecimal.valueOf(((Number) lineAgg.get("lineCount")).longValue()));
        upsertLiveMetric(d, "PAID_USERS", BigDecimal.valueOf(((Number) lineAgg.get("paidUsers")).longValue()));
        upsertLiveMetric(d, "REFUND_AMOUNT", refundAmount);
    }

    private void upsertLiveMetric(Date metricDate, String code, BigDecimal value) {
        long id = DistributedId.next();
        jdbc.update("""
                INSERT INTO analytics_metric_daily(id,metric_date,metric_code,dimension,data_source,metric_value,updated_at)
                VALUES(?,?,?,'ALL','LIVE',?,CURRENT_TIMESTAMP)
                ON DUPLICATE KEY UPDATE metric_value=VALUES(metric_value), updated_at=CURRENT_TIMESTAMP
                """, id, metricDate, code, value);
    }

    private void requireInternal(String key) {
        if (key == null || !key.equals(internalKey)) {
            throw new BusinessException("ST40300", "内部调用未授权");
        }
    }

    private static <T> ApiResponse<T> ok(T d, HttpServletRequest r) {
        return ApiResponse.success(d, String.valueOf(r.getAttribute("requestId")));
    }

    record OrderCompleted(@NotNull Long merchantId, @NotBlank String orderNo, @NotNull Long orderItemId,
                          @NotNull @DecimalMin("0.01") BigDecimal income,
                          Long userId, LocalDate metricDate) {
        OrderCompleted(Long merchantId, String orderNo, Long orderItemId, BigDecimal income) {
            this(merchantId, orderNo, orderItemId, income, null, null);
        }

        OrderCompleted(Long merchantId, String orderNo, Long orderItemId, BigDecimal income, Long userId) {
            this(merchantId, orderNo, orderItemId, income, userId, null);
        }
    }
    record RefundBody(@NotBlank String refundNo, @NotNull Long orderItemId,
                      @NotNull @DecimalMin("0.01") BigDecimal refundAmount,
                      String aftersaleNo, LocalDate metricDate) {
        RefundBody(String refundNo, Long orderItemId, BigDecimal refundAmount) {
            this(refundNo, orderItemId, refundAmount, null, null);
        }

        RefundBody(String refundNo, Long orderItemId, BigDecimal refundAmount, String aftersaleNo) {
            this(refundNo, orderItemId, refundAmount, aftersaleNo, null);
        }
    }
    record WithdrawBody(@NotNull @DecimalMin("0.01") BigDecimal amount, String bankSnapshot) {}
    record TitleBody(@NotBlank String titleType, @NotBlank String title, String taxNo) {}
    record InvoiceBody(@NotBlank String orderNo, @NotNull Long titleId, @NotNull @DecimalMin("0.01") BigDecimal amount) {}
}
