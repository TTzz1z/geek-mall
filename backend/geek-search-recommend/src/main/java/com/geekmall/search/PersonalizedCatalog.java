package com.geekmall.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.web.InternalRestClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

@Component
class PersonalizedCatalog {
    private final RestClient products;
    private final RestClient inventory;
    private final String key;

    PersonalizedCatalog(@Value("${geek.product-service-url}") String productUrl,
                        @Value("${geek.inventory-service-url}") String inventoryUrl,
                        @Value("${geek.internal-key}") String key) {
        this.products = InternalRestClient.create(productUrl, Duration.ofSeconds(3));
        this.inventory = InternalRestClient.create(inventoryUrl, Duration.ofSeconds(3));
        this.key = key;
    }

    Map<Long, JsonNode> eligible(List<Long> rankedIds, PersonalizedSearch.Criteria criteria) {
        if (rankedIds.isEmpty()) return Map.of();
        try {
            var matches = new HashMap<Long, JsonNode>();
            for (var doc : data(products.get().uri("/api/v1/products/internal/search-documents")
                    .header("X-Internal-Key", key).retrieve().body(JsonNode.class))) {
                if (criteria.matches(doc)) matches.put(doc.path("id").asLong(), doc);
            }
            var candidates = rankedIds.stream().filter(matches::containsKey).toList();
            var inStock = new HashSet<Long>();
            try (var workers = Executors.newFixedThreadPool(12, Thread.ofVirtual().factory())) {
                for (int offset = 0; offset < candidates.size(); offset += 48) {
                    List<Future<List<StockItem>>> lookups = new ArrayList<>();
                    for (long id : candidates.subList(offset, Math.min(offset + 48, candidates.size()))) {
                        lookups.add(workers.submit(() -> stockItems(id, criteria)));
                    }
                    var items = new ArrayList<StockItem>();
                    for (var lookup : lookups) items.addAll(lookup.get());
                    inStock.addAll(availableProducts(items));
                }
            }
            matches.keySet().retainAll(inStock);
            return matches;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable(e);
        } catch (ExecutionException | RuntimeException e) {
            throw unavailable(e);
        }
    }

    private List<StockItem> stockItems(long id, PersonalizedSearch.Criteria criteria) {
        JsonNode detail;
        try {
            detail = data(products.get().uri("/api/v1/products/spus/{id}", id)
                    .retrieve().body(JsonNode.class));
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return List.of();
        }
        if (!criteria.matches(detail) || !"APPROVED".equals(detail.path("auditStatus").asText())
                || !"ON_SALE".equals(detail.path("saleStatus").asText())) return List.of();
        long merchantId = detail.path("merchantId").asLong();
        var items = new ArrayList<StockItem>();
        for (var sku : detail.path("skus")) {
            if ("ENABLED".equals(sku.path("status").asText()) && criteria.matchesPrice(sku.path("salePrice"))) {
                items.add(new StockItem(merchantId, sku.path("id").asLong(), id));
            }
        }
        return items;
    }

    private Set<Long> availableProducts(List<StockItem> items) {
        var inStock = new HashSet<Long>();
        for (int offset = 0; offset < items.size(); offset += 75) {
            var batch = items.subList(offset, Math.min(offset + 75, items.size()));
            var bySku = new HashMap<Long, StockItem>();
            batch.forEach(item -> bySku.put(item.skuId(), item));
            var reply = data(inventory.post().uri("/api/v1/internal/inventory/availability")
                    .header("X-Internal-Key", key).body(batch.stream().map(item ->
                            Map.of("merchantId", item.merchantId(), "skuId", item.skuId(), "quantity", 1)).toList())
                    .retrieve().body(JsonNode.class));
            if (!reply.isArray() || reply.size() != bySku.size()) throw new IllegalStateException("Incomplete availability");
            for (var row : reply) {
                var item = bySku.remove(row.path("skuId").asLong());
                if (item == null || row.path("merchantId").asLong() != item.merchantId()) {
                    throw new IllegalStateException("Invalid availability");
                }
                if (row.path("available").asBoolean() && !row.path("warehouses").isEmpty()) inStock.add(item.spuId());
            }
        }
        return inStock;
    }

    private static JsonNode data(JsonNode response) {
        if (response == null || !response.hasNonNull("data")) throw new IllegalStateException("Missing catalog response");
        return response.path("data");
    }

    private static BusinessException unavailable(Exception cause) {
        return new BusinessException("SR50311", "Live catalog eligibility is unavailable (" + cause.getClass().getSimpleName() + ")");
    }

    private record StockItem(long merchantId, long skuId, long spuId) {}
}
