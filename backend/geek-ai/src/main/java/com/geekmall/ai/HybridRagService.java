package com.geekmall.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.web.InternalRestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class HybridRagService {
    private static final Logger log = LoggerFactory.getLogger(HybridRagService.class);
    private static final String PRODUCT = "PRODUCT";
    private static final String RULE = "RULE";
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RestClient es;
    private final EmbeddingClient embeddings;
    private final String index;
    private final double minimumSimilarity;
    private final boolean fieldGroundingEnabled;
    private final double minFallbackCoverage;
    private final double minLexicalScore;
    private final TransactionTemplate tx;

    HybridRagService(JdbcTemplate jdbc, ObjectMapper mapper, EmbeddingClient embeddings,
                     String esBase, String index) {
        this(jdbc, mapper, embeddings, esBase, index, 0, true, 0.0, 0.0);
    }

    @Autowired
    HybridRagService(JdbcTemplate jdbc, ObjectMapper mapper, EmbeddingClient embeddings,
                     @Value("${geek.elasticsearch-url}") String esBase,
                     @Value("${geek.knowledge.index:geek-knowledge-v2}") String index,
                     @Value("${geek.knowledge.minimum-similarity:0.62}") double minimumSimilarity,
                     @Value("${geek.knowledge.require-semantic-gate:false}") boolean requireSemanticGate,
                     @Value("${geek.knowledge.field-grounding-enabled:true}") boolean fieldGroundingEnabled,
                     @Value("${geek.knowledge.min-fallback-coverage:0.30}") double minFallbackCoverage,
                     @Value("${geek.knowledge.min-lexical-score:0.0}") double minLexicalScore) {
        this(jdbc, mapper, embeddings, esBase, index,
                embeddings.enabled() || requireSemanticGate ? minimumSimilarity : 0,
                fieldGroundingEnabled, minFallbackCoverage, minLexicalScore);
        if (requireSemanticGate && minimumSimilarity <= 0) throw new IllegalArgumentException("required semantic gate must have a positive threshold");
    }

    HybridRagService(JdbcTemplate jdbc, ObjectMapper mapper, EmbeddingClient embeddings,
                     String esBase, String index, double minimumSimilarity) {
        this(jdbc, mapper, embeddings, esBase, index, minimumSimilarity, true,
                Double.parseDouble(System.getProperty("rag.min.fallback.coverage", "0.30")),
                Double.parseDouble(System.getProperty("rag.min.lexical.score", "0.0")));
    }

    HybridRagService(JdbcTemplate jdbc, ObjectMapper mapper, EmbeddingClient embeddings,
                     String esBase, String index, double minimumSimilarity,
                     boolean fieldGroundingEnabled, double minFallbackCoverage, double minLexicalScore) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.es = InternalRestClient.create(esBase);
        this.embeddings = embeddings;
        this.index = index;
        if (!Double.isFinite(minimumSimilarity) || minimumSimilarity < 0 || minimumSimilarity > 1) {
            throw new IllegalArgumentException("minimum similarity must be between 0 and 1");
        }
        this.minimumSimilarity = minimumSimilarity;
        this.fieldGroundingEnabled = fieldGroundingEnabled;
        this.minFallbackCoverage = minFallbackCoverage;
        this.minLexicalScore = minLexicalScore;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(java.util.Objects.requireNonNull(jdbc.getDataSource())));
    }

    public List<Citation> retrieve(String query, int topK) {
        return retrieve(query, topK, PRODUCT);
    }

    List<Citation> retrieve(String query, int topK, String scope) {
        return retrieveWithAssessment(query, topK, scope, false).citations();
    }

    List<Citation> retrieveForEvaluation(String query, int topK, String scope) {
        return retrieveWithAssessment(query, topK, scope, true).citations();
    }

    RetrievalAssessment retrieveWithAssessment(String query, int topK, String scope) {
        return retrieveWithAssessment(query, topK, scope, false);
    }

    RetrievalAssessment retrieveForEvaluationWithAssessment(String query, int topK, String scope) {
        return retrieveWithAssessment(query, topK, scope, true);
    }

    private RetrievalAssessment retrieveWithAssessment(String query, int topK, String scope, boolean requireBackends) {
        if (query == null || query.isBlank() || topK < 1 || !(PRODUCT.equals(scope) || RULE.equals(scope))) {
            return new RetrievalAssessment(List.of(), null, List.of(), false);
        }
        if (minimumSimilarity > 0 && !embeddings.enabled()) {
            if (requireBackends) throw new BusinessException("AI50315", "语义证据门禁未配置真实 embedding 后端");
            return new RetrievalAssessment(List.of(), FieldEvidenceGrounder.describeRequestedField(query, scope),
                    List.of("SEMANTIC_BACKEND_UNCONFIGURED"), false);
        }
        if (fieldGroundingEnabled && PRODUCT.equals(scope) && FieldEvidenceGrounder.isLivePricingQuery(query)) {
            return new RetrievalAssessment(List.of(), "实时商品售价", List.of("PRICE_REQUIRES_LIVE_API"), false);
        }
        int k = Math.min(20, topK);
        int candidates = k * 4;
        var filters = new ArrayList<Map<String, Object>>();
        filters.add(Map.of("term", Map.of("kbCode", scope)));
        filters.add(Map.of("term", Map.of("scopeType", "PUBLIC")));
        var fallbacks = new ArrayList<String>();
        var lexicalHits = recallHits(Map.of("size", candidates, "_source", false,
                "query", Map.of("bool", Map.of("filter", filters, "must", Map.of("multi_match",
                        Map.of("query", query, "fields", List.of("title^2", "content")))))), requireBackends, fallbacks, "ELASTICSEARCH_LEXICAL_UNAVAILABLE");
        Map<Long, Double> lexicalScores = new HashMap<>();
        List<Long> lexical = new ArrayList<>();
        for (Hit h : lexicalHits) {
            lexical.add(h.id());
            lexicalScores.put(h.id(), h.score());
        }
        List<Long> semantic = List.of();
        Map<Long, Double> semanticScores = new HashMap<>();
        if (embeddings.enabled()) {
            try {
                var vector = embeddings.query(query);
                var vectorFilters = new ArrayList<>(filters);
                vectorFilters.add(Map.of("term", Map.of("embeddingModel", embeddings.model())));
                var semHits = recallHits(Map.of("size", candidates, "_source", false, "knn",
                        Map.of("field", "embedding", "query_vector", vector, "k", candidates,
                                "num_candidates", candidates * 4, "filter", vectorFilters,
                                "similarity", minimumSimilarity > 0 ? minimumSimilarity : 0.45)), requireBackends, fallbacks, "ELASTICSEARCH_VECTOR_UNAVAILABLE");
                List<Long> semIds = new ArrayList<>();
                for (Hit h : semHits) {
                    semIds.add(h.id());
                    semanticScores.put(h.id(), h.score());
                }
                semantic = semIds;
            } catch (RuntimeException e) {
                if (e instanceof BusinessException business) throw business;
                if (requireBackends) throw new BusinessException("AI50315", "EMBEDDING_UNAVAILABLE");
                fallbacks.add("EMBEDDING_UNAVAILABLE");
                log.warn("Embedding unavailable ({})", e.getClass().getSimpleName());
            }
        }
        Map<Long, Double> ranking = reciprocalRanks(lexical, semantic);
        if (minimumSimilarity > 0) {
            var admitted = new HashSet<>(semantic);
            ranking.keySet().removeIf(id -> !admitted.contains(id));
        }
        if (ranking.isEmpty()) {
            return new RetrievalAssessment(List.of(), FieldEvidenceGrounder.describeRequestedField(query, scope),
                    List.of("NO_CANDIDATE"), false, List.copyOf(fallbacks));
        }
        String placeholders = ranking.keySet().stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object> parameters = new ArrayList<>(ranking.keySet());
        parameters.add(scope);
        Map<Long, Citation> current = new HashMap<>();
        jdbc.query("""
                SELECT c.id,c.content,c.metadata_json,d.id AS document_id,d.title,d.source_type,d.source_id,d.version_no
                FROM knowledge_chunk c JOIN knowledge_document d ON d.id=c.document_id
                JOIN knowledge_base kb ON kb.id=d.kb_id
                WHERE c.id IN (%s) AND kb.kb_code=? AND kb.scope_type='PUBLIC'
                    AND kb.status='ENABLED' AND d.parse_status='READY' AND d.activation_status='ACTIVE'
                """.formatted(placeholders), rs -> {
            long id = rs.getLong("id");
            Map<String, Object> debug = new LinkedHashMap<>();
            debug.put("scope", scope);
            if (lexicalScores.containsKey(id)) debug.put("esScore", lexicalScores.get(id));
            if (semanticScores.containsKey(id)) debug.put("semanticScore", semanticScores.get(id));
            current.put(id, new Citation(rs.getLong("document_id"), id, rs.getString("title"), rs.getString("source_type"),
                    rs.getString("source_id"), section(rs.getString("metadata_json")), rs.getString("version_no"),
                    rs.getString("content"), ranking.get(id), debug));
        }, parameters.toArray());

        boolean hadCandidates = !current.isEmpty();
        List<String> rejectedReasons = new ArrayList<>();
        String firstMissingField = null;
        var seenSources = new HashSet<String>();
        var admittedCitations = new ArrayList<Citation>();

        // Group candidate chunks by sourceId (in ranking order) so multi-field queries spanning two chunks
        // of the same active document can be grounded together, while single-field queries pick the exact supporting chunk.
        Map<String, List<Citation>> bySource = new LinkedHashMap<>();
        for (Long id : ranking.keySet()) {
            Citation citation = current.get(id);
            if (citation == null || citation.sourceId() == null) continue;
            if (!embeddings.enabled() && minLexicalScore > 0) {
                double esScore = lexicalScores.getOrDefault(id, 0.0);
                if (esScore < minLexicalScore) {
                    rejectedReasons.add(citation.sourceId() + ":LOW_LEXICAL_SCORE");
                    continue;
                }
            }
            bySource.computeIfAbsent(citation.sourceId(), key -> new ArrayList<>()).add(citation);
        }

        for (var entry : bySource.entrySet()) {
            List<Citation> group = entry.getValue();
            Citation chosen = null;
            if (!fieldGroundingEnabled) {
                chosen = group.getFirst();
            } else {
                for (Citation c : group) {
                    FieldEvidenceGrounder.Assessment a = FieldEvidenceGrounder.assess(query, scope, c, minFallbackCoverage);
                    if (a.supported()) {
                        chosen = c;
                        break;
                    }
                }
                if (chosen == null && group.size() > 1) {
                    String combinedTitle = group.getFirst().documentTitle();
                    String combinedSnippet = group.stream().map(Citation::snippet).distinct().collect(Collectors.joining("\n"));
                    FieldEvidenceGrounder.Assessment merged = FieldEvidenceGrounder.assessText(
                            query, scope, combinedTitle + "\n" + combinedSnippet, minFallbackCoverage);
                    if (merged.supported()) {
                        Citation primary = group.getFirst();
                        chosen = new Citation(primary.documentId(), primary.chunkId(), primary.documentTitle(),
                                primary.sourceType(), primary.sourceId(), primary.section(), primary.versionNo(),
                                combinedSnippet, primary.score(), primary.debug());
                    } else {
                        rejectedReasons.add(entry.getKey() + ":" + merged.reason());
                        if (firstMissingField == null) firstMissingField = merged.missingField();
                    }
                } else if (chosen == null) {
                    FieldEvidenceGrounder.Assessment single = FieldEvidenceGrounder.assess(
                            query, scope, group.getFirst(), minFallbackCoverage);
                    rejectedReasons.add(entry.getKey() + ":" + single.reason());
                    if (firstMissingField == null) firstMissingField = single.missingField();
                }
            }
            if (chosen != null && seenSources.add(chosen.sourceId())) {
                admittedCitations.add(chosen);
                if (admittedCitations.size() >= k) break;
            }
        }
        if (admittedCitations.isEmpty() && firstMissingField == null) {
            firstMissingField = FieldEvidenceGrounder.describeRequestedField(query, scope);
        }
        return new RetrievalAssessment(admittedCitations,
                admittedCitations.isEmpty() ? firstMissingField : null,
                rejectedReasons, hadCandidates, List.copyOf(fallbacks));
    }

    double minFallbackCoverage() { return minFallbackCoverage; }
    double minLexicalScore() { return minLexicalScore; }
    boolean fieldGroundingEnabled() { return fieldGroundingEnabled; }

    record RetrievalAssessment(List<Citation> citations, String missingField,
                               List<String> rejectedReasons, boolean hasCandidateMention, List<String> fallbacks) {
        RetrievalAssessment(List<Citation> citations, String missingField, List<String> rejectedReasons, boolean hasCandidateMention) {
            this(citations, missingField, rejectedReasons, hasCandidateMention, List.of());
        }
    }
    private record Hit(long id, double score) {}

    String embeddingModel() {
        return embeddings.enabled() ? embeddings.model() : "LEXICAL";
    }

    double minimumSimilarity() { return minimumSimilarity; }

    Map<String, Object> benchmarkIndex() {
        if (!indexingComplete()) throw new BusinessException("AI50315", "Index generation is incomplete");
        var corpus = jdbc.queryForList("""
                SELECT kb.kb_code,kb.scope_type,kb.status,d.source_type,d.source_id,d.title,d.version_no,
                    d.parse_status,d.activation_status,c.chunk_no,c.content,c.metadata_json,c.id
                FROM knowledge_chunk c JOIN knowledge_document d ON d.id=c.document_id
                JOIN knowledge_base kb ON kb.id=d.kb_id
                ORDER BY kb.kb_code,kb.scope_type,d.source_type,d.source_id,d.version_no,d.title,c.chunk_no,c.content
                """);
        var active = new ArrayList<Long>();
        for (var row : corpus) {
            long id = ((Number) row.remove("id")).longValue();
            if ("PUBLIC".equals(row.get("scope_type")) && "ENABLED".equals(row.get("status"))
                    && "READY".equals(row.get("parse_status")) && "ACTIVE".equals(row.get("activation_status"))) {
                active.add(id);
            }
        }
        if (active.isEmpty()) throw new BusinessException("AI50315", "Benchmark corpus is empty");
        long inventory = indexCount(Map.of("match_all", Map.of()));
        long covered = 0;
        for (int start = 0; start < active.size(); start += 500) {
            var ids = active.subList(start, Math.min(start + 500, active.size()));
            var filters = new ArrayList<Object>();
            filters.add(Map.of("ids", Map.of("values", ids)));
            if (embeddings.enabled()) {
                filters.add(Map.of("exists", Map.of("field", "embedding")));
                filters.add(Map.of("term", Map.of("embeddingModel", embeddings.model())));
            }
            covered += indexCount(Map.of("bool", Map.of("filter", filters)));
        }
        var result = new LinkedHashMap<String, Object>(indexStatus());
        result.put("activeChunks", active.size());
        result.put("coveredChunks", covered);
        result.put("indexedChunks", inventory);
        result.put("coverageComplete", inventory == active.size() && covered == active.size());
        try {
            byte[] encoded = mapper.writeValueAsBytes(corpus);
            var digest = java.security.MessageDigest.getInstance("SHA-256").digest(encoded);
            result.put("corpusSha256", java.util.HexFormat.of().formatHex(digest));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot hash benchmark corpus", e);
        }
        var stats = es.get().uri("/{index}/_stats/store", index).retrieve().body(JsonNode.class);
        long bytes = stats.path("_all").path("primaries").path("store").path("size_in_bytes").asLong(-1);
        if (bytes <= 0) throw new BusinessException("AI50315", "Index disk measurement is unavailable");
        result.put("diskBytes", bytes);
        return result;
    }

    private long indexCount(Map<String, ?> query) {
        var response = es.post().uri("/{index}/_count", index).body(Map.of("query", query)).retrieve().body(JsonNode.class);
        if (response == null || !response.path("count").isIntegralNumber()
                || response.path("_shards").path("failed").asInt() > 0) {
            throw new BusinessException("AI50315", "Index coverage measurement is incomplete");
        }
        return response.path("count").asLong();
    }

    Map<String, Object> benchmarkEmbedding() {
        JsonNode tag = embeddings.verifyPin();
        int dimensions = embeddings.query("极客商城检索验证").size();
        for (var model : embeddings.ollama("/api/ps").path("models")) {
            if (tag.path("digest").asText().equals(model.path("digest").asText()) && model.path("size").asLong() > 0) {
                return Map.of("digest", tag.path("digest").asText(),
                        "quantization", tag.path("details").path("quantization_level").asText(),
                        "dimensions", dimensions, "modelDiskBytes", tag.path("size").asLong(),
                        "modelMemoryBytes", model.path("size").asLong(), "modelVramBytes", model.path("size_vram").asLong());
            }
        }
        throw new BusinessException("AI50315", "Expected embedding model is not loaded");
    }

    boolean indexingComplete() {
        // A reusable ES name alone cannot prove that SQL success belongs to this physical index.
        IndexIdentity physical;
        try {
            physical = probeIndex();
        } catch (RuntimeException e) {
            return false;
        }
        var states = jdbc.queryForList("SELECT generation,model_profile,index_uuid FROM knowledge_index_state WHERE index_name=?", index);
        if (states.isEmpty() || !embeddingModel().equals(states.getFirst().get("model_profile"))) return false;
        if (physical == null || !physical.owned() || !physical.uuid().equals(states.getFirst().get("index_uuid"))) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT NOT EXISTS(
                  SELECT 1 FROM knowledge_chunk c JOIN knowledge_document d ON d.id=c.document_id
                  JOIN knowledge_base kb ON kb.id=d.kb_id
                  WHERE d.parse_status='READY' AND d.activation_status IN ('ACTIVE','CANDIDATE')
                    AND kb.status='ENABLED' AND kb.scope_type='PUBLIC'
                    AND (c.index_profile IS NULL OR c.index_profile<>?)
                )
                """, Boolean.class, profile(((Number) states.getFirst().get("generation")).longValue())));
    }

    private List<Hit> recallHits(Map<String, Object> request, boolean requireBackend,
                                 List<String> fallbacks, String failure) {
        try {
            JsonNode result = es.post().uri("/{index}/_search", index).body(request).retrieve().body(JsonNode.class);
            if (result == null || !result.path("hits").path("hits").isArray()
                    || result.path("timed_out").asBoolean() || result.path("_shards").path("failed").asInt() > 0) {
                throw new IllegalStateException("invalid Elasticsearch response");
            }
            var hits = new ArrayList<Hit>();
            for (JsonNode hit : result.path("hits").path("hits")) {
                hits.add(new Hit(Long.parseLong(hit.path("_id").asText()), hit.path("_score").asDouble(0.0)));
            }
            return hits;
        } catch (RuntimeException e) {
            if (requireBackend) throw new BusinessException("AI50315", failure);
            fallbacks.add(failure);
            log.warn("{} ({})", failure, e.getClass().getSimpleName());
            return List.of();
        }
    }

    static Map<Long, Double> reciprocalRanks(List<Long> lexical, List<Long> semantic) {
        Map<Long, Double> scores = new HashMap<>();
        for (List<Long> ranked : List.of(lexical, semantic)) {
            int rank = 1;
            for (Long id : ranked) scores.merge(id, 1.0 / (60 + rank++), Double::sum);
        }
        Map<Long, Double> sorted = new LinkedHashMap<>();
        scores.entrySet().stream().sorted(Map.Entry.<Long, Double>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey())).forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return sorted;
    }

    @Scheduled(fixedDelayString = "${geek.knowledge.index-interval:5000}")
    synchronized void indexPending() {
        List<Map<String, Object>> rows = List.of();
        try {
            // Probe before selecting work: a deleted ES index must reset already-successful SQL tasks.
            IndexSnapshot target = ensureIndex();
            String profile = target.profile();
            cleanupRetired();
            rows = jdbc.queryForList("""
                SELECT c.id,c.content,d.id AS document_id,d.title,k.kb_code,k.scope_type
                FROM knowledge_chunk c JOIN knowledge_document d ON d.id=c.document_id
                JOIN knowledge_base k ON k.id=d.kb_id
                WHERE d.parse_status='READY' AND k.status='ENABLED' AND k.scope_type='PUBLIC'
                  AND d.activation_status IN ('ACTIVE','CANDIDATE')
                  AND (c.index_profile IS NULL OR c.index_profile<>?)
                  AND (c.index_retry_at IS NULL OR c.index_retry_at<=CURRENT_TIMESTAMP)
                ORDER BY c.id LIMIT 16
                """, profile);
            List<List<Double>> vectors = embeddings.enabled()
                    && !rows.isEmpty() ? embeddings.embed(rows.stream().map(row -> String.valueOf(row.get("content"))).toList()) : List.of();
            StringBuilder bulk = new StringBuilder();
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.get(i);
                bulk.append(mapper.writeValueAsString(Map.of("index", Map.of("_id", row.get("id"))))).append('\n');
                var document = new LinkedHashMap<String, Object>();
                document.put("title", row.get("title"));
                document.put("content", row.get("content"));
                document.put("kbCode", row.get("kb_code"));
                document.put("scopeType", row.get("scope_type"));
                document.put("documentId", row.get("document_id"));
                if (!vectors.isEmpty()) {
                    document.put("embeddingModel", embeddings.model());
                    document.put("embedding", vectors.get(i));
                }
                bulk.append(mapper.writeValueAsString(document)).append('\n');
            }
            if (!rows.isEmpty()) {
                JsonNode result = es.post().uri("/{index}/_bulk?refresh=wait_for", index)
                    .contentType(org.springframework.http.MediaType.parseMediaType("application/x-ndjson"))
                    .body(bulk.toString().getBytes(StandardCharsets.UTF_8)).retrieve().body(JsonNode.class);
                if (result == null || result.path("errors").asBoolean(true)) throw new IllegalStateException("bulk indexing failed");
                IndexIdentity afterBulk = probeIndex();
                if (afterBulk == null || !afterBulk.owned() || !target.uuid().equals(afterBulk.uuid())) {
                    invalidateIdentity(target);
                    throw new IllegalStateException("physical index changed during bulk indexing");
                }
            }
            List<Map<String, Object>> indexed = rows;
            tx.executeWithoutResult(status -> {
                var state = lockState();
                if (!profile.equals(profile(((Number) state.get("generation")).longValue()))
                        || !target.uuid().equals(state.get("index_uuid"))) return;
                for (var row : indexed) {
                    jdbc.update("UPDATE knowledge_chunk SET index_profile=?,index_retry_at=NULL WHERE id=?", profile, row.get("id"));
                    // Off-sale can race an in-flight bulk write. Keep its cleanup retry durable.
                    jdbc.update("""
                            UPDATE knowledge_document SET index_cleanup_pending=TRUE WHERE id=?
                            AND activation_status IN ('SUPERSEDED','INACTIVE')
                            """, row.get("document_id"));
                }
                activateCompletedCandidates(profile);
                jdbc.update("""
                        UPDATE knowledge_index_state SET status=?,last_error=NULL,updated_at=CURRENT_TIMESTAMP WHERE index_name=?
                        """, pendingCount(profile) == 0 ? "READY" : "BUILDING", index);
            });
            cleanupRetired();
        } catch (Exception e) {
            for (var row : rows) {
                jdbc.update("UPDATE knowledge_chunk SET index_retry_at=TIMESTAMPADD(SECOND,15,CURRENT_TIMESTAMP) WHERE id=?", row.get("id"));
            }
            jdbc.update("""
                    UPDATE knowledge_index_state SET status='RETRYING',last_error=?,updated_at=CURRENT_TIMESTAMP WHERE index_name=?
                    """, e.getClass().getSimpleName(), index);
            log.warn("Knowledge indexing will retry ({})", e.getClass().getSimpleName());
        }
    }

    public synchronized Map<String, Object> rebuildIndex() {
        registerState();
        tx.executeWithoutResult(status -> {
            lockState();
            resetGeneration();
        });
        return indexStatus();
    }

    public synchronized Map<String, Object> requestActivation(long documentId) {
        return tx.execute(status -> {
            var docs = jdbc.queryForList("SELECT * FROM knowledge_document WHERE id=?", documentId);
            if (docs.isEmpty()) throw new BusinessException("AI40405", "知识文档不存在");
            var doc = docs.getFirst();
            jdbc.queryForObject("SELECT id FROM knowledge_base WHERE id=? FOR UPDATE", Long.class, doc.get("kb_id"));
            doc = jdbc.queryForMap("SELECT * FROM knowledge_document WHERE id=? FOR UPDATE", documentId);
            if (!"READY".equals(doc.get("parse_status"))) throw new BusinessException("AI40905", "仅可激活解析完成且未下架的文档");
            if ("ACTIVE".equals(doc.get("activation_status"))) {
                return Map.of("documentId", documentId, "activationStatus", "ACTIVE", "indexStatus", "CURRENT");
            }
            if ("CANDIDATE".equals(doc.get("activation_status"))) {
                return Map.of("documentId", documentId, "activationStatus", "CANDIDATE", "indexStatus", "PENDING");
            }
            jdbc.update("""
                    UPDATE knowledge_document SET activation_status='SUPERSEDED',index_cleanup_pending=TRUE
                    WHERE kb_id=? AND source_type=? AND source_id=? AND activation_status='CANDIDATE' AND id<>?
                    """, doc.get("kb_id"), doc.get("source_type"), doc.get("source_id"), documentId);
            jdbc.update("UPDATE knowledge_document SET activation_status='CANDIDATE',index_cleanup_pending=FALSE WHERE id=?", documentId);
            jdbc.update("UPDATE knowledge_chunk SET index_profile=NULL,index_retry_at=NULL WHERE document_id=?", documentId);
            return Map.of("documentId", documentId, "activationStatus", "CANDIDATE", "indexStatus", "PENDING");
        });
    }

    public Map<String, Object> indexStatus() {
        var rows = jdbc.queryForList("SELECT * FROM knowledge_index_state WHERE index_name=?", index);
        if (rows.isEmpty()) return Map.of("index", index, "status", "NOT_STARTED", "model", embeddingModel());
        var state = rows.getFirst();
        long generation = ((Number) state.get("generation")).longValue();
        var result = new LinkedHashMap<String, Object>();
        result.put("index", index);
        result.put("generation", generation);
        result.put("indexUuid", state.get("index_uuid"));
        result.put("model", state.get("model_profile"));
        result.put("status", state.get("status"));
        result.put("pendingChunks", pendingCount(profile(generation)));
        result.put("lastError", state.get("last_error"));
        return result;
    }

    private String profile(long generation) {
        return index + "/" + embeddingModel() + "/" + generation;
    }

    private void registerState() {
        jdbc.update("""
                INSERT INTO knowledge_index_state(index_name,generation,model_profile,status,updated_at)
                VALUES(?,0,?,'BUILDING',CURRENT_TIMESTAMP)
                ON DUPLICATE KEY UPDATE index_name=index_name
                """, index, embeddingModel());
    }

    private Map<String, Object> lockState() {
        return jdbc.queryForMap("SELECT * FROM knowledge_index_state WHERE index_name=? FOR UPDATE", index);
    }

    private void resetGeneration() {
        jdbc.update("""
                UPDATE knowledge_index_state SET generation=generation+1,model_profile=?,status='BUILDING',
                    last_error=NULL,updated_at=CURRENT_TIMESTAMP WHERE index_name=?
                """, embeddingModel(), index);
        jdbc.update("""
                UPDATE knowledge_chunk SET index_profile=NULL,index_retry_at=NULL
                WHERE document_id IN (SELECT id FROM knowledge_document WHERE parse_status='READY'
                    AND activation_status IN ('ACTIVE','CANDIDATE'))
                """);
    }

    private IndexIdentity probeIndex() {
        try {
            JsonNode response = es.get().uri("/{index}?filter_path=*.settings.index.uuid,*.mappings._meta.knowledgeOwner", index)
                    .retrieve().body(JsonNode.class);
            JsonNode details = response == null ? mapper.createObjectNode() : response.path(index);
            String uuid = details.path("settings").path("index").path("uuid").asText("");
            if (uuid.isBlank()) throw new IllegalStateException("missing physical Elasticsearch index identity");
            return new IndexIdentity(uuid, index.equals(details.path("mappings").path("_meta").path("knowledgeOwner").asText()));
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) return null;
            throw e;
        }
    }

    private IndexSnapshot ensureIndex() {
        registerState();
        IndexIdentity physical = probeIndex();
        // Invalidate SQL success durably before any external creation. A lost PUT response or
        // process exit must leave retryable chunks even when ES already committed the empty index.
        IndexPreparation prepared = tx.execute(status -> {
            var state = lockState();
            boolean recreate = physical == null || !physical.owned() || !physical.uuid().equals(state.get("index_uuid"));
            if (recreate || !embeddingModel().equals(state.get("model_profile"))
                    || ((Number) state.get("generation")).longValue() == 0) resetGeneration();
            if (recreate) jdbc.update("UPDATE knowledge_index_state SET index_uuid=NULL WHERE index_name=?", index);
            return new IndexPreparation(profile(((Number) lockState().get("generation")).longValue()), recreate);
        });
        if (prepared.recreate()) {
            // An automatically recreated index has dynamic mappings. Replace this SQL-derived
            // index explicitly instead of merely adopting its UUID and leaving broken filters.
            if (physical != null) {
                try { es.delete().uri("/{index}", index).retrieve().toBodilessEntity(); }
                catch (RestClientResponseException e) { if (e.getStatusCode().value() != 404) throw e; }
            }
            try {
                es.put().uri("/{index}", index).body(Map.of("mappings", Map.of(
                    "_meta", Map.of("knowledgeOwner", index), "properties", Map.of(
                    "title", Map.of("type", "text"),
                    "content", Map.of("type", "text"),
                    "kbCode", Map.of("type", "keyword"),
                    "scopeType", Map.of("type", "keyword"),
                    "documentId", Map.of("type", "long"),
                    "embeddingModel", Map.of("type", "keyword"),
                    "embedding", Map.of("type", "dense_vector", "dims", EmbeddingClient.DIMENSIONS,
                            "index", true, "similarity", "cosine"))))).retrieve().toBodilessEntity();
            } catch (RestClientResponseException e) {
                // Another creator may have won after the HEAD probe. All other failures retry.
                if (e.getStatusCode().value() != 400
                        || !e.getResponseBodyAsString().contains("resource_already_exists_exception")) throw e;
            }
        }
        IndexIdentity confirmed = prepared.recreate() ? probeIndex() : physical;
        if (confirmed == null || !confirmed.owned()) throw new IllegalStateException("knowledge index mapping is not owned");
        tx.executeWithoutResult(status -> {
            var state = lockState();
            if (!prepared.profile().equals(profile(((Number) state.get("generation")).longValue()))) {
                throw new IllegalStateException("knowledge index generation changed during preparation");
            }
            jdbc.update("UPDATE knowledge_index_state SET index_uuid=? WHERE index_name=?", confirmed.uuid(), index);
        });
        return new IndexSnapshot(prepared.profile(), confirmed.uuid());
    }

    private void invalidateIdentity(IndexSnapshot expected) {
        tx.executeWithoutResult(status -> {
            var state = lockState();
            if (expected.profile().equals(profile(((Number) state.get("generation")).longValue()))
                    && expected.uuid().equals(state.get("index_uuid"))) {
                resetGeneration();
                jdbc.update("UPDATE knowledge_index_state SET index_uuid=NULL WHERE index_name=?", index);
            }
        });
    }

    private record IndexIdentity(String uuid, boolean owned) {}
    private record IndexPreparation(String profile, boolean recreate) {}
    private record IndexSnapshot(String profile, String uuid) {}

    private long pendingCount(String profile) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM knowledge_chunk c JOIN knowledge_document d ON d.id=c.document_id
                JOIN knowledge_base k ON k.id=d.kb_id
                WHERE d.parse_status='READY' AND d.activation_status IN ('ACTIVE','CANDIDATE')
                  AND k.status='ENABLED' AND k.scope_type='PUBLIC'
                  AND (c.index_profile IS NULL OR c.index_profile<>?)
                """, Long.class, profile);
    }

    private void activateCompletedCandidates(String profile) {
        var candidates = jdbc.queryForList("""
                SELECT d.id,d.kb_id,d.source_type,d.source_id FROM knowledge_document d
                JOIN knowledge_base k ON k.id=d.kb_id
                WHERE d.parse_status='READY' AND d.activation_status='CANDIDATE'
                  AND k.status='ENABLED' AND k.scope_type='PUBLIC'
                  AND EXISTS(SELECT 1 FROM knowledge_chunk c WHERE c.document_id=d.id)
                  AND NOT EXISTS(SELECT 1 FROM knowledge_chunk c WHERE c.document_id=d.id
                      AND (c.index_profile IS NULL OR c.index_profile<>?)) ORDER BY d.id
                """, profile);
        for (var doc : candidates) {
            jdbc.queryForObject("SELECT id FROM knowledge_base WHERE id=? FOR UPDATE", Long.class, doc.get("kb_id"));
            // Ingest and off-sale share this KB lock; recheck after acquiring it.
            if (!"CANDIDATE".equals(jdbc.queryForObject("SELECT activation_status FROM knowledge_document WHERE id=?",
                    String.class, doc.get("id")))) continue;
            jdbc.update("""
                    UPDATE knowledge_document SET activation_status='SUPERSEDED',index_cleanup_pending=TRUE
                    WHERE kb_id=? AND source_type=? AND source_id=? AND activation_status='ACTIVE'
                    """, doc.get("kb_id"), doc.get("source_type"), doc.get("source_id"));
            jdbc.update("UPDATE knowledge_document SET activation_status='ACTIVE' WHERE id=?", doc.get("id"));
        }
    }

    private void cleanupRetired() {
        for (var doc : jdbc.queryForList("""
                SELECT id FROM knowledge_document WHERE index_cleanup_pending=TRUE
                  AND activation_status IN ('SUPERSEDED','INACTIVE') ORDER BY id LIMIT 16
                """)) {
            var ids = jdbc.queryForList("SELECT id FROM knowledge_chunk WHERE document_id=?", String.class, doc.get("id"));
            es.post().uri("/{index}/_delete_by_query?refresh=true", index)
                    .body(Map.of("query", Map.of("bool", Map.of("should", List.of(
                            Map.of("term", Map.of("documentId", doc.get("id"))),
                            Map.of("terms", Map.of("_id", ids))), "minimum_should_match", 1))))
                    .retrieve().toBodilessEntity();
            jdbc.update("UPDATE knowledge_document SET index_cleanup_pending=FALSE WHERE id=?", doc.get("id"));
        }
    }

    private String section(String metadata) {
        try {
            return mapper.readTree(metadata).path("section").asText("正文");
        } catch (Exception e) {
            return "正文";
        }
    }

    public String buildEvidence(List<Citation> citations) {
        if (citations.isEmpty()) return "未检索到足够证据，请勿编造参数。";
        StringBuilder text = new StringBuilder();
        for (Citation c : citations) {
            text.append(c.documentTitle()).append(" / ").append(c.section()).append(" v")
                    .append(c.versionNo()).append('\n').append(FieldEvidenceGrounder.redactDocPrices(c.snippet())).append("\n\n");
        }
        return text.toString();
    }

    public record Citation(long documentId, long chunkId, String documentTitle, String sourceType, String sourceId,
                           String section, String versionNo, String snippet, double score, Map<String, Object> debug) {
        public Map<String, Object> asMap() {
            var result = new LinkedHashMap<String, Object>();
            result.put("documentId", documentId);
            result.put("chunkId", chunkId);
            result.put("documentTitle", documentTitle);
            result.put("sourceType", sourceType);
            result.put("sourceId", sourceId);
            result.put("section", section);
            result.put("version", versionNo);
            result.put("scope", debug.get("scope"));
            result.put("snippet", snippet);
            result.put("score", score);
            return result;
        }
    }
}
