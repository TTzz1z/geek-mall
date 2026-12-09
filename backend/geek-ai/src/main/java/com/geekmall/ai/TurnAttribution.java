package com.geekmall.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import com.geekmall.common.messaging.ConfirmedOutbox;
import com.geekmall.common.security.AnalyticsActorKeys;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
class TurnAttribution {
    static final String TYPE = "ai.turn.completed.v1";
    private static final String EXCHANGE = "geek.domain.events";
    private static final Pattern SESSION = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}", Pattern.CASE_INSENSITIVE);
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final byte[] secret;
    private final ConfirmedOutbox publisher;

    TurnAttribution(JdbcTemplate jdbc, ObjectMapper mapper, RabbitTemplate rabbit,
                    @Value("${geek.analytics.actor-secret:}") String secret) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.secret = secret.isBlank() ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
        this.publisher = new ConfirmedOutbox(jdbc, rabbit, "ai_turn_outbox", EXCHANGE, Set.of());
    }

    static String sessionKey(String value) {
        return value != null && SESSION.matcher(value).matches() ? value.toLowerCase(Locale.ROOT) : null;
    }

    void completed(String turnId, String conversationNo, long userId, String sessionKey) {
        if (secret.length == 0) return;
        var payload = new LinkedHashMap<String, Object>();
        payload.put("turnId", turnId);
        payload.put("conversationNo", conversationNo);
        payload.put("actorKey", AnalyticsActorKeys.user(secret, userId));
        payload.put("sessionKey", sessionKey);
        payload.put("source", "LIVE");
        String eventId = UUID.randomUUID().toString();
        var envelope = Map.of("eventId", eventId, "eventType", TYPE, "aggregateId", turnId,
                "producer", "geek-ai", "version", 1, "occurredAt", Instant.now().toString(), "payload", payload);
        try {
            jdbc.update("""
                    INSERT INTO ai_turn_outbox(id,event_id,aggregate_id,event_type,payload_json)
                    VALUES(?,?,?,?,?)
                    """, DistributedId.next(), eventId, turnId, TYPE, mapper.writeValueAsString(envelope));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode turn completion", e);
        }
    }

    Map<String, Object> find(String turnId, String actorKey, String sessionKey) {
        var rows = jdbc.queryForList("""
                SELECT payload_json FROM ai_turn_outbox WHERE aggregate_id=? AND event_type=?
                """, String.class, turnId, TYPE);
        if (rows.isEmpty()) throw new BusinessException("AI40416", "Turn attribution was not found");
        try {
            var envelope = mapper.readTree(rows.getFirst());
            var payload = envelope.path("payload");
            String session = sessionKey(sessionKey);
            if (session == null || !Objects.equals(actorKey, payload.path("actorKey").asText())
                    || !session.equals(payload.path("sessionKey").asText())) {
                throw new BusinessException("AI40916", "Turn attribution does not match");
            }
            var result = mapper.convertValue(payload,
                    new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
            result.put("occurredAt", envelope.path("occurredAt").asText());
            return result;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Cannot decode turn completion", e);
        }
    }

    @Bean
    TopicExchange aiDomainEvents() {
        return new TopicExchange(EXCHANGE, true, false);
    }

    @Scheduled(fixedDelayString = "${geek.analytics.outbox-delay-ms:5000}")
    void publish() {
        if (secret.length != 0) publisher.publish();
    }
}
