package com.geekmall.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

@Component
class ElasticsearchGateway {
    static final String INDEX = "geek-products-v1";
    private static final String MAPPINGS_JSON = """
            {"properties":{"title":{"type":"text","fields":{"keyword":{"type":"keyword"}}},"subtitle":{"type":"text"},"categoryId":{"type":"long"},"categoryName":{"type":"keyword"},"categoryPath":{"type":"keyword"},"brandId":{"type":"long"},"brandName":{"type":"keyword"},"shopId":{"type":"long"},"shopName":{"type":"keyword"},"minPrice":{"type":"scaled_float","scaling_factor":100},"maxPrice":{"type":"scaled_float","scaling_factor":100},"salesCount":{"type":"long"},"rating":{"type":"scaled_float","scaling_factor":100},"saleStatus":{"type":"keyword"},"auditStatus":{"type":"keyword"},"attributes":{"type":"nested","properties":{"name":{"type":"keyword"},"value":{"type":"keyword"}}}}}""";
    private static final AtomicLong STAGE_SEQ = new AtomicLong();

    private final HttpClient http = HttpClient.newBuilder().build();
    private final ObjectMapper mapper;
    private final String base;

    ElasticsearchGateway(ObjectMapper mapper, @Value("${geek.elasticsearch-url}") String base) {
        this.mapper = mapper;
        this.base = base;
    }

    void ensureIndex() {
        try {
            var aliasResp = send("GET", "/_alias/" + INDEX, null);
            if (aliasResp.statusCode() == 200) {
                return;
            }
            var head = send("HEAD", "/" + INDEX, null);
            if (head.statusCode() == 200) {
                // Legacy concrete index exists; keep readable until staging cutover replaces it.
                return;
            }
            String physical = INDEX + "-" + System.currentTimeMillis() + "-" + STAGE_SEQ.incrementAndGet();
            String body = "{\"aliases\":{\"" + INDEX + "\":{}},\"mappings\":" + MAPPINGS_JSON + "}";
            check(send("PUT", "/" + physical, body));
        } catch (Exception e) {
            if (e instanceof BusinessException b) throw b;
            throw unavailable(e);
        }
    }

    String createStagingIndex() {
        try {
            String staging = INDEX + "-stage-" + System.currentTimeMillis() + "-" + STAGE_SEQ.incrementAndGet();
            String body = "{\"mappings\":" + MAPPINGS_JSON + "}";
            check(send("PUT", "/" + staging, body));
            return staging;
        } catch (Exception e) {
            if (e instanceof BusinessException b) throw b;
            throw unavailable(e);
        }
    }

    void index(String id, JsonNode doc) {
        indexTo(INDEX, id, doc);
    }

    void indexTo(String indexName, String id, JsonNode doc) {
        try {
            check(send("PUT", "/" + indexName + "/_doc/" + id, mapper.writeValueAsString(doc)));
        } catch (Exception e) {
            if (e instanceof BusinessException b) throw b;
            throw unavailable(e);
        }
    }

    void delete(String id) {
        deleteFrom(INDEX, id);
    }

    void deleteFrom(String indexName, String id) {
        try {
            var r = send("DELETE", "/" + indexName + "/_doc/" + id, null);
            if (r.statusCode() >= 300 && r.statusCode() != 404) {
                check(r);
            }
        } catch (Exception e) {
            if (e instanceof BusinessException b) throw b;
            throw unavailable(e);
        }
    }

    void refresh(String indexName) {
        try {
            check(send("POST", "/" + indexName + "/_refresh", null));
        } catch (Exception e) {
            if (e instanceof BusinessException b) throw b;
            throw unavailable(e);
        }
    }

    Set<String> listDocumentIds() {
        return listDocumentIds(INDEX);
    }

    Set<String> listDocumentIds(String indexOrAlias) {
        try {
            String query = "{\"size\":10000,\"_source\":false,\"query\":{\"match_all\":{}}}";
            var r = send("POST", "/" + indexOrAlias + "/_search", query);
            if (r.statusCode() == 404) {
                return Set.of();
            }
            check(r);
            JsonNode root = mapper.readTree(r.body());
            Set<String> ids = new LinkedHashSet<>();
            for (JsonNode hit : root.path("hits").path("hits")) {
                String id = hit.path("_id").asText();
                if (!id.isBlank()) {
                    ids.add(id);
                }
            }
            return ids;
        } catch (Exception e) {
            if (e instanceof BusinessException b) throw b;
            throw unavailable(e);
        }
    }

    void activateStagingIndex(String stagingIndex) {
        try {
            refresh(stagingIndex);
            var aliasResp = send("GET", "/_alias/" + INDEX, null);
            List<String> oldBacking = new ArrayList<>();
            if (aliasResp.statusCode() == 200) {
                JsonNode root = mapper.readTree(aliasResp.body());
                root.fieldNames().forEachRemaining(idx -> {
                    if (!idx.equals(stagingIndex)) {
                        oldBacking.add(idx);
                    }
                });
                List<Map<String, Object>> actions = new ArrayList<>();
                for (String oldIdx : oldBacking) {
                    actions.add(Map.of("remove", Map.of("index", oldIdx, "alias", INDEX)));
                }
                actions.add(Map.of("add", Map.of("index", stagingIndex, "alias", INDEX)));
                check(send("POST", "/_aliases", mapper.writeValueAsString(Map.of("actions", actions))));
                for (String oldIdx : oldBacking) {
                    deleteIndexQuietly(oldIdx);
                }
                return;
            }
            var head = send("HEAD", "/" + INDEX, null);
            if (head.statusCode() == 200) {
                // Migrate legacy concrete index named INDEX after staging is verified ready.
                check(send("DELETE", "/" + INDEX, null));
            }
            List<Map<String, Object>> actions = List.of(Map.of("add", Map.of("index", stagingIndex, "alias", INDEX)));
            check(send("POST", "/_aliases", mapper.writeValueAsString(Map.of("actions", actions))));
        } catch (Exception e) {
            if (e instanceof BusinessException b) throw b;
            throw unavailable(e);
        }
    }

