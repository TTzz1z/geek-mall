package com.geekmall.settlement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;

@Component
class InvoiceAdjustments {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    InvoiceAdjustments(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @RabbitListener(queues = SettlementEvents.ADJUSTMENT_QUEUE)
    @Transactional
    public void consume(String message) {
        var event = SettlementEvents.parse(mapper, message);
        if (!SettlementEvents.ADJUSTMENT.equals(event.type())) throw SettlementEvents.invalid();
        var p = event.payload();
        String no = SettlementEvents.text(p, "applicationNo", 64);
        String suborder = SettlementEvents.text(p, "subOrderNo", 64);
        String refundNo = SettlementEvents.text(p, "refundNo", 64);
        String currency = SettlementEvents.text(p, "currency", 3);
        BigDecimal refund = money(p, "refundAmount");
        BigDecimal remaining = money(p, "remainingAmount");
        if (!"CNY".equals(currency) || refund.signum() == 0) throw SettlementEvents.invalid();

        lock(no);
        try {
            jdbc.update("""
                    INSERT INTO invoice_adjustment(refund_no,application_no,sub_order_no,refund_amount,
                        remaining_amount,currency,occurred_at)
                    VALUES(?,?,?,?,?,?,?)
                    """, refundNo, no, suborder, refund, remaining, currency, Timestamp.from(event.occurredAt()));
        } catch (DuplicateKeyException replay) {
            return;
        }
        applyPending(no);
    }

    void lock(String applicationNo) {
        jdbc.update("""
                INSERT INTO invoice_application_lock(application_no) VALUES(?)
                ON DUPLICATE KEY UPDATE application_no=application_no
                """, applicationNo);
    }

    void applyPending(String applicationNo) {
        var application = jdbc.query("""
                SELECT sub_order_no,currency,remaining_amount FROM invoice_application
                WHERE application_no=? AND legacy=FALSE AND status IN ('ISSUED','ADJUSTED','VOIDED') FOR UPDATE
                """, rs -> rs.next() ? new Issued(rs.getString("sub_order_no"), rs.getString("currency"),
                rs.getBigDecimal("remaining_amount")) : null, applicationNo);
        if (application == null) return;
        var adjustments = jdbc.query("""
                SELECT refund_no,remaining_amount FROM invoice_adjustment
                WHERE application_no=? AND sub_order_no=? AND currency=? AND applied_at IS NULL
                ORDER BY occurred_at,refund_no FOR UPDATE
                """, (rs, n) -> new Adjustment(rs.getString("refund_no"), rs.getBigDecimal("remaining_amount")),
                applicationNo, application.suborder(), application.currency());
        if (adjustments.isEmpty()) return;
        BigDecimal remaining = application.remaining();
        for (var adjustment : adjustments) {
            remaining = remaining.min(adjustment.remaining());
            jdbc.update("UPDATE invoice_adjustment SET applied_at=CURRENT_TIMESTAMP WHERE refund_no=?", adjustment.refundNo());
        }
        jdbc.update("""
                UPDATE invoice_application SET remaining_amount=?,status=?,updated_at=CURRENT_TIMESTAMP WHERE application_no=?
                """, remaining, remaining.signum() == 0 ? "VOIDED" : "ADJUSTED", applicationNo);
    }

    private static BigDecimal money(JsonNode payload, String name) {
        String value = SettlementEvents.text(payload, name, 19);
        if (!value.matches("[0-9]{1,16}\\.[0-9]{2}")) throw SettlementEvents.invalid();
        return new BigDecimal(value);
    }

    private record Issued(String suborder, String currency, BigDecimal remaining) {}
    private record Adjustment(String refundNo, BigDecimal remaining) {}
}
