package com.geekmall.settlement;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;

@Configuration(proxyBeanMethods = false)
class SettlementEvents {
    static final String BEHAVIOR_QUEUE = "settlement.behavioral.v1.q";
    static final String ADJUSTMENT_QUEUE = "settlement.invoice-adjustment.v1.q";
    static final String ADJUSTMENT = "trade.invoice.adjustment-required.v1";

    @Bean
    Declarables settlementBindings() {
        var exchange = new DirectExchange("geek.domain.events", true, false);
        var behavior = QueueBuilder.durable(BEHAVIOR_QUEUE).build();
        var adjustment = QueueBuilder.durable(ADJUSTMENT_QUEUE).build();
        List<Declarable> declarations = new java.util.ArrayList<>(List.of(exchange, behavior, adjustment));
        for (String type : List.of(BehavioralEventConsumer.TURN, BehavioralEventConsumer.EXPOSURE,
                BehavioralEventConsumer.PREVIEW, BehavioralEventConsumer.PAYMENT)) {
            declarations.add(BindingBuilder.bind(behavior).to(exchange).with(type));
        }
        declarations.add(BindingBuilder.bind(adjustment).to(exchange).with(ADJUSTMENT));
        return new Declarables(declarations);
    }

    static Event parse(ObjectMapper mapper, String body) {
        try {
            JsonNode root = mapper.readTree(body);
            if (root == null || !root.path("payload").isObject()) throw invalid();
            Instant occurred = Instant.parse(text(root, "occurredAt", 40));
            int year = occurred.atOffset(java.time.ZoneOffset.UTC).getYear();
            if (year < 1000 || year > 9998) throw invalid();
            return new Event(text(root, "eventId", 128), text(root, "eventType", 80), occurred, root.path("payload"));
        } catch (JsonProcessingException | DateTimeParseException e) {
            throw new AmqpRejectAndDontRequeueException("Invalid settlement event", e);
        }
    }

    static String optional(JsonNode payload, String name, int maxLength) {
        return payload.hasNonNull(name) ? text(payload, name, maxLength) : null;
    }

    static String text(JsonNode payload, String name, int maxLength) {
        JsonNode node = payload.path(name);
        if (!node.isTextual() || node.asText().isBlank() || node.asText().length() > maxLength) throw invalid();
        return node.asText();
    }

    static AmqpRejectAndDontRequeueException invalid() {
        return new AmqpRejectAndDontRequeueException("Invalid settlement event");
    }

    record Event(String id, String type, Instant occurredAt, JsonNode payload) {}
}
