package com.geekmall.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AnalyticsActorKeys;
import com.geekmall.common.security.AuthPrincipal;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

import static org.assertj.core.api.Assertions.*;

class TurnAttributionTest {
    private static final String SECRET = "analytics-fixture-key";
    private static final String SESSION = "89b993e4-c099-4dff-8578-1d840af717fe";
    private static final AuthPrincipal USER = new AuthPrincipal(4, "fixture", "USER", null, null, Set.of("USER"), Set.of());

    @Test
    void eventAndAttributionUseTheCommittedTurnAndOriginalUuid() throws Exception {
        var env = GuardrailsAndCapabilitiesTest.setupOrchestrator("http://127.0.0.1:9", "", SECRET);
        var conversation = conversation(env);
        Map<String, Object> accepted = env.turns().accept(conversation, USER.userId(), "once", "prompt", "GUIDE", SESSION);
        String turnId = accepted.get("id").toString();
        String conversationNo = conversation.get("conversation_no").toString();
        env.turns().execute(accepted, () -> successfulTurn(env, conversationNo));
        var replay = env.turns().accept(conversation, USER.userId(), "once", "prompt", "GUIDE", null);
        env.turns().execute(replay, () -> fail("Completed turn was executed again"));
        String wire = env.jdbc().queryForObject("SELECT payload_json FROM ai_turn_outbox", String.class);
        var event = new ObjectMapper().readTree(wire);
        assertThat(event.path("eventType").asText()).isEqualTo("ai.turn.completed.v1");
        assertThat(event.path("producer").asText()).isEqualTo("geek-ai");
        assertThat(event.path("version").asInt()).isEqualTo(1);
        assertThat(event.path("aggregateId").asText()).isEqualTo(turnId);
        String actorKey = AnalyticsActorKeys.user(SECRET.getBytes(StandardCharsets.UTF_8), USER.userId());
        var payload = env.attribution().find(turnId, actorKey, SESSION.toUpperCase(java.util.Locale.ROOT));
        assertThat(payload).containsExactlyInAnyOrderEntriesOf(Map.of("turnId", turnId, "conversationNo", conversationNo,
                "actorKey", actorKey, "sessionKey", SESSION, "source", "LIVE",
                "occurredAt", event.path("occurredAt").asText()));
        assertThat(Instant.parse(payload.get("occurredAt").toString())).isBeforeOrEqualTo(Instant.now());
        assertThatThrownBy(() -> env.attribution().find(turnId, "wrong-actor", SESSION))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.code()).isEqualTo("AI40916"));
    }

    @Test
    void incompleteStreamRollsBackOutboxAndFinalAnswer() {
        var env = GuardrailsAndCapabilitiesTest.setupOrchestrator("http://127.0.0.1:9", "", SECRET);
        var conversation = conversation(env);
        var accepted = env.turns().accept(conversation, USER.userId(), "stream", "prompt", "GUIDE", SESSION);
        assertThatThrownBy(() -> env.turns().execute(accepted,
                () -> successfulTurn(env, conversation.get("conversation_no").toString()),
                pending -> { throw new CancellationException(); })).isInstanceOf(CancellationException.class);
        assertThat(env.jdbc().queryForObject("SELECT COUNT(*) FROM ai_turn_outbox", Integer.class)).isZero();
        assertThat(env.jdbc().queryForObject("SELECT COUNT(*) FROM ai_message", Integer.class)).isZero();
        assertThat(env.jdbc().queryForObject("SELECT status FROM ai_turn", String.class)).isEqualTo("CANCELLED");
        assertThatThrownBy(() -> env.attribution().find(accepted.get("id").toString(), "actor", SESSION))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.code()).isEqualTo("AI40416"));
        assertThat(TurnAttribution.sessionKey("89b993e4-c099-1dff-8578-1d840af717fe")).isNull();
    }

    private static Map<String, Object> conversation(GuardrailsAndCapabilitiesTest.Env env) {
        env.orchestrator().createConversation(USER, "GUIDE", Map.of());
        return env.jdbc().queryForMap("SELECT * FROM ai_conversation");
    }

    private static Map<String, Object> successfulTurn(GuardrailsAndCapabilitiesTest.Env env, String conversationNo) {
        env.turns().stageFinalAnswer(() -> env.jdbc().update("INSERT INTO ai_message(id,role,content) VALUES(1,'ASSISTANT','answer')"),
                conversationNo);
        return new LinkedHashMap<>(Map.of("content", "answer"));
    }
}
