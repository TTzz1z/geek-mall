package com.geekmall.settlement;

import com.fasterxml.jackson.databind.JsonNode;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.web.InternalRestClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@Component
class TradeInvoiceClient {
    private static final String TRADE = "/api/v1/internal/trade";
    private final RestClient client;
    private final String key;

    @Autowired
    TradeInvoiceClient(@Value("${geek.trade-service-url}") String url,
                       @Value("${geek.internal-key}") String key) {
        this(InternalRestClient.create(url, Duration.ofMillis(750)), key);
    }

    TradeInvoiceClient(RestClient client, String key) {
        this.client = client;
        this.key = key;
    }

    List<Eligibility> eligibility(String orderNo, long buyerId) {
        JsonNode data = exchange(() -> client.get()
                .uri(TRADE + "/orders/{orderNo}/invoice-eligibility?buyerId={buyerId}", orderNo, buyerId)
                .header("X-Internal-Key", key).retrieve().body(JsonNode.class));
        if (data.isObject()) data = data.path("subOrders");
        if (!data.isArray()) throw unavailable();
        var rows = new ArrayList<Eligibility>();
        var suborders = new HashSet<String>();
        for (var row : data) {
            conform(row, "orderNo", orderNo);
            String suborder = field(row, "subOrderNo");
            if (!suborders.add(suborder) || !row.path("eligible").isBoolean()) throw unavailable();
            boolean eligible = row.path("eligible").asBoolean();
            BigDecimal amount = money(row.path("eligibleAmount"));
            if (eligible && amount.signum() == 0) throw unavailable();
            rows.add(new Eligibility(orderNo, suborder, merchant(row), currency(row), amount, eligible,
                    row.path("reason").isTextual() ? row.get("reason").asText() : null));
        }
        return List.copyOf(rows);
    }

    BigDecimal claim(String applicationNo, String orderNo, String subOrderNo, long buyerId, long merchantId) {
        JsonNode data = exchange(() -> client.post().uri(TRADE + "/invoice-claims")
                .header("X-Internal-Key", key).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("applicationNo", applicationNo, "orderNo", orderNo, "subOrderNo", subOrderNo, "buyerId", buyerId))
                .retrieve().body(JsonNode.class));
        if (!applicationNo.equals(field(data, "applicationNo")) || !subOrderNo.equals(field(data, "subOrderNo"))) {
            throw unavailable();
        }
        conform(data, "orderNo", orderNo);
        if (data.has("merchantId") && merchant(data) != merchantId) throw unavailable();
        if (data.has("buyerId") && data.path("buyerId").asLong() != buyerId) throw unavailable();
        currency(data);
        BigDecimal amount = money(data.has("amount") ? data.path("amount") : data.path("eligibleAmount"));
        if (amount.signum() == 0) throw unavailable();
        return amount;
    }

    private JsonNode exchange(Supplier<JsonNode> operation) {
        try {
            JsonNode envelope = operation.get();
            if (envelope == null || !"0".equals(envelope.path("code").asText()) || !envelope.hasNonNull("data")) {
                throw unavailable();
            }
            return envelope.get("data");
        } catch (RestClientResponseException response) {
            int status = response.getStatusCode().value();
            if (status == 400 || status == 404 || status == 409 || status == 422) {
                JsonNode envelope;
                try {
                    envelope = response.getResponseBodyAs(JsonNode.class);
                } catch (RestClientException | IllegalStateException untyped) {
                    throw unavailable();
                }
                if (envelope != null && envelope.path("code").asText().matches("TR(400|404|409|422)[0-9]+")) {
                    throw new Rejected(status == 404 ? "ST40411" : "ST40911",
                            status == 404 ? "订单或子订单不存在" : "子订单当前不可开票");
                }
            }
            throw unavailable();
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private static String field(JsonNode node, String field) {
        var value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank() || value.asText().length() > 64) throw unavailable();
        return value.asText();
    }

    private static void conform(JsonNode node, String field, String expected) {
        if (node.has(field) && !expected.equals(field(node, field))) throw unavailable();
    }

    private static long merchant(JsonNode node) {
        long id = node.path("merchantId").asLong();
        if (id <= 0) throw unavailable();
        return id;
    }

    private static String currency(JsonNode node) {
        String value = field(node, "currency");
        if (!"CNY".equals(value)) throw unavailable();
        return value;
    }

    private static BigDecimal money(JsonNode node) {
        try {
            if (!node.isNumber() && !node.isTextual()) throw unavailable();
            BigDecimal value = new BigDecimal(node.asText()).setScale(2);
            if (value.signum() < 0 || value.precision() > 18) throw unavailable();
            return value;
        } catch (ArithmeticException | NumberFormatException invalid) {
            throw unavailable();
        }
    }

    private static BusinessException unavailable() {
        return new BusinessException("ST50311", "交易服务暂未确认开票结果，请使用原幂等键重试");
    }

    record Eligibility(String orderNo, String subOrderNo, long merchantId, String currency, BigDecimal eligibleAmount,
                       boolean eligible, String reason) {
        Eligibility blocked(String reason) {
            return new Eligibility(orderNo, subOrderNo, merchantId, currency, eligibleAmount, false, reason);
        }
    }

    static final class Rejected extends RuntimeException {
        private final String code;
        Rejected(String code, String message) {
            super(message);
            this.code = code;
        }
        String code() { return code; }
        BusinessException asBusinessException() { return new BusinessException(code, getMessage()); }
    }
}
