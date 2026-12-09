package com.geekmall.trade;

import com.geekmall.common.api.BusinessException;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
class TradeOrderSupportService {
    private static final String CURRENCY = "CNY";
    private static final String REFUND_PROCESSING = "REFUND_PROCESSING";
    private static final BigDecimal ZERO_AMOUNT = new BigDecimal("0.00");
    private static final Set<String> PAID_STATUSES = Set.of("PAID", "PARTIAL_SHIPPED", "SHIPPED", "COMPLETED");
    private static final String SELECT_SUB_ORDERS = "SELECT id,sub_order_no,merchant_id,status FROM trade_sub_order";
    private static final RowMapper<SubOrder> SUB_ORDER = (rs, row) -> new SubOrder(
            rs.getLong("id"), rs.getString("sub_order_no"),
            rs.getLong("merchant_id"), rs.getString("status"));

    private final JdbcTemplate jdbc;
    private final TradeEventStore events;

    TradeOrderSupportService(JdbcTemplate jdbc, TradeEventStore events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    SupportOrder support(String orderNo, long buyerId) {
        Order order = ownedOrder(orderNo, buyerId);
        var children = subOrders(order.id()).stream()
                .map(sub -> new SupportSubOrder(sub.subOrderNo(), sub.merchantId(), sub.status()))
                .toList();
        return new SupportOrder(order.orderNo(), order.buyerId(), order.status(), children);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    List<InvoiceEligibility> invoiceEligibility(String orderNo, long buyerId) {
        Order order = ownedOrder(orderNo, buyerId);
        return subOrders(order.id()).stream().map(sub -> eligibility(order, sub)).toList();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    InvoiceClaim claim(InvoiceClaimRequest request) {
        Order order = ownedOrder(request.orderNo(), request.buyerId());
        var subs = jdbc.query(SELECT_SUB_ORDERS + " WHERE sub_order_no=? AND order_id=? FOR UPDATE",
                SUB_ORDER, request.subOrderNo(), order.id());
        if (subs.isEmpty()) throw new BusinessException("TR40440", "子订单不存在");
        SubOrder sub = subs.getFirst();

        var previous = jdbc.query("""
                SELECT application_no,order_no,sub_order_no,buyer_id,merchant_id,amount
                FROM trade_invoice_claim WHERE application_no=?
                """, (rs, row) -> new StoredClaim(rs.getLong("buyer_id"),
                new InvoiceClaim(rs.getString("application_no"), rs.getString("order_no"), rs.getString("sub_order_no"),
                        rs.getLong("merchant_id"), money(rs.getBigDecimal("amount")), CURRENCY)),
                request.applicationNo());
        if (!previous.isEmpty()) {
            StoredClaim stored = previous.getFirst();
            if (stored.buyerId() != order.buyerId() || !stored.result().orderNo().equals(order.orderNo())
                    || !stored.result().subOrderNo().equals(sub.subOrderNo())) {
                throw new BusinessException("TR40941", "开票申请编号已绑定其他子订单");
            }
            return stored.result();
        }

        // Payment can advance while the claim waits for the suborder lock.
        InvoiceEligibility eligibility = eligibility(ownedOrder(order.orderNo(), order.buyerId()), sub);
        if (!eligibility.eligible()) {
            String code = REFUND_PROCESSING.equals(eligibility.reason()) ? "TR40943" : "TR40942";
            throw new BusinessException(code, "子订单当前不可开票: " + eligibility.reason());
        }
        try {
            jdbc.update("""
                    INSERT INTO trade_invoice_claim(application_no,sub_order_id,order_no,sub_order_no,
                        buyer_id,merchant_id,amount,created_at)
                    VALUES(?,?,?,?,?,?,?,CURRENT_TIMESTAMP)
                    """, request.applicationNo(), sub.id(), order.orderNo(), sub.subOrderNo(), order.buyerId(),
                    sub.merchantId(), new BigDecimal(eligibility.eligibleAmount()));
        } catch (DuplicateKeyException e) {
            throw new BusinessException("TR40941", "开票申请编号或子订单已被认领");
        }
        return new InvoiceClaim(request.applicationNo(), order.orderNo(), sub.subOrderNo(), sub.merchantId(),
                eligibility.eligibleAmount(), CURRENCY);
    }

    void lockSubOrder(long subOrderId) {
        jdbc.queryForObject("SELECT id FROM trade_sub_order WHERE id=? FOR UPDATE", Long.class, subOrderId);
    }

    void recordRefundAdjustment(long subOrderId, String refundNo, BigDecimal amount) {
        var claims = jdbc.queryForList("""
                SELECT application_no,sub_order_no FROM trade_invoice_claim WHERE sub_order_id=?
                """, subOrderId);
        if (claims.isEmpty()) return;
        var claim = claims.getFirst();
        String applicationNo = (String) claim.get("application_no");
        events.append("INVOICE", applicationNo, "trade.invoice.adjustment-required.v1",
                Map.of("applicationNo", applicationNo, "subOrderNo", claim.get("sub_order_no"),
                        "refundNo", refundNo, "refundAmount", money(amount),
                        "remainingAmount", money(balance(subOrderId).remaining()), "currency", CURRENCY));
    }

    private InvoiceEligibility eligibility(Order order, SubOrder sub) {
        if ("CANCELLED".equals(order.status()) || "CANCELLED".equals(sub.status())) {
            return eligibilityRow(order, sub, ZERO_AMOUNT, "CANCELLED");
        }
        if (!order.successfulPayment() || !PAID_STATUSES.contains(order.status())
                || !PAID_STATUSES.contains(sub.status())) {
            return eligibilityRow(order, sub, ZERO_AMOUNT, "NOT_PAID");
        }
        Balance balance = balance(sub.id());
        if (balance.processing()) return eligibilityRow(order, sub, balance.remaining(), REFUND_PROCESSING);
        if (balance.claimed()) return eligibilityRow(order, sub, balance.remaining(), "ALREADY_CLAIMED");
        if (balance.remaining().signum() == 0) return eligibilityRow(order, sub, ZERO_AMOUNT, "NO_ELIGIBLE_AMOUNT");
        return eligibilityRow(order, sub, balance.remaining(), null);
    }

    private static InvoiceEligibility eligibilityRow(Order order, SubOrder sub, BigDecimal amount, String reason) {
        return new InvoiceEligibility(order.orderNo(), sub.subOrderNo(), sub.merchantId(), CURRENCY,
                money(amount), reason == null, reason);
    }

    private Balance balance(long subOrderId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(i.payable_amount - COALESCE((
                           SELECT SUM(r.amount) FROM trade_refund r
                           WHERE r.order_item_id=i.id AND r.status='SUCCESS'
                       ),0)),0) AS remaining,
                       EXISTS(SELECT 1 FROM trade_order_item ri JOIN trade_refund pr ON pr.order_item_id=ri.id
                              WHERE ri.sub_order_id=? AND pr.status='PROCESSING') AS refund_processing,
                       EXISTS(SELECT 1 FROM trade_invoice_claim c WHERE c.sub_order_id=?) AS already_claimed
                FROM trade_order_item i WHERE i.sub_order_id=?
                """, (rs, row) -> new Balance(rs.getBigDecimal("remaining").max(ZERO_AMOUNT),
                rs.getBoolean("refund_processing"), rs.getBoolean("already_claimed")),
                subOrderId, subOrderId, subOrderId);
    }

    private Order ownedOrder(String orderNo, long buyerId) {
        var orders = jdbc.query("""
                SELECT o.id,o.order_no,o.user_id,o.status,p.id IS NOT NULL AS successful_payment
                FROM trade_order o
                LEFT JOIN trade_payment p ON p.id=o.paid_payment_id AND p.order_id=o.id AND p.status='SUCCESS'
                WHERE o.order_no=?
                """, (rs, row) -> new Order(rs.getLong("id"), rs.getString("order_no"), rs.getLong("user_id"),
                rs.getString("status"), rs.getBoolean("successful_payment")), orderNo);
        if (orders.isEmpty()) throw new BusinessException("TR40404", "订单不存在");
        Order order = orders.getFirst();
        if (order.buyerId() != buyerId) throw new BusinessException("TR40940", "订单与买家不匹配");
        return order;
    }

    private List<SubOrder> subOrders(long orderId) {
        return jdbc.query(SELECT_SUB_ORDERS + " WHERE order_id=? ORDER BY id", SUB_ORDER, orderId);
    }

    private static String money(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    private record Order(long id, String orderNo, long buyerId, String status, boolean successfulPayment) {}
    private record SubOrder(long id, String subOrderNo, long merchantId, String status) {}
    private record Balance(BigDecimal remaining, boolean processing, boolean claimed) {}
    private record StoredClaim(long buyerId, InvoiceClaim result) {}

    record SupportOrder(String orderNo, long buyerId, String status, List<SupportSubOrder> subOrders) {}
    record SupportSubOrder(String subOrderNo, long merchantId, String status) {}
    record InvoiceEligibility(String orderNo, String subOrderNo, long merchantId, String currency,
                              String eligibleAmount, boolean eligible, String reason) {}
    record InvoiceClaimRequest(@NotBlank @Size(max = 64) String applicationNo, @NotBlank @Size(max = 64) String orderNo,
                               @NotBlank @Size(max = 64) String subOrderNo, @Positive long buyerId) {}
    record InvoiceClaim(String applicationNo, String orderNo, String subOrderNo, long merchantId,
                        String amount, String currency) {}
}
