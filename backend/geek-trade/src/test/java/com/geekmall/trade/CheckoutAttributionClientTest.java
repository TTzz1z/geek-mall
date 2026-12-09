package com.geekmall.trade;

import com.geekmall.common.security.AnalyticsActorKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class CheckoutAttributionClientTest {
    private static final String SECRET = "shared-analytics-test-secret";
    private static final String ACTOR = AnalyticsActorKeys.user(SECRET.getBytes(StandardCharsets.UTF_8), 4L);
    private static final String SESSION = "89b993e4-c099-4dff-8578-1d840af717fe";
    private MockRestServiceServer ai;
    private MockRestServiceServer marketing;
    private CheckoutAttributionClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder aiBuilder = RestClient.builder().baseUrl("http://ai.test");
        RestClient.Builder marketingBuilder = RestClient.builder().baseUrl("http://marketing.test");
        ai = MockRestServiceServer.bindTo(aiBuilder).build();
        marketing = MockRestServiceServer.bindTo(marketingBuilder).build();
        client = new CheckoutAttributionClient(aiBuilder.build(), marketingBuilder.build(), "shared-internal-key", SECRET);
    }

    @Test
    void sendsBoundIdentityAndAcceptsOnlyMatchingLiveReferences() {
        ai.expect(requestTo("http://ai.test/api/v1/internal/ai/turns/TURN1/attribution?actorKey=" + ACTOR + "&sessionKey=" + SESSION))
                .andExpect(header("X-Internal-Key", "shared-internal-key"))
                .andRespond(withSuccess(response("turnId", "TURN1", ACTOR, SESSION), APPLICATION_JSON));
        marketing.expect(requestTo("http://marketing.test/api/v1/internal/marketing/exposures/EXPOSURE1/attribution?actorKey="
                        + ACTOR + "&sessionKey=" + SESSION))
                .andExpect(header("X-Internal-Key", "shared-internal-key"))
                .andRespond(withSuccess(response("exposureId", "EXPOSURE1", ACTOR, "db262ab2-c0c8-494d-8c60-93f591e077bf"),
                        APPLICATION_JSON));

        CheckoutAttribution attribution = client.verify(4L, SESSION, new CheckoutController.AttributionRequest("TURN1", "EXPOSURE1"));
        assertThat(attribution.actorKey()).isEqualTo(ACTOR);
        assertThat(attribution.sessionKey()).isEqualTo(SESSION);
        assertThat(attribution.aiTurnId()).isEqualTo("TURN1");
        assertThat(attribution.exposureId()).isNull();
        ai.verify();
        marketing.verify();
    }

    @Test
    void verifiedExposureSurvivesAnAiTimeout() {
        ai.expect(requestTo("http://ai.test/api/v1/internal/ai/turns/TURN1/attribution?actorKey=" + ACTOR + "&sessionKey=" + SESSION))
                .andRespond(withException(new SocketTimeoutException("read timeout")));
        marketing.expect(requestTo("http://marketing.test/api/v1/internal/marketing/exposures/EXPOSURE1/attribution?actorKey="
                        + ACTOR + "&sessionKey=" + SESSION))
                .andExpect(header("X-Internal-Key", "shared-internal-key"))
                .andRespond(withSuccess(response("exposureId", "EXPOSURE1", ACTOR, SESSION), APPLICATION_JSON));
        CheckoutAttribution attribution = client.verify(4L, SESSION,
                new CheckoutController.AttributionRequest("TURN1", "EXPOSURE1"));
        assertThat(attribution.eventPayload()).containsEntry("exposureId", "EXPOSURE1").doesNotContainKey("aiTurnId");
        ai.verify();
        marketing.verify();
    }

    @Test
    void malformedSessionAndFailedLookupsStripAttributionIndependently() {
        ai.expect(requestTo("http://ai.test/api/v1/internal/ai/turns/TURN1/attribution?actorKey=" + ACTOR + "&sessionKey="))
                .andRespond(withException(new SocketTimeoutException("read timeout")));
        marketing.expect(requestTo("http://marketing.test/api/v1/internal/marketing/exposures/EXPOSURE1/attribution?actorKey="
                        + ACTOR + "&sessionKey="))
                .andRespond(withSuccess("""
                        {"code":"0","data":{"exposureId":"EXPOSURE1","actorKey":"u1.other-buyer","sessionKey":null,
                        "source":"LIVE","occurredAt":"2026-07-16T11:58:00Z"}}
                        """, APPLICATION_JSON));

        CheckoutAttribution attribution = client.verify(4L, "89b993e4-c099-1dff-8578-1d840af717fe",
                new CheckoutController.AttributionRequest("TURN1", "EXPOSURE1"));
        assertThat(attribution.eventPayload()).containsEntry("actorKey", ACTOR).containsEntry("sessionKey", null)
                .doesNotContainKeys("aiTurnId", "exposureId");
        ai.verify();
        marketing.verify();
    }

    private static String response(String idField, String id, String actor, String session) {
        return """
                {"code":"0","data":{"%s":"%s","actorKey":"%s","sessionKey":"%s","source":"LIVE",
                "occurredAt":"2026-07-16T11:58:00Z"}}
                """.formatted(idField, id, actor, session);
    }
}
