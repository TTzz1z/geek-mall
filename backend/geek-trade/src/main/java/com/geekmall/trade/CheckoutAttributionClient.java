package com.geekmall.trade;

import com.fasterxml.jackson.databind.JsonNode;
import com.geekmall.common.security.AnalyticsActorKeys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
class CheckoutAttributionClient {
    private static final int MAX_REFERENCE_LENGTH = 255;
    private static final Pattern UUID_V4 = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}",
            Pattern.CASE_INSENSITIVE);

    private final RestClient ai;
    private final RestClient marketing;
    private final String internalKey;
    private final byte[] analyticsSecret;

    @Autowired
    CheckoutAttributionClient(@Value("${geek.ai-service-url}") String aiUrl,
                              @Value("${geek.marketing-service-url}") String marketingUrl,
                              @Value("${geek.internal-key}") String internalKey,
                              @Value("${geek.analytics-actor-secret}") String analyticsSecret) {
        this(client(aiUrl), client(marketingUrl), internalKey, analyticsSecret);
    }

    CheckoutAttributionClient(RestClient ai, RestClient marketing, String internalKey, String analyticsSecret) {
        if (analyticsSecret.isBlank()) {
            throw new IllegalArgumentException("Set ANALYTICS_ACTOR_SECRET to the shared analytics secret");
        }
        this.ai = ai;
        this.marketing = marketing;
        this.internalKey = internalKey;
        this.analyticsSecret = analyticsSecret.getBytes(StandardCharsets.UTF_8);
    }

    CheckoutAttribution verify(long userId, String analyticsSession, CheckoutController.AttributionRequest requested) {
        String actorKey = AnalyticsActorKeys.user(analyticsSecret, userId);
        String sessionKey = analyticsSession != null && UUID_V4.matcher(analyticsSession).matches()
                ? analyticsSession.toLowerCase(Locale.ROOT) : null;
        String aiTurnId = null;
        String exposureId = null;
        if (requested != null) {
            aiTurnId = verifyReference(ai, "/api/v1/internal/ai/turns/{id}/attribution",
                    "turnId", requested.aiTurnId(), actorKey, sessionKey);
            exposureId = verifyReference(marketing, "/api/v1/internal/marketing/exposures/{id}/attribution",
                    "exposureId", requested.exposureId(), actorKey, sessionKey);
        }
        return new CheckoutAttribution(UUID.randomUUID().toString(), actorKey, sessionKey, aiTurnId, exposureId);
    }

    private String verifyReference(RestClient client, String path, String idField, String id,
                                   String actorKey, String sessionKey) {
        if (client == null || id == null || id.isBlank() || id.length() > MAX_REFERENCE_LENGTH) return null;
        try {
            JsonNode response = client.get().uri(path + "?actorKey={actorKey}&sessionKey={sessionKey}",
                            id, actorKey, sessionKey == null ? "" : sessionKey)
                    .header("X-Internal-Key", internalKey)
                    .retrieve().body(JsonNode.class);
            if (response == null || !"0".equals(response.path("code").asText())) return null;
            JsonNode data = response.path("data");
            JsonNode session = data.path("sessionKey");
            boolean sessionMatches = sessionKey == null ? session.isNull()
                    : session.isTextual() && sessionKey.equals(session.textValue());
            if (sessionMatches && id.equals(data.path(idField).textValue())
                    && actorKey.equals(data.path("actorKey").textValue())
                    && "LIVE".equals(data.path("source").textValue())) {
                return id;
            }
        } catch (RestClientException ignored) {
            // Attribution is optional when the owner cannot verify the reference.
        }
        return null;
    }

    private static RestClient client(String url) {
        if (url.isBlank()) return null;
        var factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String method) throws IOException {
                super.prepareConnection(connection, method);
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(Duration.ofMillis(250));
        factory.setReadTimeout(Duration.ofMillis(750));
        return RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }
}