    void deleteIndexQuietly(String indexName) {
        if (indexName == null || indexName.isBlank()) return;
        try {
            send("DELETE", "/" + indexName, null);
        } catch (Exception ignored) {
            // Best-effort cleanup for staging or superseded indices.
        }
    }

    JsonNode search(Map<String, Object> params) {
        try {
            String keyword = String.valueOf(params.getOrDefault("keyword", "")).trim();
            List<Object> filters = new ArrayList<>();
            filters.add(Map.of("term", Map.of("saleStatus", "ON_SALE")));
            if (params.get("personalizedIds") instanceof List<?> ids) {
                filters.add(Map.of("ids", Map.of("values", ids)));
            }
            if (params.get("categoryId") != null) {
                filters.add(Map.of("term", Map.of("categoryId", params.get("categoryId"))));
            }
            if (params.get("brandIds") instanceof List<?> ids && !ids.isEmpty()) {
                filters.add(Map.of("terms", Map.of("brandId", ids)));
            }
            if (params.get("shopId") != null) {
                filters.add(Map.of("term", Map.of("shopId", params.get("shopId"))));
            }
            if (params.get("priceMin") != null || params.get("priceMax") != null) {
                Map<String, Object> range = new LinkedHashMap<>();
                if (params.get("priceMin") != null) range.put("gte", params.get("priceMin"));
                if (params.get("priceMax") != null) range.put("lte", params.get("priceMax"));
                filters.add(Map.of("range", Map.of("minPrice", range)));
            }
            Object must = keyword.isBlank()
                    ? Map.of("match_all", Map.of())
                    : Map.of("multi_match", Map.of(
                            "query", keyword,
                            "fields", List.of("title^4", "subtitle^2", "brandName", "categoryName", "shopName"),
                            "fuzziness", "AUTO"));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("query", Map.of("bool", Map.of("must", must, "filter", filters)));
            if (Boolean.TRUE.equals(params.get("trackTotal"))) {
                body.put("track_total_hits", true);
            }
            int page = ((Number) params.getOrDefault("page", 1)).intValue();
            int size = ((Number) params.getOrDefault("pageSize", 20)).intValue();
            body.put("from", (page - 1) * size);
            body.put("size", size);
            String sort = String.valueOf(params.getOrDefault("sort", "comprehensive"));
            if ("priceAsc".equals(sort)) body.put("sort", List.of(Map.of("minPrice", "asc")));
            else if ("priceDesc".equals(sort)) body.put("sort", List.of(Map.of("minPrice", "desc")));
            else if ("sales".equals(sort)) body.put("sort", List.of(Map.of("salesCount", "desc")));
            else if ("rating".equals(sort)) body.put("sort", List.of(Map.of("rating", "desc")));
            body.put("aggs", Map.of(
                    "brands", Map.of("terms", Map.of("field", "brandId", "size", 30)),
                    "categories", Map.of("terms", Map.of("field", "categoryId", "size", 30))));
            var r = send("POST", "/" + INDEX + "/_search", mapper.writeValueAsString(body));
            check(r);
            return mapper.readTree(r.body());
        } catch (Exception e) {
            if (e instanceof BusinessException b) throw b;
            throw unavailable(e);
        }
    }

    List<String> suggest(String prefix) {
        if (prefix == null || prefix.isBlank()) return List.of();
        try {
            var q = Map.of(
                    "size", 8,
                    "_source", List.of("title"),
                    "query", Map.of("bool", Map.of(
                            "must", Map.of("match_phrase_prefix", Map.of("title", Map.of("query", prefix, "max_expansions", 20))),
                            "filter", List.of(Map.of("term", Map.of("saleStatus", "ON_SALE")))
                    )));
            var r = send("POST", "/" + INDEX + "/_search", mapper.writeValueAsString(q));
            check(r);
            List<String> out = new ArrayList<>();
            for (JsonNode h : mapper.readTree(r.body()).path("hits").path("hits")) {
                out.add(h.path("_source").path("title").asText());
            }
            return out.stream().distinct().toList();
        } catch (Exception e) {
            if (e instanceof BusinessException b) throw b;
            throw unavailable(e);
        }
    }

    long count() {
        return count(INDEX);
    }

    long count(String indexOrAlias) {
        try {
            var r = send("GET", "/" + indexOrAlias + "/_count", null);
            check(r);
            return mapper.readTree(r.body()).path("count").asLong();
        } catch (Exception e) {
            if (e instanceof BusinessException b) throw b;
            throw unavailable(e);
        }
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json");
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void check(HttpResponse<String> r) {
        if (r.statusCode() < 200 || r.statusCode() >= 300) {
            throw new BusinessException("SR50301", "Elasticsearch 请求失败：HTTP " + r.statusCode());
        }
    }

    private BusinessException unavailable(Exception e) {
        return new BusinessException("SR50301", "搜索服务暂不可用：" + e.getClass().getSimpleName());
    }
}
