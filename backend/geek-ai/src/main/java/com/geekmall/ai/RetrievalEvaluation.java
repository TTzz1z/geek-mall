package com.geekmall.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Comparator;

@Service
class RetrievalEvaluation {
    private final HybridRagService rag;
    private final ObjectMapper mapper;
    private final List<Judgment> dataset;

    RetrievalEvaluation(HybridRagService rag, ObjectMapper mapper) throws IOException {
        this.rag = rag;
        this.mapper = mapper;
        this.dataset = loadDataset("eval/retrieval-v2.json");
    }

    private List<Judgment> loadDataset(String path) throws IOException {
        try (var input = new ClassPathResource(path).getInputStream()) {
            return mapper.readValue(input, new TypeReference<>() {});
        }
    }

    Map<String, Object> evaluate(int k) {
        return evaluate(k, "TEST");
    }

    Map<String, Object> evaluate(int k, String split) {
        return evaluateDataset("retrieval-v2", dataset, k, split);
    }

    Map<String, Object> evaluateV3(int k, String split) throws IOException {
        return evaluateDataset("retrieval-v3", loadDataset("eval/retrieval-v3.json"), k, split);
    }

    Map<String, Object> evaluateDataset(String datasetName, List<Judgment> items, int k, String split) {
        if (!List.of("DEV", "TEST", "HOLDOUT").contains(split)) throw new BusinessException("AI40006", "评测 split 必须是 DEV、TEST 或 HOLDOUT");
        if (!rag.indexingComplete()) throw new BusinessException("AI50315", "索引重建尚未完成");
        int limit = Math.max(1, Math.min(20, k));
        var selected = items.stream().filter(test -> split.equals(test.split())).toList();
        var details = new ArrayList<Map<String, Object>>();
        var answerable = new ArrayList<Scores>();
        var latencies = new ArrayList<Double>();
        int noAnswer = 0, falsePositives = 0, scopeViolations = 0, versionViolations = 0;
        int positiveHits = 0, totalCitations = 0, supportedCitations = 0;
        for (var test : selected) {
            long started = System.nanoTime();
            var assessment = rag.retrieveForEvaluationWithAssessment(test.query(), limit, test.scope());
            var citations = assessment != null ? assessment.citations()
                    : rag.retrieveForEvaluation(test.query(), limit, test.scope());
            String missingField = assessment != null ? assessment.missingField() : null;
            List<String> rejectedReasons = assessment != null ? assessment.rejectedReasons() : List.of();
            double latency = (System.nanoTime() - started) / 1_000_000.0;
            latencies.add(latency);
            var sources = citations.stream().map(HybridRagService.Citation::sourceId).toList();
            Scores score = score(sources, test.relevance(), limit);
            if (test.relevance().isEmpty()) {
                noAnswer++;
                if (!sources.isEmpty()) falsePositives++;
            } else {
                answerable.add(score);
                if (score.recall() >= 1.0 - 1e-9) positiveHits++;
            }
            for (var c : citations) {
                totalCitations++;
                if (FieldEvidenceGrounder.supports(test.query(), test.scope(), c)) {
                    supportedCitations++;
                }
            }
            scopeViolations += (int) citations.stream().filter(c -> !test.scope().equals(c.debug().get("scope"))).count();
            if (test.expectedVersions() != null) {
                versionViolations += (int) citations.stream().filter(c -> test.expectedVersions().containsKey(c.sourceId())
                        && !test.expectedVersions().get(c.sourceId()).equals(c.versionNo())).count();
            }
            var detail = new LinkedHashMap<String, Object>();
            detail.put("id", test.id());
            detail.put("category", test.category());
            detail.put("query", test.query());
            detail.put("scope", test.scope());
            detail.put("relevance", test.relevance());
            detail.put("rationale", test.rationale());
            detail.put("retrieved", sources);
            detail.put("missingField", missingField);
            detail.put("rejectedReasons", rejectedReasons);
            detail.put("fallbacks", assessment == null ? List.of() : assessment.fallbacks());
            detail.put("citationCount", citations.size());
            detail.put("unsupportedCitations", citations.stream()
                    .filter(c -> !FieldEvidenceGrounder.supports(test.query(), test.scope(), c)).count());
            detail.put("versions", citations.stream().map(c -> c.sourceId() + ":" + c.versionNo()).toList());
            detail.put("latencyMs", latency);
            detail.put("scores", score);
            details.add(detail);
        }
        latencies.sort(Comparator.naturalOrder());
        double recall = answerable.stream().mapToDouble(Scores::recall).average().orElse(0);
        double mrr = answerable.stream().mapToDouble(Scores::mrr).average().orElse(0);
        double ndcg = answerable.stream().mapToDouble(Scores::ndcg).average().orElse(0);
        double p50 = latencies.isEmpty() ? 0 : latencies.get((int) Math.ceil(latencies.size() * 0.50) - 1);
        double p95 = latencies.isEmpty() ? 0 : latencies.get((int) Math.ceil(latencies.size() * 0.95) - 1);
        double meanLatency = latencies.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double falsePositiveRate = noAnswer == 0 ? 0 : falsePositives / (double) noAnswer;
        double citationSupportRate = totalCitations == 0 ? 1.0 : supportedCitations / (double) totalCitations;
        var report = new LinkedHashMap<String, Object>();
        report.put("dataset", datasetName);
        report.put("split", split);
        report.put("model", rag.embeddingModel());
        report.put("k", limit);
        report.put("answerableCases", answerable.size());
        report.put("positiveExactHits", positiveHits);
        report.put("noAnswerCases", noAnswer);
        report.put("noAnswerFalsePositives", falsePositives);
        report.put("recall", recall);
        report.put("mrr", mrr);
        report.put("ndcg", ndcg);
        report.put("p50LatencyMs", p50);
        report.put("p95LatencyMs", p95);
        report.put("meanLatencyMs", meanLatency);
        report.put("noAnswerFalsePositiveRate", falsePositiveRate);
        report.put("totalCitations", totalCitations);
        report.put("supportedCitations", supportedCitations);
        report.put("citationSupportRate", citationSupportRate);
        report.put("scopeViolations", scopeViolations);
        report.put("versionViolations", versionViolations);
        var configMap = new LinkedHashMap<String, Object>();
        configMap.put("candidateMultiplier", 4);
        configMap.put("sourceDeduplication", "sourceId within requested PUBLIC scope");
        configMap.put("fusion", "RRF-60");
        configMap.put("semanticSimilarity", rag.minimumSimilarity() > 0 ? rag.minimumSimilarity() : 0.45);
        configMap.put("semanticAdmissionRequired", rag.minimumSimilarity() > 0);
        configMap.put("fieldGroundingEnabled", rag.fieldGroundingEnabled());
        configMap.put("minFallbackCoverage", rag.minFallbackCoverage());
        configMap.put("minLexicalScore", rag.minLexicalScore());
        configMap.put("dimensions", EmbeddingClient.DIMENSIONS);
        report.put("configuration", configMap);
        report.put("index", rag.indexStatus());
        report.put("thresholdStatus", "PROVISIONAL_PRE_EXPERIMENT_NOT_BASELINE_CALIBRATED");
        report.put("thresholds", Map.of("recallMin", 0.80, "mrrMin", 0.70, "ndcgMin", 0.75,
                "p95LatencyMsMax", 2000, "noAnswerFalsePositiveRateMax", 0.20, "scopeViolationsMax", 0, "versionViolationsMax", 0));
        report.put("passesProvisionalThresholds", recall >= 0.80 && mrr >= 0.70 && ndcg >= 0.75 && p95 <= 2000
                && falsePositiveRate <= 0.20 && scopeViolations == 0 && versionViolations == 0);
        report.put("limitations", "基于合成并标注的问题集；未连接付费远程LLM与本地Ollama时仅代表离线BM25+字段证据门禁与本地受控编排结果。");
        report.put("details", details);
        return report;
    }

