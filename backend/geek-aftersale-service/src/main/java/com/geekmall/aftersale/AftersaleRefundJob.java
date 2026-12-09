package com.geekmall.aftersale;

import com.geekmall.common.domain.DistributedId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;

@Component
class AftersaleRefundJob {
    private static final Logger log = LoggerFactory.getLogger(AftersaleRefundJob.class);
    private static final String DUE = """
            status='REFUNDING' AND (refund_retry_at IS NULL OR refund_retry_at<=CURRENT_TIMESTAMP)
            """;
    private final JdbcTemplate jdbc;
    private final TradeRefundClient refunds;
    private final TransactionTemplate tx;

    AftersaleRefundJob(JdbcTemplate jdbc, TradeRefundClient refunds, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.refunds = refunds;
        this.tx = new TransactionTemplate(manager);
    }

    @Scheduled(fixedDelayString = "${geek.refund.interval:2000}")
    void advanceRefunds() {
        var rows = jdbc.queryForList("""
                SELECT id,aftersale_no,order_no,order_item_id,quantity,approved_amount,refund_retry_count
                FROM aftersale_order WHERE
                """ + DUE + " ORDER BY refund_retry_at,id LIMIT 20");
        for (var row : rows) {
            long id = ((Number) row.get("id")).longValue();
            int attempts = ((Number) row.get("refund_retry_count")).intValue();
            int delay = 2 << Math.min(attempts, 7);
            if (jdbc.update("""
                    UPDATE aftersale_order SET refund_retry_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP),
                      refund_retry_count=refund_retry_count+1 WHERE id=? AND refund_retry_count=? AND
                    """ + DUE, Math.max(delay, 15), id, attempts) == 0) continue;
            String no = String.valueOf(row.get("aftersale_no"));
            String orderNo = String.valueOf(row.get("order_no"));
            String requestId = MDC.get("request_id");
            try {
                BigDecimal approved = (BigDecimal) row.get("approved_amount");
                TradeRefundClient.RefundResult result = refunds.refundDetail(
                        orderNo,
                        ((Number) row.get("order_item_id")).longValue(),
                        no,
                        ((Number) row.get("quantity")).intValue(),
                        approved);
                String status = result.status();
                if ("SUCCESS".equals(status)) {
                    BigDecimal actual = result.actualAmount() != null
                            ? result.actualAmount()
                            : (approved != null && approved.signum() > 0 ? approved : null);
                    tx.executeWithoutResult(s -> finish(id, "COMPLETED", "退款已成功", actual));
                    log.info("aftersale.refund.completed orderNo={} aftersaleNo={} requestId={}", orderNo, no, requestId);
                } else if ("REJECTED".equals(status)) {
                    tx.executeWithoutResult(s -> finish(id, "REJECTED", "交易服务拒绝退款请求", null));
                    log.warn("aftersale.refund.rejected orderNo={} aftersaleNo={} requestId={}", orderNo, no, requestId);
                } else if ("PROCESSING".equals(status)) {
                    jdbc.update("""
                            UPDATE aftersale_order SET refund_retry_count=0,
                              refund_retry_at=TIMESTAMPADD(SECOND,5,CURRENT_TIMESTAMP)
                            WHERE id=? AND status='REFUNDING' AND refund_retry_count=?
                            """, id, attempts + 1);
                } else {
                    log.warn("aftersale.refund.unexpected_status orderNo={} aftersaleNo={} status={} requestId={}",
                            orderNo, no, status, requestId);
                }
            } catch (RuntimeException e) {
                log.warn("aftersale.refund.sync_failed orderNo={} aftersaleNo={} attempt={} requestId={} error={}",
                        orderNo, no, attempts + 1, requestId, e.getClass().getSimpleName());
            }
        }
    }

    private void finish(long id, String status, String reason, BigDecimal actualAmount) {
        int updated;
        if ("COMPLETED".equals(status) && actualAmount != null) {
            updated = jdbc.update("""
                    UPDATE aftersale_order
                    SET status=?, actual_refund_amount=?, refund_retry_at=NULL, updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='REFUNDING'
                    """, status, actualAmount, id);
        } else {
            updated = jdbc.update("""
                    UPDATE aftersale_order SET status=?,refund_retry_at=NULL,updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='REFUNDING'
                    """, status, id);
        }
        if (updated == 1) {
            jdbc.update("""
                    INSERT INTO aftersale_log(id,aftersale_id,from_status,to_status,operator_type,operator_id,reason,created_at)
                    VALUES(?,?,'REFUNDING',?,'SYSTEM',0,?,CURRENT_TIMESTAMP)
                    """, DistributedId.next(), id, status, reason);
        }
    }
}
