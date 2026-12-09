package com.geekmall.settlement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

@Component
class BehavioralEventConsumer {
    static final String TURN = "ai.turn.completed.v1";
    static final String EXPOSURE = "marketing.ab.exposed.v1";
    static final String PREVIEW = "trade.checkout.previewed.v1";
    static final String PAYMENT = "payment.payment.succeeded.v1";
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Autowired
    BehavioralEventConsumer(JdbcTemplate jdbc, ObjectMapper mapper) {
        this(jdbc, mapper, Clock.systemUTC());
    }

    BehavioralEventConsumer(JdbcTemplate jdbc, ObjectMapper mapper, Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
    }

    @RabbitListener(queues = SettlementEvents.BEHAVIOR_QUEUE)
    @Transactional
    public void consume(String body) {
        var event = SettlementEvents.parse(mapper, body);
        JsonNode payload = event.payload();
        if (PAYMENT.equals(event.type())) {
            var attribution = payload.path("attribution");
            if (payload.has("source") && !live(payload)) return;
            if (!attribution.isMissingNode() && !attribution.isNull() && !live(attribution)) return;
        } else if (!live(payload)) {
            return;
        }

        long received = clock.millis();
        try {
            jdbc.update("INSERT INTO behavioral_event_receipt(event_id) VALUES(?)", event.id());
        } catch (DuplicateKeyException replay) {
            return;
        }
        try {
            switch (event.type()) {
                case TURN -> turn(event, received);
                case EXPOSURE -> exposure(event, received);
                case PREVIEW -> preview(event, received);
                case PAYMENT -> payment(event, received);
                default -> throw SettlementEvents.invalid();
            }
        } catch (DuplicateKeyException replay) {
            // Retain the receipt for replays that arrive with a different event ID.
        }
    }

    private void turn(SettlementEvents.Event event, long received) {
        var p = event.payload();
        var day = cohortDay(event.occurredAt());
        jdbc.update("""
                INSERT INTO behavioral_ai_turn(turn_id,actor_key,session_key,cohort_date,occurred_sec,received_ms,closes_ms)
                VALUES(?,?,?,?,?,?,?)
                """, SettlementEvents.text(p, "turnId", 128), actor(p, "USER"), session(p), day,
                epochSeconds(event.occurredAt()), received, BehavioralConversion.closesAt(day, BehavioralConversion.AI_WINDOW_SECONDS));
    }

    private void exposure(SettlementEvents.Event event, long received) {
        var p = event.payload();
        String kind = SettlementEvents.text(p, "actorKind", 8);
        var day = cohortDay(event.occurredAt());
        jdbc.update("""
                INSERT INTO behavioral_ab_exposure(exposure_id,assignment_id,experiment_code,variant_code,actor_key,
                    actor_kind,session_key,cohort_date,occurred_sec,received_ms,closes_ms)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """, SettlementEvents.text(p, "exposureId", 128), SettlementEvents.text(p, "assignmentId", 128),
                SettlementEvents.text(p, "experimentCode", 64), SettlementEvents.text(p, "variantCode", 32),
                actor(p, kind), kind, session(p), day, epochSeconds(event.occurredAt()), received,
                BehavioralConversion.closesAt(day, BehavioralConversion.AB_WINDOW_SECONDS));
    }

    private void preview(SettlementEvents.Event event, long received) {
        var p = event.payload();
        jdbc.update("""
                INSERT INTO behavioral_checkout_preview(preview_id,actor_key,session_key,ai_turn_id,exposure_id,
                    occurred_sec,received_ms)
                VALUES(?,?,?,?,?,?,?)
                """, SettlementEvents.text(p, "previewId", 128), actor(p, "USER"), session(p),
                SettlementEvents.optional(p, "aiTurnId", 128), SettlementEvents.optional(p, "exposureId", 128),
                epochSeconds(event.occurredAt()), received);
    }

    private void payment(SettlementEvents.Event event, long received) {
        var p = event.payload();
        var a = p.path("attribution");
        boolean attributed = !a.isMissingNode() && !a.isNull();
        jdbc.update("""
                INSERT INTO behavioral_payment(order_no,payment_no,preview_id,actor_key,session_key,ai_turn_id,
                    exposure_id,occurred_sec,received_ms)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, SettlementEvents.text(p, "orderNo", 128), SettlementEvents.text(p, "paymentNo", 128),
                attributed ? SettlementEvents.text(a, "previewId", 128) : null,
                attributed ? actor(a, "USER") : null, session(a),
                SettlementEvents.optional(a, "aiTurnId", 128), SettlementEvents.optional(a, "exposureId", 128),
                epochSeconds(event.occurredAt()), received);
    }

    private static BigDecimal epochSeconds(Instant occurred) {
        return BigDecimal.valueOf(occurred.getEpochSecond()).add(BigDecimal.valueOf(occurred.getNano(), 9));
    }

    private static boolean live(JsonNode payload) {
        return "LIVE".equals(payload.path("source").asText());
    }

    private static LocalDate cohortDay(Instant time) {
        return time.atOffset(ZoneOffset.UTC).toLocalDate();
    }

    private static String actor(JsonNode payload, String kind) {
        String value = SettlementEvents.text(payload, "actorKey", 64);
        String prefix = switch (kind) {
            case "USER" -> "u1.";
            case "VISITOR" -> "v1.";
            default -> throw SettlementEvents.invalid();
        };
        if (!value.startsWith(prefix) || !value.substring(prefix.length()).matches("[A-Za-z0-9_-]{43}")) {
            throw SettlementEvents.invalid();
        }
        return value;
    }

    private static String session(JsonNode payload) {
        String value = SettlementEvents.optional(payload, "sessionKey", 36);
        if (value != null && !value.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
            throw SettlementEvents.invalid();
        }
        return value == null ? null : value.toLowerCase(java.util.Locale.ROOT);
    }
}
