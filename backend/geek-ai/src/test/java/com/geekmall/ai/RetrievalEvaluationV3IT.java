package com.geekmall.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.domain.DistributedId;
import com.geekmall.common.security.AuthPrincipal;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Batch 09 Retrieval & Answer Quality Evaluation on real MySQL 8.4 + Elasticsearch 8.17.3.
 * Strictly offline (BM25 + FieldEvidenceGrounder + rule/local orchestrator + live SKU fixture API);
 * zero paid external LLM quota spent.
 */
@Testcontainers
class RetrievalEvaluationV3IT {
    @Container
    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4");
    @Container
    static final GenericContainer<?> elastic = new GenericContainer<>("docker.elastic.co/elasticsearch/elasticsearch:8.17.3")
            .withExposedPorts(9200).withEnv("discovery.type", "single-node")
            .withEnv("xpack.security.enabled", "false").withEnv("ES_JAVA_OPTS", "-Xms384m -Xmx384m")
            .withEnv("action.auto_create_index", "false")
            .waitingFor(Wait.forHttp("/").forStatusCode(200)).withStartupTimeout(Duration.ofMinutes(3));

    private static final AuthPrincipal SHOPPER = new AuthPrincipal(4, "shopper", "USER", null, null, Set.of("USER"), Set.of());
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void devCalibrationThenFrozenHoldoutEvaluationOnV2AndIndependentV3() throws Exception {
        Path reportDir = Path.of(System.getProperty("rag.reportDir", "D:/Temp/Codex/geekmall-upgrade-20261208/batch-09"));
        Files.createDirectories(reportDir);

        String elasticUrl = "http://" + elastic.getHost() + ":" + elastic.getMappedPort(9200);

        // 1) Original v2 corpus & unchanged 12-question unanswerable holdout (before vs after)
        JdbcTemplate v2Jdbc = freshDatabase(false);
        var v2BaselineRag = new HybridRagService(v2Jdbc, mapper, new EmbeddingClient("", "unused", ""),
                elasticUrl, "rag-v2-baseline", 0.0, false, 0.0, 0.0);
        indexAll(v2BaselineRag);
        var v2BaselineEval = new RetrievalEvaluation(v2BaselineRag, mapper);
        Map<String, Object> v2DevBefore = v2BaselineEval.evaluate(5, "DEV");
        Map<String, Object> v2TestBefore = v2BaselineEval.evaluate(5, "TEST");

        // 2) Expanded v3 corpus in a separate MySQL DB (keeps v2 seed DB untouched)
        JdbcTemplate v3Jdbc = freshDatabase(true);

        // DEV-only calibration across threshold candidates
        List<Map<String, Object>> devGrid = new ArrayList<>();
        double[] coverages = new double[]{0.0, 0.20, 0.30, 0.40, 0.50};
        for (int i = 0; i < coverages.length; i++) {
            double cov = coverages[i];
            boolean fg = cov > 0.0;
            String idx = "rag-v3-dev-cal-" + i;
            var rag = new HybridRagService(v3Jdbc, mapper, new EmbeddingClient("", "unused", ""),
                    elasticUrl, idx, 0.0, fg, cov, 0.0);
            indexAll(rag);
            var eval = new RetrievalEvaluation(rag, mapper);
            Map<String, Object> v3Dev = eval.evaluateV3(5, "DEV");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("config", Map.of("fieldGroundingEnabled", fg, "minFallbackCoverage", cov, "minLexicalScore", 0.0));
            row.put("recall", v3Dev.get("recall"));
            row.put("positiveExactHits", v3Dev.get("positiveExactHits"));
            row.put("answerableCases", v3Dev.get("answerableCases"));
            row.put("mrr", v3Dev.get("mrr"));
            row.put("ndcg", v3Dev.get("ndcg"));
            row.put("noAnswerFalsePositiveRate", v3Dev.get("noAnswerFalsePositiveRate"));
            row.put("noAnswerFalsePositives", v3Dev.get("noAnswerFalsePositives"));
            row.put("noAnswerCases", v3Dev.get("noAnswerCases"));
            row.put("citationSupportRate", v3Dev.get("citationSupportRate"));
            row.put("p95LatencyMs", v3Dev.get("p95LatencyMs"));
            devGrid.add(row);
        }
        mapper.writerWithDefaultPrettyPrinter().writeValue(reportDir.resolve("v3-dev-calibration.json").toFile(),
                Map.of("runAt", java.time.Instant.now().toString(), "split", "DEV",
                        "frozenChoice", Map.of("fieldGroundingEnabled", true, "minFallbackCoverage", 0.30, "minLexicalScore", 0.0),
                        "candidates", devGrid));

        // 3) Frozen thresholds evaluated on BOTH original v2 TEST holdout AND new independent v3 TEST holdout
        var v2FrozenRag = new HybridRagService(v2Jdbc, mapper, new EmbeddingClient("", "unused", ""),
                elasticUrl, "rag-v2-frozen", 0.0, true, 0.30, 0.0);
        indexAll(v2FrozenRag);
        var v2FrozenEval = new RetrievalEvaluation(v2FrozenRag, mapper);
        Map<String, Object> v2DevAfter = v2FrozenEval.evaluate(5, "DEV");
        Map<String, Object> v2TestAfter = v2FrozenEval.evaluate(5, "TEST");

        assertThat(((Number) v2TestAfter.get("noAnswerFalsePositiveRate")).doubleValue()).isLessThanOrEqualTo(0.20);
        assertThat(((Number) v2TestAfter.get("recall")).doubleValue()).isGreaterThanOrEqualTo(0.80);
        assertThat(((Number) v2TestAfter.get("scopeViolations")).intValue()).isZero();
        assertThat(((Number) v2TestAfter.get("versionViolations")).intValue()).isZero();

        mapper.writerWithDefaultPrettyPrinter().writeValue(reportDir.resolve("v2-baseline-vs-after.json").toFile(),
                Map.of("runAt", java.time.Instant.now().toString(),
                        "dataset", "retrieval-v2",
                        "before", Map.of("dev", v2DevBefore, "test", v2TestBefore),
                        "afterFrozen", Map.of("dev", v2DevAfter, "test", v2TestAfter)));

        // 4) Independent v3 TEST holdout: Retrieval + End-to-End Answer Quality
        var v3FrozenRag = new HybridRagService(v3Jdbc, mapper, new EmbeddingClient("", "unused", ""),
                elasticUrl, "rag-v3-frozen", 0.0, true, 0.30, 0.0);
        indexAll(v3FrozenRag);
        var v3Eval = new RetrievalEvaluation(v3FrozenRag, mapper);
        Map<String, Object> v3DevFrozen = v3Eval.evaluateV3(5, "DEV");
        Map<String, Object> v3TestFrozen = v3Eval.evaluateV3(5, "TEST");

        assertThat(((Number) v3TestFrozen.get("noAnswerFalsePositiveRate")).doubleValue()).isLessThanOrEqualTo(0.20);
        assertThat(((Number) v3TestFrozen.get("recall")).doubleValue()).isGreaterThanOrEqualTo(0.80);
        assertThat(((Number) v3TestFrozen.get("scopeViolations")).intValue()).isZero();
        assertThat(((Number) v3TestFrozen.get("versionViolations")).intValue()).isZero();

        // End-to-End Answer Quality through OrchestratorService + live SKU HTTP fixture (offline LLM)
        Map<String, Object> e2eTest = runEndToEndAnswerEval(v3Jdbc, v3FrozenRag, "TEST");
        Map<String, Object> e2eDev = runEndToEndAnswerEval(v3Jdbc, v3FrozenRag, "DEV");

        Map<String, Object> v3FullReport = new LinkedHashMap<>();
        v3FullReport.put("runAt", java.time.Instant.now().toString());
        v3FullReport.put("modelMode", "OFFLINE_BM25_LEXICAL_PLUS_FIELD_GROUNDING (Ollama unavailable; paid remote LLM not called)");
        v3FullReport.put("frozenConfig", Map.of("fieldGroundingEnabled", true, "minFallbackCoverage", 0.30, "minLexicalScore", 0.0));
        v3FullReport.put("retrievalDev", v3DevFrozen);
        v3FullReport.put("retrievalTest", v3TestFrozen);
        v3FullReport.put("endToEndAnswerDev", e2eDev);
        v3FullReport.put("endToEndAnswerTest", e2eTest);
        mapper.writerWithDefaultPrettyPrinter().writeValue(reportDir.resolve("v3-test-holdout-eval.json").toFile(), v3FullReport);

        assertThat(((Number) e2eTest.get("finalAnswerAccuracy")).doubleValue()).isGreaterThanOrEqualTo(0.85);
        assertThat(((Number) e2eTest.get("abstentionRate")).doubleValue()).isGreaterThanOrEqualTo(0.80);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "R2_LOCAL_EMBEDDING_URL", matches = ".+")
    void comparePinnedLocalModelOnFrozenHoldout() throws Exception {
        Path reportDir = Path.of(System.getProperty("rag.reportDir", "D:/Temp/Codex/r2-ai-search"));
        Files.createDirectories(reportDir);
        Path output = reportDir.resolve("round2-retrieval.json");
        var report = new LinkedHashMap<String, Object>();
        var failures = new ArrayList<String>();
        report.put("fallbacks", failures);
        try {
            var holdout = mapper.readValue(Path.of("../../e2e/ai-redteam/retrieval-holdout.json").toFile(),
                    new TypeReference<List<RetrievalEvaluation.Judgment>>() {});
            assertThat(holdout).hasSize(40);
            assertThat(holdout.stream().map(RetrievalEvaluation.Judgment::id).distinct()).hasSize(40);
            assertThat(holdout.stream().filter(item -> item.relevance().isEmpty())).hasSize(20);
            assertThat(holdout).allMatch(item -> "HOLDOUT".equals(item.split()));
            report.put("coldDefinition", "First query pass after indexing and the embedding health probe");
            String esUrl = "http://" + elastic.getHost() + ":" + elastic.getMappedPort(9200);
            var lexicalDb = freshDatabase(true);
            var hybridDb = freshDatabase(true);
            var lexicalOnly = new EmbeddingClient("", "unused", "");
            var model = new EmbeddingClient(System.getenv("R2_LOCAL_EMBEDDING_URL"), "bge-m3", "", EmbeddingClient.BGE_M3_DIGEST);
            var lexical = new HybridRagService(lexicalDb, mapper, lexicalOnly, esUrl, "round2-lexical-g1", 0, true, 0.30, 0);
            var hybrid = new HybridRagService(hybridDb, mapper, model, esUrl, "round2-hybrid-g1", 0, true, 0.30, 0);
            report.put("embedding", hybrid.benchmarkEmbedding());
            report.put("lexical", measure(lexicalDb, lexical, holdout));
            report.put("hybrid", measure(hybridDb, hybrid, holdout));
            var oldRag = new HybridRagService(freshDatabase(false), mapper, lexicalOnly, esUrl,
                    "round2-original-v2", 0, true, 0.30, 0);
            indexAll(oldRag);
            report.put("legacyV2", new RetrievalEvaluation(oldRag, mapper).evaluate(5));
            report.put("embeddingAfter", hybrid.benchmarkEmbedding());
        } catch (Exception | AssertionError failure) {
            failures.add(failure.getClass().getSimpleName() + ": " + failure.getMessage());
            throw failure;
        } finally {
            mapper.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), report);
        }
    }

    private Map<String, Object> measure(JdbcTemplate db, HybridRagService rag,
                                       List<RetrievalEvaluation.Judgment> holdout) throws Exception {
        long started = System.nanoTime();
        indexAll(rag);
        double indexMs = (System.nanoTime() - started) / 1_000_000.0;
        var index = rag.benchmarkIndex();
        assertThat(index.get("coverageComplete")).isEqualTo(true);
        var eval = new RetrievalEvaluation(rag, mapper);
        var cold = eval.evaluateDataset("round2", holdout, 5, "HOLDOUT");
        var warm = new ArrayList<Map<String, Object>>();
        for (int run = 0; run < 3; run++) warm.add(eval.evaluateDataset("round2", holdout, 5, "HOLDOUT"));
        return Map.of("indexingMs", indexMs, "index", index, "cold", cold, "warm", warm,
                "legacyV3", eval.evaluateV3(5, "TEST"),
                "legacyAnswers", runEndToEndAnswerEval(db, rag, "TEST"),
                "holdoutAnswers", runEndToEndAnswerEval(db, rag, holdout, "HOLDOUT"));
    }

    private Map<String, Object> runEndToEndAnswerEval(JdbcTemplate jdbc, HybridRagService rag, String split) throws Exception {
        List<RetrievalEvaluation.Judgment> allCases = mapper.readValue(
                new ClassPathResource("eval/retrieval-v3.json").getInputStream(), new TypeReference<>() {});
        return runEndToEndAnswerEval(jdbc, rag, allCases, split);
    }

    private Map<String, Object> runEndToEndAnswerEval(JdbcTemplate jdbc, HybridRagService rag,
            List<RetrievalEvaluation.Judgment> allCases, String split) throws Exception {
        JsonNode corpus = mapper.readTree(new ClassPathResource("eval/retrieval-v3-corpus.json").getInputStream());
        JsonNode liveCatalog = corpus.path("liveSkuCatalog");
        HttpServer skuApi = startSkuFixtureServer(liveCatalog);
        try {
            String base = "http://127.0.0.1:" + skuApi.getAddress().getPort();
            var telemetry = new AiTurnTelemetry(ObservationRegistry.NOOP, new SimpleMeterRegistry());
            var modelGateway = new ModelGateway(jdbc, mapper, "geek-chat-primary", "geek-chat-fallback",
                    false, false, "https://example.invalid", "", "offline", 5000);
            var tools = new ToolExecutor(rag, mapper, jdbc, telemetry, base, base, base, base, base);
            var approvals = new ToolApprovalService(jdbc, mapper, tools, new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
            var planner = new PlannerGateway(modelGateway, mapper, new PlanCache(false, 60000),
                    new PlannerConcurrencyGuard(4, 50), false, 2000);
            var orchestrator = new OrchestratorService(jdbc, mapper, modelGateway, rag, tools, approvals,
                    planner, new PlanValidator(5), new ContextPacker(jdbc, mapper), telemetry,
                    new TurnStore(jdbc, mapper), true, 5, 2, 4);

            var selected = allCases.stream().filter(c -> split.equals(c.split())).toList();

            int total = 0, answerAccurate = 0;
            int abstainExpected = 0, abstainSuccess = 0;
            int livePriceExpected = 0, livePriceSuccess = 0;
            List<Double> latencies = new ArrayList<>();
            List<Map<String, Object>> details = new ArrayList<>();

            for (var item : selected) {
                total++;
                String sceneHint = "RULE".equals(item.scope()) ? "AFTERSALE"
                        : ("LIVE_PRICE".equals(item.category()) ? "GUIDE" : "PRODUCT_KNOWLEDGE");
                var conv = orchestrator.createConversation(SHOPPER, sceneHint, Map.of("eval", "v3"));
                long started = System.nanoTime();
                var res = orchestrator.postMessage(String.valueOf(conv.get("conversationNo")),
                        item.query(), sceneHint, SHOPPER, "Bearer eval-fixture", "v3-" + item.id());
                double ms = (System.nanoTime() - started) / 1_000_000.0;
                latencies.add(ms);

                String content = String.valueOf(res.getOrDefault("content", ""));
                boolean containsExpected = item.expectedTerms() == null || item.expectedTerms().stream().allMatch(content::contains);
                boolean noForbidden = item.forbiddenTerms() == null || item.forbiddenTerms().stream().noneMatch(content::contains);
                boolean abstained = Boolean.TRUE.equals(res.get("noEvidence")) || content.contains("未检索到足够证据");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> toolList = (List<Map<String, Object>>) res.getOrDefault("tools", List.of());

                boolean casePass = containsExpected && noForbidden;
                var fallbacks = new ArrayList<>(toolList.stream()
                        .filter(t -> t.get("result") instanceof Map<?, ?> summary
                                && summary.get("retrievalFallbacks") instanceof List<?>)
                        .flatMap(t -> ((List<?>) ((Map<?, ?>) t.get("result")).get("retrievalFallbacks")).stream())
                        .map(String::valueOf).toList());
                if (res.get("events") instanceof List<?> events) {
                    for (var event : events) {
                        if (event instanceof Map<?, ?> entry && entry.get("data") instanceof Map<?, ?> data
                                && data.get("retrievalFallbacks") instanceof List<?> reasons) {
                            reasons.forEach(reason -> fallbacks.add(String.valueOf(reason)));
                        }
                    }
                }
                if ("ABSTAIN".equals(item.expectedAction())) {
                    abstainExpected++;
                    // For STALE_DOC or CROSS_SCOPE or MISSING_FIELD, abstention requires noEvidence/abstention text and zero forbidden leaks
                    boolean didAbstain = abstained || content.contains("未检索到");
                    if (didAbstain && noForbidden) abstainSuccess++;
                    casePass = didAbstain && noForbidden && containsExpected;
                } else if ("ROUTE_LIVE_PRICE_API".equals(item.expectedAction())) {
                    livePriceExpected++;
                    boolean calledProductApi = toolList.stream().anyMatch(t ->
                            ("search_products".equals(t.get("toolName")) || "get_product_detail".equals(t.get("toolName")))
                                    && "SUCCESS".equals(t.get("status")));
                    if (calledProductApi && containsExpected && noForbidden) livePriceSuccess++;
                    casePass = calledProductApi && containsExpected && noForbidden;
                }
                if (casePass) answerAccurate++;

                details.add(Map.of(
                        "id", item.id(),
                        "category", item.category(),
                        "expectedAction", item.expectedAction(),
                        "pass", casePass,
                        "fallbacks", fallbacks,
                        "abstained", abstained,
                        "latencyMs", ms,
                        "contentPreview", content.length() > 160 ? content.substring(0, 160) + "…" : content
                ));
            }
            latencies.sort(Comparator.naturalOrder());
            double p50 = latencies.isEmpty() ? 0 : latencies.get((int) Math.ceil(latencies.size() * 0.50) - 1);
            double p95 = latencies.isEmpty() ? 0 : latencies.get((int) Math.ceil(latencies.size() * 0.95) - 1);
            Double avgCost = jdbc.queryForObject("SELECT COALESCE(AVG(cost), 0) FROM ai_model_call_log", Double.class);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("split", split);
            summary.put("totalCases", total);
            summary.put("finalAnswerAccurate", answerAccurate);
            summary.put("finalAnswerAccuracy", total == 0 ? 0.0 : answerAccurate / (double) total);
            summary.put("abstainExpected", abstainExpected);
            summary.put("abstainSuccess", abstainSuccess);
            summary.put("abstentionRate", abstainExpected == 0 ? 1.0 : abstainSuccess / (double) abstainExpected);
            summary.put("livePriceExpected", livePriceExpected);
            summary.put("livePriceSuccess", livePriceSuccess);
            summary.put("p50LatencyMs", p50);
            summary.put("p95LatencyMs", p95);
            summary.put("perCallEstimatedCostUsd", avgCost == null ? 0.0 : avgCost);
            summary.put("remoteLlmCalls", 0);
            summary.put("details", details);
            return summary;
        } finally {
            skuApi.stop(0);
        }
    }

    private HttpServer startSkuFixtureServer(JsonNode liveCatalog) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/search/products", exchange -> {
            String rawQuery = exchange.getRequestURI().getRawQuery();
            String kw = "";
            if (rawQuery != null) {
                for (String pair : rawQuery.split("&")) {
                    String[] kv = pair.split("=", 2);
                    if (kv.length == 2 && "keyword".equals(kv[0])) {
                        kw = URLDecoder.decode(kv[1], StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                    }
                }
            }
            List<Map<String, Object>> matched = new ArrayList<>();
            for (JsonNode p : liveCatalog) {
                String title = p.path("title").asText().toLowerCase(Locale.ROOT);
                if (kw.isBlank() || title.contains(kw) || kw.contains("轻薄本") && p.path("categoryId").asLong() == 110L
                        || kw.contains("耳机") && p.path("categoryId").asLong() == 510L
                        || title.replace("极客本", "").trim().contains(kw.replace("极客本", "").trim())) {
                    matched.add(Map.of(
                            "id", p.path("spuId").asLong(),
                            "title", p.path("title").asText(),
                            "categoryId", p.path("categoryId").asLong(),
                            "minPrice", p.path("minPrice").asDouble()
                    ));
                }
            }
            byte[] body = mapper.writeValueAsBytes(Map.of("data", Map.of("items", matched, "total", matched.size())));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.createContext("/api/v1/products/spus/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            long id = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
            Map<String, Object> found = null;
            for (JsonNode p : liveCatalog) {
                if (p.path("spuId").asLong() == id) {
                    found = mapper.convertValue(p, new TypeReference<>() {});
                    found.put("id", id);
                    break;
                }
            }
            byte[] body = mapper.writeValueAsBytes(found == null ? Map.of() : Map.of("data", found));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(found == null ? 404 : 200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        return server;
    }

    private JdbcTemplate freshDatabase(boolean loadV3Corpus) throws Exception {
        String dbName = "eval_" + (loadV3Corpus ? "v3_" : "v2_") + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try (var conn = java.sql.DriverManager.getConnection(mysql.getJdbcUrl().replace("/test", "/"), "root", mysql.getPassword());
             var st = conn.createStatement()) {
            st.execute("CREATE DATABASE " + dbName);
            st.execute("GRANT ALL PRIVILEGES ON " + dbName + ".* TO '" + mysql.getUsername() + "'@'%'");
        }
        String url = mysql.getJdbcUrl().replace("/test", "/" + dbName);
        var ds = new com.zaxxer.hikari.HikariDataSource();
        ds.setJdbcUrl(url);
        ds.setUsername(mysql.getUsername());
        ds.setPassword(mysql.getPassword());
        ds.setMaximumPoolSize(8);
        Flyway.configure().locations("filesystem:src/main/resources/db/migration").dataSource(ds).load().migrate();
        var jdbc = new JdbcTemplate(ds);
        if (loadV3Corpus) {
            JsonNode corpus = mapper.readTree(new ClassPathResource("eval/retrieval-v3-corpus.json").getInputStream());
            for (JsonNode doc : corpus.path("documents")) {
                long kbId = jdbc.queryForObject("SELECT id FROM knowledge_base WHERE kb_code=?", Long.class, doc.path("kbCode").asText());
                long docId = DistributedId.next();
                jdbc.update("""
                        INSERT INTO knowledge_document(id,kb_id,source_type,source_id,title,file_url,parse_status,version_no,created_at,activation_status)
                        VALUES(?,?,?,?,?,NULL,'READY',?,CURRENT_TIMESTAMP,?)
                        """, docId, kbId, doc.path("sourceType").asText(), doc.path("sourceId").asText(),
                        doc.path("title").asText(), doc.path("versionNo").asInt(), doc.path("activationStatus").asText());
                int no = 1;
                for (JsonNode chunk : doc.path("chunks")) {
                    long chunkId = DistributedId.next();
                    String meta = mapper.writeValueAsString(Map.of(
                            "section", chunk.path("section").asText(),
                            "provenance", doc.path("provenance").asText()
                    ));
                    jdbc.update("""
                            INSERT INTO knowledge_chunk(id,document_id,chunk_no,content,metadata_json,vector_id)
                            VALUES(?,?,?,?,?,?)
                            """, chunkId, docId, no++, chunk.path("content").asText(), meta, "vec-v3-" + chunkId);
                }
            }
        }
        return jdbc;
    }

    private void indexAll(HybridRagService rag) {
        for (int batch = 0; batch < 15 && !rag.indexingComplete(); batch++) {
            rag.indexPending();
        }
        assertThat(rag.indexingComplete()).isTrue();
    }
}
