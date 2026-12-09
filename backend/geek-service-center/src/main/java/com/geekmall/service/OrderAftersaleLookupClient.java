package com.geekmall.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.geekmall.common.web.InternalRestClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Best-effort internal lookup client for order and aftersale stages from trade and aftersale services.
 */
@Component
class OrderAftersaleLookupClient {
    private final RestClient tradeClient;
    private final RestClient aftersaleClient;
    private final String internalKey;
    private final boolean tradeConfigured;
    private final boolean aftersaleConfigured;

    OrderAftersaleLookupClient(
            @Value("${geek.trade-service-url:}") String tradeUrl,
            @Value("${geek.aftersale-service-url:}") String aftersaleUrl,
            @Value("${geek.internal-key}") String internalKey) {
        this.internalKey = internalKey;
        this.tradeConfigured = tradeUrl != null && !tradeUrl.isBlank();
        this.aftersaleConfigured = aftersaleUrl != null && !aftersaleUrl.isBlank();
        this.tradeClient = tradeConfigured ? InternalRestClient.create(tradeUrl.trim(), Duration.ofSeconds(3)) : null;
        this.aftersaleClient = aftersaleConfigured ? InternalRestClient.create(aftersaleUrl.trim(), Duration.ofSeconds(3)) : null;
    }

    LookupResult lookupOrder(String orderNo, Long userId) {
        if (!tradeConfigured || orderNo == null || orderNo.isBlank() || userId == null || userId <= 0) {
            return LookupResult.skipped(userId == null ? "MISSING_USER_ID" : "NOT_CONFIGURED");
        }
        try {
            JsonNode root = tradeClient.get()
                    .uri(uri -> uri.path("/api/v1/internal/trade/orders/{orderNo}").queryParam("userId", userId).build(orderNo))
                    .header("X-Internal-Key", internalKey)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(JsonNode.class);
            JsonNode data = root == null ? null : root.path("data");
            if (data == null || data.isMissingNode() || data.isNull()) {
                return LookupResult.notFound("TRADE_EMPTY");
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("orderNo", data.path("orderNo").asText(orderNo));
            payload.put("status", data.path("status").asText("UNKNOWN"));
            if (!data.path("payableAmount").isMissingNode()) {
                payload.put("payableAmount", data.path("payableAmount").asText());
            }
            return LookupResult.found(data.path("status").asText("UNKNOWN"), payload);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                return LookupResult.notFound("HTTP_404");
            }
            if (e.getStatusCode().value() == 409) {
                return LookupResult.unavailable("HTTP_409:" + e.getResponseBodyAsString());
            }
            return LookupResult.unavailable("HTTP_" + e.getStatusCode().value());
        } catch (Exception e) {
            return LookupResult.unavailable(e.getClass().getSimpleName());
        }
    }

    LookupResult lookupAftersale(String orderNo, String aftersaleNo) {
        if (!aftersaleConfigured || ((orderNo == null || orderNo.isBlank()) && (aftersaleNo == null || aftersaleNo.isBlank()))) {
            return LookupResult.skipped("NOT_CONFIGURED");
        }
        try {
            JsonNode root = aftersaleClient.get()
                    .uri(uri -> {
                        var b = uri.path("/api/v1/internal/aftersales/lookup");
                        if (orderNo != null && !orderNo.isBlank()) b.queryParam("orderNo", orderNo);
                        if (aftersaleNo != null && !aftersaleNo.isBlank()) b.queryParam("aftersaleNo", aftersaleNo);
                        return b.build();
                    })
                    .header("X-Internal-Key", internalKey)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(JsonNode.class);
            JsonNode data = root == null ? null : root.path("data");
            if (data == null || data.isMissingNode() || data.isNull()) {
                return LookupResult.notFound("AFTERSALE_EMPTY");
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            if (!data.path("aftersaleNo").isMissingNode()) {
                payload.put("aftersaleNo", data.path("aftersaleNo").asText());
            }
            if (!data.path("orderNo").isMissingNode()) {
                payload.put("orderNo", data.path("orderNo").asText());
            }
            String stage = data.path("status").asText(data.path("aftersaleStage").asText("UNKNOWN"));
            payload.put("aftersaleStage", stage);
            if (!data.path("type").isMissingNode()) {
                payload.put("type", data.path("type").asText());
            }
            return LookupResult.found(stage, payload);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                return LookupResult.notFound("HTTP_404");
            }
            return LookupResult.unavailable("HTTP_" + e.getStatusCode().value());
        } catch (Exception e) {
            return LookupResult.unavailable(e.getClass().getSimpleName());
        }
    }

    record LookupResult(String lookupStatus, String stage, Map<String, Object> details) {
        static LookupResult found(String stage, Map<String, Object> details) {
            return new LookupResult("FOUND", stage, details);
        }

        static LookupResult notFound(String reason) {
            return new LookupResult("NOT_FOUND:" + reason, null, Map.of());
        }

        static LookupResult unavailable(String reason) {
            return new LookupResult("UNAVAILABLE:" + reason, null, Map.of());
        }

        static LookupResult skipped(String reason) {
            return new LookupResult("SKIPPED:" + reason, null, Map.of());
        }
    }
}