    static Scores score(List<String> retrieved, Map<String, Integer> relevance, int k) {
        int found = 0;
        double mrr = 0;
        double dcg = 0;
        var unique = retrieved.stream().distinct().limit(k).toList();
        for (int i = 0; i < unique.size(); i++) {
            int grade = relevance.getOrDefault(unique.get(i), 0);
            if (grade == 0) continue;
            found++;
            if (mrr == 0) mrr = 1.0 / (i + 1);
            dcg += gain(grade, i);
        }
        var ideal = relevance.values().stream().sorted(java.util.Comparator.reverseOrder()).limit(k).toList();
        double max = 0;
        for (int i = 0; i < ideal.size(); i++) max += gain(ideal.get(i), i);
        double recall = relevance.isEmpty() ? 0 : found / (double) relevance.size();
        return new Scores(recall, mrr, max == 0 ? 0 : dcg / max);
    }

    private static double gain(int grade, int rank) {
        return (Math.pow(2, grade) - 1) / (Math.log(rank + 2) / Math.log(2));
    }

    record Judgment(String id, String split, String category, String scope, String query, Map<String, Integer> relevance,
                    Map<String, String> expectedVersions, String rationale,
                    String expectedAction, String requiredField, List<String> expectedTerms,
                    List<String> forbiddenTerms, String annotationProvenance) {}
    record Scores(double recall, double mrr, double ndcg) {}
}
