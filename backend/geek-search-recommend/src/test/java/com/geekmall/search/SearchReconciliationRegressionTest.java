package com.geekmall.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class SearchReconciliationRegressionTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private FakeElasticsearchServer esServer;
    private FakeProductServiceServer productServer;
    private JdbcTemplate jdbc;
    private SearchService searchService;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "search_test_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbc = new JdbcTemplate(ds);

        esServer = new FakeElasticsearchServer(mapper);
        productServer = new FakeProductServiceServer(mapper);

        ElasticsearchGateway gateway = new ElasticsearchGateway(mapper, esServer.baseUrl());
        searchService = new SearchService(
                gateway, jdbc, mapper, mock(RabbitTemplate.class), productServer.baseUrl(), "test-internal-key");
    }

    @AfterEach
    void tearDown() {
        if (esServer != null) esServer.close();
        if (productServer != null) productServer.close();
    }

    @Test
    void historicalExperiment6_idSetReconciliationRemovesStaleAndBackfillsMissing() throws Exception {
        // Source catalog has ONLY {A = 10001}
        productServer.setDocuments(List.of(productDoc(10001L, "NovaBook Pro 14", 110L, 501L, 3001L, 6999.0, 1280L, 4.92)));
        // ES active index currently has ONLY stale/off-sale {B = 20002}
        esServer.seedInitialIndex("geek-products-v1-init", "geek-products-v1", Map.of(
                "20002", productDoc(20002L, "Stale OffSale Gadget", 110L, 501L, 3001L, 999.0, 10L, 4.0)
        ));

        Map<String, Object> result = searchService.reindex();

        assertThat(number(result.get("sourceCount"))).isEqualTo(1L);
        assertThat(number(result.get("indexedCount"))).isEqualTo(1L);
        assertThat(number(result.get("missingCount"))).isEqualTo(1L);
        assertThat(number(result.get("staleCount"))).isEqualTo(1L);
        assertThat(number(result.get("deletedStaleCount"))).isEqualTo(1L);
        assertThat(number(result.get("mismatchCount"))).isEqualTo(2L);
        assertThat(number(result.get("indexCount"))).isEqualTo(1L);

        // Only A is searchable; stale B must NOT be searchable
        Map<String, Object> searchResult = searchService.search("", null, null, null, null, null, "comprehensive", 1, 20, null);
        @SuppressWarnings("unchecked")
        List<JsonNode> items = (List<JsonNode>) searchResult.get("items");
        assertThat(items).extracting(n -> n.path("id").asLong()).containsExactly(10001L);

        // Reconciliation log records exact ID-set diff fields
        List<Map<String, Object>> logs = searchService.reconcileLogs();
        assertThat(logs).hasSize(1);
        Map<String, Object> latest = logs.getFirst();
        assertThat(latest.get("status")).isEqualTo("SUCCESS");
        assertThat(number(latest.get("sourceCount"))).isEqualTo(1L);
        assertThat(number(latest.get("indexedCount"))).isEqualTo(1L);
        assertThat(number(latest.get("missingCount"))).isEqualTo(1L);
        assertThat(number(latest.get("staleCount"))).isEqualTo(1L);
        assertThat(number(latest.get("deletedStaleCount"))).isEqualTo(1L);
        assertThat(number(latest.get("mismatchCount"))).isEqualTo(2L);
        assertThat(number(latest.get("indexCount"))).isEqualTo(1L);
    }

    @Test
    void midRebuildOffSaleIsExcludedFromFinalActiveIndex() throws Exception {
        // Initial source has {10001 (A), 10003 (C)}
        Map<String, Object> docA = productDoc(10001L, "Active Laptop A", 110L, 501L, 3001L, 6999.0, 1200L, 4.9);
        Map<String, Object> docC = productDoc(10003L, "Taken OffSale Laptop C", 110L, 502L, 3000L, 8999.0, 800L, 4.8);
        productServer.setDocuments(List.of(docA, docC));
        esServer.seedInitialIndex("geek-products-v1-init", "geek-products-v1", Map.of());

        // When 10001 is indexed during rebuild, product 10003 is taken off-sale mid-rebuild!
        AtomicBoolean triggered = new AtomicBoolean(false);
        esServer.setOnIndexHook((indexName, id) -> {
            if ("10001".equals(id) && triggered.compareAndSet(false, true)) {
                productServer.setDocuments(List.of(docA));
                try {
                    String offSaleEvent = mapper.writeValueAsString(Map.of(
                            "eventId", "evt-off-10003",
                            "eventType", "product.spu.off-sale.v1",
                            "aggregateId", "10003",
                            "payload", Map.of("id", 10003L, "saleStatus", "OFF_SALE")
                    ));
                    searchService.consume(offSaleEvent);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        });

        Map<String, Object> result = searchService.reindex();

        assertThat(number(result.get("indexCount"))).isEqualTo(1L);
        Map<String, Object> searchResult = searchService.search("", null, null, null, null, null, "comprehensive", 1, 20, null);
        @SuppressWarnings("unchecked")
        List<JsonNode> items = (List<JsonNode>) searchResult.get("items");
        assertThat(items).extracting(n -> n.path("id").asLong()).containsExactly(10001L);
    }

    @Test
    void indexSwapFailurePreservesPreviousHealthyIndex() throws Exception {
        Map<String, Object> docHealthy = productDoc(10010L, "Healthy Active Phone", 220L, 501L, 3000L, 3999.0, 1120L, 4.86);
        Map<String, Object> docNew = productDoc(10011L, "New Earbuds", 510L, 501L, 3001L, 899.0, 2400L, 4.88);

        // Previous healthy index has {10010}
        esServer.seedInitialIndex("geek-products-v1-healthy", "geek-products-v1", Map.of("10010", docHealthy));
        productServer.setDocuments(List.of(docHealthy, docNew));

        // Fail alias swap
        esServer.setFailAliasSwap(true);

        assertThatThrownBy(() -> searchService.reindex())
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("索引补偿失败");

        // Alias MUST still point to previous healthy index with ONLY 10010 (10011 never exposed)
        assertThat(esServer.activeAliasTargets("geek-products-v1")).containsExactly("geek-products-v1-healthy");
        Map<String, Object> searchResult = searchService.search("", null, null, null, null, null, "comprehensive", 1, 20, null);
        @SuppressWarnings("unchecked")
        List<JsonNode> items = (List<JsonNode>) searchResult.get("items");
        assertThat(items).extracting(n -> n.path("id").asLong()).containsExactly(10010L);

        List<Map<String, Object>> logs = searchService.reconcileLogs();
        assertThat(logs).hasSize(1);
        assertThat(logs.getFirst().get("status")).isEqualTo("FAILED");
    }

    @Test
    void categoryFilterSortingSuggestAndHotRecommendationsWorkCleanly() throws Exception {
        Map<String, Object> doc1 = productDoc(10001L, "NovaBook Pro 14", 110L, 501L, 3001L, 6999.0, 1280L, 4.92);
        Map<String, Object> doc2 = productDoc(10003L, "OrionBook Pro 16", 110L, 502L, 3000L, 8999.0, 860L, 4.90);
        Map<String, Object> doc3 = productDoc(10004L, "GEEK 100W Charger", 410L, 500L, 3000L, 199.0, 3200L, 4.95);
        Map<String, Object> docOffSale = productDoc(10099L, "NovaBook Legacy OffSale", 110L, 501L, 3001L, 4999.0, 50L, 4.10);
        docOffSale.put("saleStatus", "OFF_SALE");

        esServer.seedInitialIndex("geek-products-v1-init", "geek-products-v1", Map.of(
                "10001", doc1,
                "10003", doc2,
                "10004", doc3,
                "10099", docOffSale
        ));

        // Category filter + priceDesc sorting excludes off-sale 10099 and unrelated category 10004
        Map<String, Object> catSorted = searchService.search("", 110L, null, null, null, null, "priceDesc", 1, 20, null);
        @SuppressWarnings("unchecked")
        List<JsonNode> catItems = (List<JsonNode>) catSorted.get("items");
        assertThat(catItems).extracting(n -> n.path("id").asLong()).containsExactly(10003L, 10001L);

        // Price range + priceAsc sorting
        Map<String, Object> priceAsc = searchService.search("", null, null, null, 100.0, 7500.0, "priceAsc", 1, 20, null);
        @SuppressWarnings("unchecked")
        List<JsonNode> ascItems = (List<JsonNode>) priceAsc.get("items");
        assertThat(ascItems).extracting(n -> n.path("id").asLong()).containsExactly(10004L, 10001L);

        // Suggest excludes off-sale product titles
        List<String> suggestions = searchService.suggest("Nova");
        assertThat(suggestions).containsExactly("NovaBook Pro 14");

        // Hot-word recommendations ordered by score DESC
        List<Map<String, Object>> hotWords = searchService.hot();
        assertThat(hotWords).isNotEmpty();
        assertThat(hotWords.getFirst().get("keyword")).isEqualTo("轻薄本");
    }

    private static Map<String, Object> productDoc(
            long id, String title, long categoryId, long brandId, long shopId,
            double minPrice, long salesCount, double rating) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("id", id);
        doc.put("title", title);
        doc.put("subtitle", title + " subtitle");
        doc.put("categoryId", categoryId);
        doc.put("categoryName", "Cat-" + categoryId);
        doc.put("brandId", brandId);
        doc.put("brandName", "Brand-" + brandId);
        doc.put("shopId", shopId);
        doc.put("shopName", "Shop-" + shopId);
        doc.put("shopType", "SELF_OPERATED");
        doc.put("minPrice", minPrice);
        doc.put("maxPrice", minPrice);
        doc.put("coverUrl", "/covers/geek-spu-" + id + ".jpg");
        doc.put("salesCount", salesCount);
        doc.put("rating", rating);
        doc.put("sourceType", "SELF_OPERATED");
        doc.put("auditStatus", "APPROVED");
        doc.put("saleStatus", "ON_SALE");
        doc.put("attributes", List.of());
        return doc;
    }

    private static long number(Object value) {
        assertThat(value).isNotNull();
        return ((Number) value).longValue();
    }

    static final class FakeProductServiceServer implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final ObjectMapper mapper;
        private final List<Map<String, Object>> docs = new CopyOnWriteArrayList<>();

        FakeProductServiceServer(ObjectMapper mapper) throws IOException {
            this.mapper = mapper;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.setExecutor(executor);
            this.server.createContext("/api/v1/products/internal/search-documents", this::handleDocs);
            this.server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void setDocuments(List<Map<String, Object>> newDocs) {
            docs.clear();
            docs.addAll(newDocs);
        }

        private void handleDocs(HttpExchange exchange) throws IOException {
            byte[] bytes = mapper.writeValueAsBytes(Map.of("code", "0", "message", "ok", "data", new ArrayList<>(docs)));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    static final class FakeElasticsearchServer implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final ObjectMapper mapper;
        private final Map<String, Map<String, JsonNode>> indices = new ConcurrentHashMap<>();
        private final Map<String, Set<String>> aliases = new ConcurrentHashMap<>();
        private volatile boolean failAliasSwap = false;
        private volatile BiConsumer<String, String> onIndexHook;

        FakeElasticsearchServer(ObjectMapper mapper) throws IOException {
            this.mapper = mapper;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.setExecutor(executor);
            this.server.createContext("/", this::handle);
            this.server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void setFailAliasSwap(boolean fail) {
            this.failAliasSwap = fail;
        }

        void setOnIndexHook(BiConsumer<String, String> hook) {
            this.onIndexHook = hook;
        }

        void seedInitialIndex(String physicalIndex, String alias, Map<String, Map<String, Object>> docs) {
            Map<String, JsonNode> store = new ConcurrentHashMap<>();
            docs.forEach((k, v) -> store.put(k, mapper.valueToTree(v)));
            indices.put(physicalIndex, store);
            aliases.computeIfAbsent(alias, k -> ConcurrentHashMap.newKeySet()).add(physicalIndex);
        }

        Set<String> activeAliasTargets(String alias) {
            return new LinkedHashSet<>(aliases.getOrDefault(alias, Set.of()));
        }

        private void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            if ("GET".equals(method) && path.startsWith("/_alias/")) {
                String alias = path.substring("/_alias/".length());
                Set<String> targets = aliases.get(alias);
                if (targets == null || targets.isEmpty()) {
                    sendJson(exchange, 404, Map.of("error", "alias_not_found"));
                    return;
                }
                Map<String, Object> resp = new LinkedHashMap<>();
                for (String idx : targets) {
                    resp.put(idx, Map.of("aliases", Map.of(alias, Map.of())));
                }
                sendJson(exchange, 200, resp);
                return;
            }

            if ("POST".equals(method) && "/_aliases".equals(path)) {
                if (failAliasSwap) {
                    sendJson(exchange, 500, Map.of("error", "simulated alias swap failure"));
                    return;
                }
                JsonNode req = mapper.readTree(body);
                for (JsonNode action : req.path("actions")) {
                    if (action.has("remove")) {
                        String idx = action.path("remove").path("index").asText();
                        String alias = action.path("remove").path("alias").asText();
                        aliases.getOrDefault(alias, Set.of()).remove(idx);
                    }
                    if (action.has("add")) {
                        String idx = action.path("add").path("index").asText();
                        String alias = action.path("add").path("alias").asText();
                        aliases.computeIfAbsent(alias, k -> ConcurrentHashMap.newKeySet()).add(idx);
                    }
                }
                sendJson(exchange, 200, Map.of("acknowledged", true));
                return;
            }

            String[] parts = Arrays.stream(path.split("/")).filter(s -> !s.isEmpty()).toArray(String[]::new);
            if (parts.length == 1) {
                String target = parts[0];
                if ("HEAD".equals(method)) {
                    boolean exists = indices.containsKey(target) || (aliases.containsKey(target) && !aliases.get(target).isEmpty());
                    exchange.sendResponseHeaders(exists ? 200 : 404, -1);
                    exchange.close();
                    return;
                }
                if ("PUT".equals(method)) {
                    indices.putIfAbsent(target, new ConcurrentHashMap<>());
                    if (!body.isBlank()) {
                        JsonNode req = mapper.readTree(body);
                        JsonNode reqAliases = req.path("aliases");
                        if (reqAliases.isObject()) {
                            reqAliases.fieldNames().forEachRemaining(alias ->
                                    aliases.computeIfAbsent(alias, k -> ConcurrentHashMap.newKeySet()).add(target));
                        }
                    }
                    sendJson(exchange, 200, Map.of("acknowledged", true));
                    return;
                }
                if ("DELETE".equals(method)) {
                    indices.remove(target);
                    aliases.values().forEach(set -> set.remove(target));
                    sendJson(exchange, 200, Map.of("acknowledged", true));
                    return;
                }
            }

            if (parts.length == 2) {
                String target = parts[0];
                String op = parts[1];
                String resolved = resolveSingleIndex(target);
                if (resolved == null) {
                    sendJson(exchange, 404, Map.of("error", "index_not_found"));
                    return;
                }
                if ("_refresh".equals(op) && "POST".equals(method)) {
                    sendJson(exchange, 200, Map.of("_shards", Map.of("successful", 1)));
                    return;
                }
                if ("_count".equals(op) && "GET".equals(method)) {
                    sendJson(exchange, 200, Map.of("count", indices.get(resolved).size()));
                    return;
                }
                if ("_search".equals(op) && "POST".equals(method)) {
                    JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
                    List<Map<String, Object>> hits = searchDocs(indices.get(resolved), req);
                    sendJson(exchange, 200, Map.of(
                            "hits", Map.of(
                                    "total", Map.of("value", hits.size()),
                                    "hits", hits
                            ),
                            "aggregations", Map.of()
                    ));
                    return;
                }
            }

            if (parts.length == 3 && "_doc".equals(parts[1])) {
                String target = parts[0];
                String id = parts[2];
                String resolved = resolveSingleIndex(target);
                if (resolved == null) {
                    sendJson(exchange, 404, Map.of("error", "index_not_found"));
                    return;
                }
                if ("PUT".equals(method)) {
                    indices.get(resolved).put(id, mapper.readTree(body));
                    if (onIndexHook != null) {
                        onIndexHook.accept(resolved, id);
                    }
                    sendJson(exchange, 200, Map.of("result", "created", "_id", id));
                    return;
                }
                if ("DELETE".equals(method)) {
                    Object removed = indices.get(resolved).remove(id);
                    sendJson(exchange, removed == null ? 404 : 200, Map.of("result", removed == null ? "not_found" : "deleted"));
                    return;
                }
            }

            sendJson(exchange, 400, Map.of("error", "unsupported " + method + " " + path));
        }

        private String resolveSingleIndex(String target) {
            if (indices.containsKey(target)) return target;
            Set<String> targets = aliases.get(target);
            if (targets != null && !targets.isEmpty()) {
                return targets.iterator().next();
            }
            return null;
        }

        private List<Map<String, Object>> searchDocs(Map<String, JsonNode> store, JsonNode req) {
            boolean includeSource = !req.has("_source") || req.path("_source").asBoolean(true);
            List<JsonNode> matched = new ArrayList<>();
            for (JsonNode doc : store.values()) {
                if (matchesQuery(doc, req.path("query"))) {
                    matched.add(doc);
                }
            }
            if (req.has("sort") && req.path("sort").isArray() && !req.path("sort").isEmpty()) {
                JsonNode sortSpec = req.path("sort").get(0);
                if (sortSpec.isObject() && sortSpec.fieldNames().hasNext()) {
                    String field = sortSpec.fieldNames().next();
                    String dir = sortSpec.path(field).asText("asc");
                    matched.sort((a, b) -> {
                        int cmp = Double.compare(a.path(field).asDouble(), b.path(field).asDouble());
                        return "desc".equalsIgnoreCase(dir) ? -cmp : cmp;
                    });
                }
            }
            List<Map<String, Object>> hits = new ArrayList<>();
            for (JsonNode doc : matched) {
                Map<String, Object> hit = new LinkedHashMap<>();
                hit.put("_id", doc.path("id").asText());
                if (includeSource) hit.put("_source", doc);
                hits.add(hit);
            }
            return hits;
        }

        private boolean matchesQuery(JsonNode doc, JsonNode query) {
            if (query.isMissingNode() || query.isEmpty() || query.has("match_all")) return true;
            if (query.has("bool")) {
                JsonNode must = query.path("bool").path("must");
                if (must.has("match_phrase_prefix")) {
                    String prefix = must.path("match_phrase_prefix").path("title").path("query").asText("");
                    if (!doc.path("title").asText("").toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT))) {
                        return false;
                    }
                }
                for (JsonNode f : query.path("bool").path("filter")) {
                    if (f.has("term")) {
                        var fields = f.path("term").fields();
                        while (fields.hasNext()) {
                            var entry = fields.next();
                            if (!doc.path(entry.getKey()).asText().equals(entry.getValue().asText())) return false;
                        }
                    }
                    if (f.has("range")) {
                        var fields = f.path("range").fields();
                        while (fields.hasNext()) {
                            var entry = fields.next();
                            double val = doc.path(entry.getKey()).asDouble();
                            JsonNode bounds = entry.getValue();
                            if (bounds.has("gte") && val < bounds.get("gte").asDouble()) return false;
                            if (bounds.has("lte") && val > bounds.get("lte").asDouble()) return false;
                        }
                    }
                }
            }
            return true;
        }

        private void sendJson(HttpExchange exchange, int status, Object payload) throws IOException {
            byte[] bytes = mapper.writeValueAsBytes(payload);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
