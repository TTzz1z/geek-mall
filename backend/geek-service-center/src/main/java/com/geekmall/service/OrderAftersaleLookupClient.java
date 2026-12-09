package com.geekmall.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriBuilder;

import java.net.URI;
import java.util.Map;
import java.util.function.Function;

@Component
class OrderAftersaleLookupClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final RestClient trade;
    private final RestClient aftersale;
    private final String internalKey;

    OrderAftersaleLookupClient(@Value("${geek.trade-service-url:}") String tradeUrl,
                               @Value("${geek.aftersale-service-url:}") String aftersaleUrl,
                               @Value("${geek.internal-key}") String internalKey) {
        this.internalKey = internalKey;
        trade = client(tradeUrl);
        aftersale = client(aftersaleUrl);
    }

    LookupResult lookupOrder(String orderNo, long buyerId) {
        if (trade == null) return LookupResult.status("UNCONFIGURED");
        if (orderNo == null) return LookupResult.status("NOT_FOUND");
        return lookup(trade, uri -> uri.path("/api/v1/internal/trade/orders/{orderNo}/support")
                .queryParam("buyerId", buyerId).build(orderNo), buyerId, orderNo, false);
    }

    LookupResult lookupAftersale(String orderNo, String aftersaleNo, long buyerId) {
        return lookup(aftersale, uri -> {
            var builder = uri.path("/api/v1/internal/aftersales/lookup").queryParam("buyerId", buyerId);
            if (orderNo != null) builder.queryParam("orderNo", "{orderNo}");
            if (aftersaleNo != null) builder.queryParam("aftersaleNo", "{aftersaleNo}");
            var params = new java.util.HashMap<String, String>();
            if (orderNo != null) params.put("orderNo", orderNo);
            if (aftersaleNo != null) params.put("aftersaleNo", aftersaleNo);
            return builder.build(params);
        }, buyerId, orderNo, true);
    }

    private LookupResult lookup(RestClient client, Function<UriBuilder, URI> uri, long buyerId,
                                String orderNo, boolean cases) {
        if (client == null) return LookupResult.status("UNCONFIGURED");
        try {
            JsonNode root = client.get().uri(uri).header("X-Internal-Key", internalKey)
                    .accept(MediaType.APPLICATION_JSON).retrieve().body(JsonNode.class);
            if (root == null || !"0".equals(root.path("code").asText())) return LookupResult.status("DEPENDENCY_ERROR");
            JsonNode data = root.path("data");
            if (!data.isObject() || data.path("buyerId").asLong(-1) != buyerId
                    || (orderNo != null && !orderNo.equals(data.path("orderNo").asText()))) {
                return LookupResult.status("DEPENDENCY_ERROR");
            }
            JsonNode caseRows = data.path("cases");
            if (cases && !caseRows.isArray()) return LookupResult.status("DEPENDENCY_ERROR");
            JsonNode first = cases ? caseRows.path(0) : data;
            String stage = first.path("workflowStage").asText(first.path("status").asText(null));
            return new LookupResult("FOUND", stage, JSON.convertValue(data, new TypeReference<>() {}));
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 409) throw new BusinessException("SC40906", "订单与售后单不匹配");
            if (e.getStatusCode().value() == 404 && isTypedNotFound(e, cases ? "AS" : "TR")) {
                return LookupResult.status("NOT_FOUND");
            }
            return LookupResult.status("DEPENDENCY_ERROR");
        } catch (RestClientException | IllegalArgumentException e) {
            return LookupResult.status("DEPENDENCY_ERROR");
        }
    }

    private static boolean isTypedNotFound(RestClientResponseException e, String prefix) {
        try {
            var body = JSON.readTree(e.getResponseBodyAsByteArray());
            return body.path("code").asText().matches(prefix + "404[0-9]+") && body.path("message").isTextual();
        } catch (java.io.IOException | RuntimeException ex) {
            return false;
        }
    }

    private static RestClient client(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return null;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(250);
        factory.setReadTimeout(750);
        return RestClient.builder().baseUrl(baseUrl.strip()).requestFactory(factory).build();
    }

    record LookupResult(String lookupStatus, String stage, Map<String, Object> details) {
        static LookupResult status(String status) {
            return new LookupResult(status, null, Map.of());
        }
    }
}
