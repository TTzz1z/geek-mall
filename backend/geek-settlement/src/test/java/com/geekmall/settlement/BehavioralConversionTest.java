package com.geekmall.settlement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AnalyticsActorKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.geekmall.settlement.BehavioralEventConsumer.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BehavioralConversionTest {
    private static final String FIRST = actor(17);
    private static final String SECOND = actor(18);
    private static final String VISITOR = AnalyticsActorKeys.visitor("test-key".getBytes(StandardCharsets.UTF_8), "visitor");
    private static final String SESSION = "89b993e4-c099-4dff-8578-1d840af717fe";
    private static final String SECOND_SESSION = "8f44afb1-d07c-4600-9d56-3b23c93be391";
    private static final LocalDate DAY = LocalDate.parse("2026-07-16");
    private static final Instant TIME = Instant.parse("2026-07-16T23:55:00Z");

    private final MutableClock clock = new MutableClock();
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;
    private BehavioralEventConsumer consumer;
    private BehavioralConversion conversion;
    private TransactionTemplate tx;
    private long nextId;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = SettlementTestDatabase.create();
        SettlementTestDatabase.behavioral(jdbc);
        consumer = new BehavioralEventConsumer(jdbc, mapper, clock);
        conversion = new BehavioralConversion(jdbc, clock);
        tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        clock.now = TIME.plusSeconds(3600);
    }

    @Test
    void lateOrderOfDeliveryRecomputesAndDemotesLaterExposureToFirstVariant() throws Exception {
        var payment = payment("O1", "PAY1", "P1", FIRST, SESSION, "T1", "E1", "LIVE");
        send(PAYMENT, "event-paid-1", TIME.plusSeconds(120), payment);
        send(PAYMENT, "event-paid-1", TIME.plusSeconds(121), payment("O2", "PAY2", "P1", FIRST, SESSION, "T1", "E1", "LIVE"));
        send(PAYMENT, TIME.plusSeconds(122), payment("O1", "PAY2", "P1", FIRST, SESSION, "T1", "E1", "LIVE"));
        send(PAYMENT, TIME.plusSeconds(123), payment("O2", "PAY1", "P1", FIRST, SESSION, "T1", "E1", "LIVE"));
        assertThat(conversion.report(DAY, DAY, null).dataSource()).isEqualTo("EMPTY");

        send(EXPOSURE, TIME.plusSeconds(600), exposure("E2", "A2", FIRST, "USER", SESSION, "B", "LIVE"));
        assertThat(conversion.report(DAY.plusDays(1), DAY.plusDays(1), "HOME").rows())
                .singleElement().extracting(BehavioralConversion.Row::variantCode).isEqualTo("B");
        send(PREVIEW, TIME.plusSeconds(60), preview("P1", FIRST, SESSION, "T1", "E1", "LIVE"));
        send(TURN, TIME, turn("T1", FIRST, SESSION, "LIVE"));
        assertThat(metric("AI_CONVERT_RATE").numerator()).isEqualTo(1);
        send(EXPOSURE, TIME.minusSeconds(60), exposure("E1", "A1", FIRST, "USER", SESSION, "A", "LIVE"));
        send(EXPOSURE, TIME.minusSeconds(30), exposure("E3", "A1", FIRST, "USER", SESSION, "B", "LIVE"));
        send(TURN, TIME, turn("T2", FIRST, SESSION, "LIVE"));
        send(TURN, TIME, turn("T1", SECOND, SESSION, "LIVE"));
        send(EXPOSURE, TIME, exposure("EG", "AG", VISITOR, "VISITOR", SESSION, "A", "LIVE"));

        var ai = metric("AI_CONVERT_RATE");
        var ab = metric("AB_PAID_CONVERT_RATE");
        assertThat(ai.denominator()).isEqualTo(1);
        assertThat(ai.rate()).isEqualByComparingTo("1.0");
        assertThat(ab.variantCode()).isEqualTo("A");
        assertThat(ab.numerator()).isEqualTo(1);
        assertThat(ab.denominator()).isEqualTo(1);
        assertThat(ab.provisional()).isTrue();
        assertThat(conversion.report(DAY, DAY, "HOME").rows()).containsExactly(ab);
        assertThat(conversion.report(DAY.plusDays(1), DAY.plusDays(1), "HOME").rows()).isEmpty();
        assertThat(conversion.report(DAY, DAY, "HOME").diagnostics()).containsExactly(
                new BehavioralConversion.Diagnostic(DAY.toString(), "HOME", "A", 1, 2));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM behavioral_payment", Long.class)).isEqualTo(1);
    }

    @Test
    void excludesCrossAccountSessionNullAndExactEventTimeBoundaries() throws Exception {
        send(TURN, TIME, turn("T1", FIRST, SESSION, "LIVE"));
        send(TURN, TIME, turn("NULL", FIRST, null, "LIVE"));
        send(EXPOSURE, TIME, exposure("E1", "A1", FIRST, "USER", SESSION, "A", "LIVE"));
        send(PREVIEW, TIME, preview("CROSS", SECOND, SESSION, "T1", "E1", "LIVE"));
        send(PREVIEW, TIME, preview("SESSION", FIRST, SECOND_SESSION, "T1", "E1", "LIVE"));
        send(PREVIEW, TIME, preview("NULL", FIRST, null, "NULL", "E1", "LIVE"));
        send(PREVIEW, TIME, preview("EXACT", FIRST, SESSION, "T1", "E1", "LIVE"));
        send(PAYMENT, TIME, payment("O1", "PAY1", "CROSS", SECOND, SESSION, "T1", "E1", "LIVE"));
        send(PAYMENT, TIME, payment("O2", "PAY2", "SESSION", FIRST, SECOND_SESSION, "T1", "E1", "LIVE"));
        send(PAYMENT, TIME, payment("O3", "PAY3", "NULL", FIRST, null, "NULL", "E1", "LIVE"));
        send(PAYMENT, TIME.plusSeconds(86_400), payment("O4", "PAY4", "EXACT", FIRST, SESSION, "T1", null, "LIVE"));
        send(PAYMENT, TIME.plusSeconds(7 * 86_400), payment("O5", "PAY5", "EXACT", FIRST, SESSION, null, "E1", "LIVE"));
        send(PAYMENT, TIME.minusNanos(1), payment("O6", "PAY6", "EXACT", FIRST, SESSION, "T1", "E1", "LIVE"));
        send(PAYMENT, TIME, payment("O7", "PAY7", "EXACT", SECOND, SESSION, "T1", "E1", "LIVE"));
        assertThat(metric("AI_CONVERT_RATE").denominator()).isEqualTo(1);
        assertThat(metric("AI_CONVERT_RATE").numerator()).isZero();
        assertThat(metric("AB_PAID_CONVERT_RATE").numerator()).isZero();

        send(PAYMENT, TIME.plusSeconds(86_400).minusNanos(1),
                payment("O8", "PAY8", "EXACT", FIRST, SESSION, "T1", null, "LIVE"));
        assertThat(metric("AI_CONVERT_RATE").numerator()).isEqualTo(1);
    }

    @Test
    void freezesAtDayEndPlusWindowAndSeventyTwoHoursButPersistsLateFacts() throws Exception {
        send(TURN, TIME, turn("T1", FIRST, SESSION, "LIVE"));
        send(PREVIEW, TIME, preview("P1", FIRST, SESSION, "T1", null, "LIVE"));
        send(TURN, TIME, turn("T2", SECOND, SESSION, "LIVE"));
        send(PREVIEW, TIME, preview("P2", SECOND, SESSION, "T2", null, "LIVE"));
        Instant closes = Instant.ofEpochMilli(BehavioralConversion.closesAt(DAY, BehavioralConversion.AI_WINDOW_SECONDS));
        clock.now = closes.minusMillis(1);
        send(PAYMENT, TIME, payment("O1", "PAY1", "P1", FIRST, SESSION, "T1", null, "LIVE"));
        assertThat(metric("AI_CONVERT_RATE").provisional()).isTrue();
        clock.now = closes;
        send(PAYMENT, TIME, payment("O2", "PAY2", "P2", SECOND, SESSION, "T2", null, "LIVE"));
        send(TURN, TIME, turn("T3", actor(19), SESSION, "LIVE"));
        assertThat(metric("AI_CONVERT_RATE").provisional()).isFalse();
        assertThat(metric("AI_CONVERT_RATE").denominator()).isEqualTo(2);
        assertThat(metric("AI_CONVERT_RATE").numerator()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM behavioral_payment", Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM behavioral_ai_turn", Long.class)).isEqualTo(3);
    }

    @Test
    void seedAndLegacyPaymentDoNotCreateConversionAndGuestOnlyStaysEmpty() throws Exception {
        send(TURN, TIME, turn("T1", FIRST, SESSION, "SEED"));
        send(EXPOSURE, TIME, exposure("E1", "A1", FIRST, "USER", SESSION, "A", "SEED"));
        send(PREVIEW, TIME, preview("P1", FIRST, SESSION, "T1", "E1", "SEED"));
        send(PAYMENT, TIME, payment("O1", "PAY1", "P1", FIRST, SESSION, "T1", "E1", "SEED"));
        send(PAYMENT, TIME, Map.of("orderNo", "LEGACY", "paymentNo", "OLD"));
        send(EXPOSURE, TIME, exposure("G1", "GA1", VISITOR, "VISITOR", null, "A", "LIVE"));

        var report = conversion.report(DAY, DAY, null);
        assertThat(report.dataSource()).isEqualTo("EMPTY");
        assertThat(report.rows()).isEmpty();
        assertThat(report.diagnostics()).singleElement().extracting(BehavioralConversion.Diagnostic::guestExposureCount).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM behavioral_event_receipt", Long.class)).isEqualTo(2);
        assertThat(BehavioralConversion.rate(0, 0)).isNull();
        assertThat(conversion.report(DAY, DAY.plusDays(30), null).rows()).isEmpty();
        assertThatThrownBy(() -> conversion.report(DAY, DAY.plusDays(31), null)).isInstanceOf(BusinessException.class);
    }

    private BehavioralConversion.Row metric(String code) {
        return conversion.report(DAY, DAY, null).rows().stream().filter(r -> code.equals(r.metricCode())).findFirst().orElseThrow();
    }

    private void send(String type, Instant time, Map<String, Object> payload) throws Exception {
        send(type, "event-" + ++nextId, time, payload);
    }

    private void send(String type, String eventId, Instant time, Map<String, Object> payload) throws Exception {
        String json = mapper.writeValueAsString(Map.of("eventId", eventId, "eventType", type,
                "occurredAt", time.toString(), "payload", payload));
        tx.executeWithoutResult(s -> consumer.consume(json));
    }

    private static Map<String, Object> turn(String turnId, String actor, String session, String source) {
        return attributed(Map.of("turnId", turnId, "conversationNo", "CONV"), actor, session, source);
    }

    private static Map<String, Object> preview(String id, String actor, String session, String turn, String exposure, String source) {
        var p = attributed(Map.of("previewId", id, "checkoutSource", "CART"), actor, session, source);
        if (turn != null) p.put("aiTurnId", turn);
        if (exposure != null) p.put("exposureId", exposure);
        return p;
    }

    private static Map<String, Object> payment(String order, String no, String preview, String actor,
                                                String session, String turn, String exposure, String source) {
        return Map.of("orderNo", order, "paymentNo", no, "attribution", preview(preview, actor, session, turn, exposure, source));
    }

    private static Map<String, Object> exposure(String id, String assignment, String actor, String kind,
                                                 String session, String variant, String source) {
        return attributed(Map.of("exposureId", id, "assignmentId", assignment, "experimentCode", "HOME",
                "variantCode", variant, "actorKind", kind, "pageCode", "HOME", "pageVersion", "1"), actor, session, source);
    }

    private static Map<String, Object> attributed(Map<String, Object> fields, String actor, String session, String source) {
        var payload = new LinkedHashMap<>(fields);
        payload.put("actorKey", actor);
        payload.put("sessionKey", session);
        payload.put("source", source);
        return payload;
    }

    private static String actor(int id) {
        return AnalyticsActorKeys.user("test-key".getBytes(StandardCharsets.UTF_8), id);
    }

    private static final class MutableClock extends Clock {
        private Instant now;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
