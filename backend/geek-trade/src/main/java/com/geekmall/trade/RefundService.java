package com.geekmall.trade;

import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.Set;

@Service
class RefundService {
    private static final Logger log = LoggerFactory.getLogger(RefundService.class);
    private final JdbcTemplate jdbc;
    private final SettlementClient settlement;
    private final TradeTasks tasks;
    private final TradeOrderSupportService invoices;
    private final TransactionTemplate tx;

    RefundService(JdbcTemplate jdbc, SettlementClient settlement, TradeTasks tasks,
                  TradeOrderSupportService invoices, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.settlement = settlement;
        this.tasks = tasks;
        this.invoices = invoices;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @Transactional
    Map<String, Object> refund(String orderNo, long itemId, String aftersaleId, int qty, BigDecimal approvedAmount) {
        var items = jdbc.queryForList("""
                SELECT i.id,i.order_id,i.sub_order_id,i.quantity,i.aftersale_qty,i.payable_amount,o.status,o.paid_payment_id
                FROM trade_order_item i JOIN trade_order o ON o.id=i.order_id
                WHERE i.id=? AND o.order_no=? FOR UPDATE
                """, itemId, orderNo);
        if (items.isEmpty()) throw new BusinessException("TR40420", "订单项不存在");
        Map<String, Object> item = items.getFirst();
        invoices.lockSubOrder(((Number) item.get("sub_order_id")).longValue());
        var old = jdbc.queryForList("""
                SELECT refund_no AS refundNo,amount,status,order_item_id,quantity
                FROM trade_refund WHERE aftersale_id=? FOR UPDATE
                """, aftersaleId);
        if (!old.isEmpty()) {
            var row = old.getFirst();
            long oldItemId = ((Number) row.get("order_item_id")).longValue();
            int oldQty = ((Number) row.get("quantity")).intValue();
            BigDecimal oldAmount = toBigDecimal(row.get("amount"));
            if (oldItemId != itemId || oldQty != qty
                    || (approvedAmount != null && approvedAmount.compareTo(oldAmount) != 0)) {
                throw new BusinessException("TR40923", "售后单已绑定其他退款请求");
            }
            log.info("trade.refund.requested orderNo={} aftersaleNo={} refundNo={} status={} replay=true requestId={}",
                    orderNo, aftersaleId, row.get("refundNo"), row.get("status"), MDC.get("request_id"));
            return Map.of(
                    "refundNo", String.valueOf(row.get("refundNo")),
                    "amount", oldAmount,
                    "status", String.valueOf(row.get("status")),
                    "orderItemId", oldItemId,
                    "quantity", oldQty,
                    "idempotentReplay", true);
        }
        if (!Set.of("PAID", "PARTIAL_SHIPPED", "SHIPPED", "COMPLETED").contains(item.get("status")) || item.get("paid_payment_id") == null) {
            throw new BusinessException("TR40920", "订单尚未支付，不能退款");
        }
        Map<String, Object> used = jdbc.queryForMap("""
                SELECT COALESCE(SUM(quantity), 0) AS refunded_qty,
                       COALESCE(SUM(amount), 0) AS refunded_amount
                FROM trade_refund
                WHERE order_item_id=? AND status NOT IN ('REJECTED', 'FAILED')
                """, itemId);
        int total = ((Number) item.get("quantity")).intValue();
        int alreadyRefundedQty = ((Number) used.get("refunded_qty")).intValue();
        BigDecimal alreadyRefundedAmount = toBigDecimal(used.get("refunded_amount")).setScale(2, RoundingMode.UNNECESSARY);
        if (qty < 1 || alreadyRefundedQty + qty > total) {
            throw new BusinessException("TR40020", "退款商品数量无效或超过可退数量");
        }
        BigDecimal payable = toBigDecimal(item.get("payable_amount")).setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal remainingPayable = payable.subtract(alreadyRefundedAmount);
        int remainingQty = total - alreadyRefundedQty;
        BigDecimal requested;
        if (approvedAmount != null) {
            if (approvedAmount.compareTo(BigDecimal.ZERO) <= 0 || approvedAmount.stripTrailingZeros().scale() > 2) {
                throw new BusinessException("TR40020", "审核退款金额无效");
            }
            if (alreadyRefundedAmount.add(approvedAmount).compareTo(payable) > 0) {
                throw new BusinessException("TR40922", "审核退款金额超过订单项可退余额");
            }
            requested = approvedAmount.setScale(2, RoundingMode.UNNECESSARY);
        } else {
            if (remainingPayable.compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException("TR40921", "部分退款金额超过订单项可退余额");
            }
            if (alreadyRefundedQty + qty == total) {
                requested = remainingPayable;
            } else {
                requested = remainingPayable.multiply(BigDecimal.valueOf(qty))
                        .divide(BigDecimal.valueOf(remainingQty), 2, RoundingMode.DOWN);
            }
        }
        long id = DistributedId.next();
        String no = "RF" + id;
        jdbc.update("""
                INSERT INTO trade_refund
                  (id,refund_no,payment_id,order_id,order_item_id,aftersale_id,quantity,amount,status,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,'PROCESSING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, no, item.get("paid_payment_id"), item.get("order_id"), itemId, aftersaleId, qty, requested);
        jdbc.update("UPDATE trade_order_item SET aftersale_qty=? WHERE id=?", alreadyRefundedQty + qty, itemId);
        tasks.enqueue("REFUND", aftersaleId);
        log.info("trade.refund.requested orderNo={} aftersaleNo={} refundNo={} status=PROCESSING replay=false requestId={}",
                orderNo, aftersaleId, no, MDC.get("request_id"));
        return Map.of(
                "refundNo", no,
                "amount", requested,
                "status", "PROCESSING",
                "orderItemId", itemId,
                "quantity", qty,
                "idempotentReplay", false);
    }

    boolean settle(String aftersaleId) {
        var rows = jdbc.queryForList("""
                SELECT r.id,r.refund_no,r.order_item_id,r.amount,r.status,i.sub_order_id
                FROM trade_refund r JOIN trade_order_item i ON i.id=r.order_item_id
                WHERE r.aftersale_id=?
                """, aftersaleId);
        if (rows.isEmpty()) return false;
        var refund = rows.getFirst();
        String status = String.valueOf(refund.get("status"));
        if ("SUCCESS".equals(status)) return true;
        if (!"PROCESSING".equals(status)) return false;
        BigDecimal amount = toBigDecimal(refund.get("amount"));
        if (amount.signum() > 0) {
            settlement.refund(String.valueOf(refund.get("refund_no")), ((Number) refund.get("order_item_id")).longValue(), amount);
        }
        long subOrderId = ((Number) refund.get("sub_order_id")).longValue();
        String refundNo = (String) refund.get("refund_no");
        tx.executeWithoutResult(txStatus -> {
            invoices.lockSubOrder(subOrderId);
            int changed = jdbc.update("""
                    UPDATE trade_refund SET status='SUCCESS',channel_refund_no=?,succeeded_at=CURRENT_TIMESTAMP,
                        updated_at=CURRENT_TIMESTAMP WHERE id=? AND status='PROCESSING'
                    """, "MOCK-" + refundNo, refund.get("id"));
            if (changed == 1) invoices.recordRefundAdjustment(subOrderId, refundNo, amount);
        });
        log.info("trade.refund.settled aftersaleNo={} refundNo={} requestId={}",
                aftersaleId, refund.get("refund_no"), MDC.get("request_id"));
        return true;
    }

    private static BigDecimal toBigDecimal(Object v) {
        if (v == null) return BigDecimal.ZERO;
        if (v instanceof BigDecimal bd) return bd;
        return new BigDecimal(String.valueOf(v));
    }
}
