package com.geekmall.aftersale;

import com.fasterxml.jackson.databind.JsonNode;
import com.geekmall.common.api.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.Map;

@Component
class AftersaleInventoryClient {
    private static final String REPLACEMENTS = "/api/v1/internal/inventory/replacement-reservations/{aftersaleNo}";
    private final RestClient client;
    private final String internalKey;

    AftersaleInventoryClient(@Value("${geek.inventory-service-url}") String inventoryUrl,
                             @Value("${geek.internal-key}") String internalKey) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(250);
        factory.setReadTimeout(750);
        this.client = RestClient.builder().baseUrl(inventoryUrl).requestFactory(factory).build();
        this.internalKey = internalKey;
    }

    Allocation originalAllocation(String authorization, String orderNo, long merchantId, long itemId, long skuId,
                                  int requestedQuantity, String fulfillmentNo) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new BusinessException("AS40314", "无法校验原订单履约单");
        }
        JsonNode body;
        try {
            body = client.get().uri("/api/v1/logistics/orders/{orderNo}/fulfillments", orderNo)
                    .header(HttpHeaders.AUTHORIZATION, authorization).retrieve().body(JsonNode.class);
        } catch (RestClientException e) {
            throw new BusinessException("AS50312", "原订单履约服务暂不可用");
        }
        if (body == null || !"0".equals(body.path("code").asText()) || !body.path("data").isArray()) {
            throw new BusinessException("AS50312", "原订单履约服务暂不可用");
        }
        var candidates = new ArrayList<Allocation>();
        for (var fulfillment : body.path("data")) {
            String ref = fulfillment.path("fulfillmentNo").asText();
            long warehouse = fulfillment.path("warehouseId").asLong();
            if (!orderNo.equals(fulfillment.path("orderNo").asText()) || ref.isBlank() || warehouse <= 0
                    || fulfillment.path("merchantId").asLong() != merchantId
                    || (fulfillmentNo != null && !fulfillmentNo.equals(ref))) continue;
            for (var item : fulfillment.path("items")) {
                int shippedQuantity = item.path("shippedQty").asInt();
                if (item.path("orderItemId").asLong() == itemId && item.path("skuId").asLong() == skuId
                        && shippedQuantity > 0) {
                    candidates.add(new Allocation(ref, warehouse, shippedQuantity));
                }
            }
        }
        if (candidates.size() != 1 || candidates.getFirst().shippedQuantity() < requestedQuantity) {
            throw new BusinessException("AS40912", "请选择具有足够已发货数量的原履约单");
        }
        return candidates.getFirst();
    }

    Result execute(Operation operation, String aftersaleNo, Scope scope) {
        try {
            var body = client.post().uri(REPLACEMENTS + operation.suffix, aftersaleNo)
                    .header("X-Internal-Key", internalKey).body(scope).retrieve().body(JsonNode.class);
            if (body != null && "0".equals(body.path("code").asText())) {
                var data = body.path("data");
                if (aftersaleNo.equals(data.path("aftersaleNo").asText()) && scope.quantity() == data.path("quantity").asInt()
                        && operation.expectedStatus.equals(data.path("status").asText())) return Result.APPLIED;
            }
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 409 && operation == Operation.RESERVE) {
                try {
                    var error = e.getResponseBodyAs(JsonNode.class);
                    if (error != null && "IV40901".equals(error.path("code").asText())) return Result.STOCK_MISS;
                } catch (RestClientException ignored) {
                    // Unexpected payloads are retried as dependency failures.
                }
            }
        } catch (RestClientException e) {
            return Result.UNAVAILABLE;
        }
        return Result.UNAVAILABLE;
    }

    enum Operation {
        RESERVE("", "RESERVED"), DEDUCT("/deduct", "DEDUCTED"), RELEASE("/release", "RELEASED");

        private final String suffix;
        private final String expectedStatus;

        Operation(String suffix, String expectedStatus) {
            this.suffix = suffix;
            this.expectedStatus = expectedStatus;
        }
    }

    enum Result { APPLIED, STOCK_MISS, UNAVAILABLE }
    record Allocation(String fulfillmentNo, long warehouseId, int shippedQuantity) {}
    record Scope(String fulfillmentNo, long orderItemId, long merchantId, long warehouseId, long skuId, int quantity) {
        static Scope from(Map<String, Object> row) {
            return new Scope((String) row.get("original_fulfillment_no"), ((Number) row.get("order_item_id")).longValue(),
                    ((Number) row.get("merchant_id")).longValue(), ((Number) row.get("original_warehouse_id")).longValue(),
                    ((Number) row.get("sku_id")).longValue(), ((Number) row.get("quantity")).intValue());
        }
    }
}
