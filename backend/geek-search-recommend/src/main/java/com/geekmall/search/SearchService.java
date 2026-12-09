package com.geekmall.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import com.geekmall.common.security.AuthPrincipal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

@Service
class SearchService {
    private static final Logger log = LoggerFactory.getLogger(SearchService.class);
    private final ElasticsearchGateway es;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RabbitTemplate rabbit;
    private final String productUrl;
    private final String internalKey;
    private final HttpClient http = HttpClient.newHttpClient();
    private final ReentrantLock reindexLock = new ReentrantLock();
    private volatile RebuildTracker activeRebuild;

    SearchService(
            ElasticsearchGateway es,
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            RabbitTemplate rabbit,
            @Value("${geek.product-service-url}") String productUrl,
            @Value("${geek.internal-key}") String internalKey) {
        this.es = es;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.rabbit = rabbit;
        this.productUrl = productUrl;
        this.internalKey = internalKey;
    }

    Map<String, Object> search(
            String keyword, Long categoryId, List<Long> brandIds, Long shopId,
            Double priceMin, Double priceMax, String sort, int page, int pageSize, AuthPrincipal principal) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("keyword", keyword == null ? "" : keyword);
        params.put("categoryId", categoryId);
        params.put("brandIds", brandIds == null ? List.of() : brandIds);
        params.put("shopId", shopId);
        params.put("priceMin", priceMin);
        params.put("priceMax", priceMax);
        params.put("sort", sort);
        params.put("page", Math.max(1, page));
        params.put("pageSize", Math.min(100, Math.max(1, pageSize)));
        JsonNode root = es.search(params);
        List<JsonNode> items = new ArrayList<>();
        for (JsonNode hit : root.path("hits").path("hits")) {
            items.add(hit.path("_source"));
        }
        long total = root.path("hits").path("total").path("value").asLong();
        if (principal != null && keyword != null && !keyword.isBlank()) {
            jdbc.update(
                    "INSERT INTO search_history(id,user_id,keyword,searched_at) VALUES(?,?,?,CURRENT_TIMESTAMP)",
                    DistributedId.next(), principal.userId(), keyword);
        }
        return Map.of(
                "items", items,
                "page", params.get("page"),
                "pageSize", params.get("pageSize"),
                "total", total,
                "hasNext", ((int) params.get("page")) * ((int) params.get("pageSize")) < total,
                "facets", root.path("aggregations"));
    }

    List<String> suggest(String keyword) {
        return es.suggest(keyword);
    }

    List<Map<String, Object>> hot() {
        return jdbc.queryForList(
                "SELECT keyword,score FROM search_hot_word WHERE status='ENABLED' "
                        + "AND (start_at IS NULL OR start_at<=CURRENT_TIMESTAMP) "
                        + "AND (end_at IS NULL OR end_at>=CURRENT_TIMESTAMP) ORDER BY score DESC LIMIT 20");
    }

    @RabbitListener(queues = SearchRabbitConfiguration.Q)
    @Transactional
    void consume(String body) {
        try {
            JsonNode event = mapper.readTree(body);
            String eventId = event.path("eventId").asText();
            try {
                jdbc.update(
                        "INSERT INTO event_consume_log(consumer_group,event_id,processed_at,result) "
                                + "VALUES('search-product-index',?,CURRENT_TIMESTAMP,'PROCESSING')",
                        eventId);
            } catch (DuplicateKeyException duplicate) {
                log.info("search.index.event_duplicate eventId={} requestId={}", eventId, MDC.get("request_id"));
                return;
            }
            String type = event.path("eventType").asText();
            String id = event.path("aggregateId").asText();
            JsonNode payload = event.path("payload");
            RebuildTracker tracker = this.activeRebuild;
            String action = "ignored";
            if (type.endsWith("on-sale.v1") && isIndexableDocument(payload)) {
                es.index(id, payload);
                if (tracker != null) tracker.recordOnSale(id, payload);
                action = "indexed";
            } else if (type.endsWith("off-sale.v1") || type.endsWith("on-sale.v1")) {
                es.delete(id);
                if (tracker != null) tracker.recordOffSale(id);
                action = "deleted";
            }
            jdbc.update(
                    "UPDATE event_consume_log SET result='SUCCESS',processed_at=CURRENT_TIMESTAMP "
                            + "WHERE consumer_group='search-product-index' AND event_id=?",
                    eventId);
            log.info("search.index.event_processed eventId={} eventType={} aggregateId={} action={} requestId={}",
                    eventId, type, id, action, MDC.get("request_id"));
        } catch (Exception ex) {
            log.warn("search.index.event_failed requestId={} error={}",
                    MDC.get("request_id"), ex.getClass().getSimpleName());
            throw new AmqpRejectAndDontRequeueException("商品索引事件处理失败", ex);
        }
    }

    int replayDeadLetters() {
        int n = 0;
        for (int i = 0; i < 100; i++) {
            var msg = rabbit.receive(SearchRabbitConfiguration.DLQ);
            if (msg == null) break;
            try {
                String body = new String(msg.getBody(), StandardCharsets.UTF_8);
                String type = mapper.readTree(body).path("eventType").asText();
                rabbit.convertAndSend(SearchRabbitConfiguration.EX, type, body);
                n++;
            } catch (Exception e) {
                throw new BusinessException("SR50003", "死信消息格式无效");
            }
        }
        return n;
    }

    @Scheduled(initialDelayString = "${geek.search.bootstrap-delay:8000}", fixedDelayString = "${geek.search.reconcile-interval:300000}")
    void scheduledReconcile() {
        try {
            reindex();
        } catch (Exception ignored) {
        }
    }

    Map<String, Object> reindex() {
        reindexLock.lock();
        long logId = DistributedId.next();
        jdbc.update("INSERT INTO search_reconcile_log(id,started_at,status) VALUES(?,CURRENT_TIMESTAMP,'RUNNING')", logId);
        String stagingIndex = null;
        RebuildTracker tracker = new RebuildTracker();
        this.activeRebuild = tracker;
        try {
            es.ensureIndex();
            Set<String> beforeIndexIds = es.listDocumentIds();
            Map<String, JsonNode> initialDocs = fetchSourceDocuments();

            stagingIndex = es.createStagingIndex();
            for (Map.Entry<String, JsonNode> entry : initialDocs.entrySet()) {
                String id = entry.getKey();
                TrackedMutation mutation = tracker.latest(id);
                if (mutation != null && !mutation.onSale()) {
                    continue;
                }
                JsonNode doc = (mutation != null && mutation.payload() != null) ? mutation.payload() : entry.getValue();
                es.indexTo(stagingIndex, id, doc);
            }

            // Re-verify source catalog & mid-rebuild events before atomic alias cutover.
            Map<String, JsonNode> finalDocs = reconcileMidRebuild(stagingIndex, tracker);
            Set<String> finalSourceIds = finalDocs.keySet();

            Set<String> missingIds = new LinkedHashSet<>(finalSourceIds);
            missingIds.removeAll(beforeIndexIds);
            Set<String> staleIds = new LinkedHashSet<>(beforeIndexIds);
            staleIds.removeAll(finalSourceIds);

            int sourceCount = finalSourceIds.size();
            int missingCount = missingIds.size();
            int staleCount = staleIds.size();
            int deletedStaleCount = staleCount;
            int mismatchCount = missingCount + staleCount;
            int indexedCount = sourceCount;

            es.activateStagingIndex(stagingIndex);
            stagingIndex = null;

            long indexCount = es.count();
            jdbc.update(
                    "UPDATE search_reconcile_log SET finished_at=CURRENT_TIMESTAMP,"
                            + "source_count=?,indexed_count=?,deleted_stale_count=?,missing_count=?,"
                            + "stale_count=?,mismatch_count=?,index_count=?,status='SUCCESS' WHERE id=?",
                    sourceCount, indexedCount, deletedStaleCount, missingCount, staleCount, mismatchCount, indexCount, logId);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("sourceCount", sourceCount);
            result.put("indexedCount", indexedCount);
            result.put("deletedStaleCount", deletedStaleCount);
            result.put("missingCount", missingCount);
            result.put("staleCount", staleCount);
            result.put("mismatchCount", mismatchCount);
            result.put("indexCount", indexCount);
            log.info("search.index.reconciled reconcileLogId={} sourceCount={} indexedCount={} missingCount={} staleCount={} mismatchCount={} indexCount={} requestId={}",
                    logId, sourceCount, indexedCount, missingCount, staleCount, mismatchCount, indexCount, MDC.get("request_id"));
            return result;
        } catch (Exception e) {
            es.deleteIndexQuietly(stagingIndex);
            String msg = String.valueOf(e.getMessage());
            jdbc.update(
                    "UPDATE search_reconcile_log SET finished_at=CURRENT_TIMESTAMP,status='FAILED',error_message=? WHERE id=?",
                    msg.substring(0, Math.min(490, msg.length())), logId);
            log.warn("search.index.reconcile_failed reconcileLogId={} requestId={} error={}",
                    logId, MDC.get("request_id"), e.getClass().getSimpleName());
            throw new BusinessException("SR50302", "索引补偿失败：" + e.getMessage());
        } finally {
            this.activeRebuild = null;
            reindexLock.unlock();
        }
    }

    private Map<String, JsonNode> reconcileMidRebuild(String stagingIndex, RebuildTracker tracker) throws Exception {
        Map<String, JsonNode> verifiedDocs = new LinkedHashMap<>(fetchSourceDocuments());
        for (Map.Entry<String, TrackedMutation> entry : tracker.snapshot().entrySet()) {
            String id = entry.getKey();
            TrackedMutation mutation = entry.getValue();
            if (!mutation.onSale()) {
                verifiedDocs.remove(id);
            } else if (mutation.payload() != null && isIndexableDocument(mutation.payload())) {
                verifiedDocs.put(id, mutation.payload());
            }
        }
        Set<String> stagedIds = es.listDocumentIds(stagingIndex);
        for (String stagedId : stagedIds) {
            if (!verifiedDocs.containsKey(stagedId)) {
                es.deleteFrom(stagingIndex, stagedId);
            }
        }
        for (Map.Entry<String, JsonNode> entry : verifiedDocs.entrySet()) {
            if (!stagedIds.contains(entry.getKey())) {
                es.indexTo(stagingIndex, entry.getKey(), entry.getValue());
            }
        }
        return verifiedDocs;
    }

    private Map<String, JsonNode> fetchSourceDocuments() throws Exception {
        var request = HttpRequest.newBuilder(URI.create(productUrl + "/api/v1/products/internal/search-documents"))
                .header("X-Internal-Key", internalKey)
                .GET()
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("product service HTTP " + response.statusCode());
        }
        JsonNode envelope = mapper.readTree(response.body());
        JsonNode data = envelope.path("data");
        Map<String, JsonNode> docs = new LinkedHashMap<>();
        for (JsonNode d : data) {
            if (!isIndexableDocument(d)) continue;
            String id = d.path("id").asText();
            if (!id.isBlank()) {
                docs.put(id, d);
            }
        }
        return docs;
    }

    private static boolean isIndexableDocument(JsonNode doc) {
        if (doc == null || doc.isMissingNode() || doc.isNull()) return false;
        String saleStatus = doc.path("saleStatus").asText("");
        if (!saleStatus.isEmpty() && !"ON_SALE".equals(saleStatus)) return false;
        String auditStatus = doc.path("auditStatus").asText("");
        return auditStatus.isEmpty() || "APPROVED".equals(auditStatus);
    }

    List<Map<String, Object>> reconcileLogs() {
        return jdbc.queryForList(
                "SELECT id,started_at AS startedAt,finished_at AS finishedAt,"
                        + "source_count AS sourceCount,indexed_count AS indexedCount,"
                        + "deleted_stale_count AS deletedStaleCount,missing_count AS missingCount,"
                        + "stale_count AS staleCount,mismatch_count AS mismatchCount,"
                        + "index_count AS indexCount,status,error_message AS errorMessage "
                        + "FROM search_reconcile_log ORDER BY started_at DESC LIMIT 50");
    }

    private record TrackedMutation(long seq, boolean onSale, JsonNode payload) {}

    private static final class RebuildTracker {
        private final AtomicLong seq = new AtomicLong();
        private final ConcurrentHashMap<String, TrackedMutation> mutations = new ConcurrentHashMap<>();

        void recordOffSale(String id) {
            mutations.compute(id, (k, prev) -> new TrackedMutation(seq.incrementAndGet(), false, null));
        }

        void recordOnSale(String id, JsonNode payload) {
            mutations.compute(id, (k, prev) -> new TrackedMutation(seq.incrementAndGet(), true, payload));
        }

        TrackedMutation latest(String id) {
            return mutations.get(id);
        }

        Map<String, TrackedMutation> snapshot() {
            return new LinkedHashMap<>(mutations);
        }
    }
}
