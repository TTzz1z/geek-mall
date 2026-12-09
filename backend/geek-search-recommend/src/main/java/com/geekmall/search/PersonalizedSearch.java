package com.geekmall.search;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
class PersonalizedSearch {
    private static final int WINDOW = 40;
    private static final int MAX_INDEX_RESULTS = 10_000;
    private static final List<String> SEARCH_FIELDS = List.of("title", "subtitle", "brandName", "categoryName", "shopName");

    private final SearchService ordinary;
    private final ElasticsearchGateway es;
    private final PersonalizedCatalog catalog;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;

    PersonalizedSearch(SearchService ordinary, ElasticsearchGateway es, PersonalizedCatalog catalog,
                       JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager manager) {
        this.ordinary = ordinary;
        this.es = es;
        this.catalog = catalog;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.transaction = new TransactionTemplate(manager);
    }

    Map<String, Object> search(Request request, AuthPrincipal principal) {
        int page = request.page() == null ? 1 : request.page();
        if (request.querySessionToken() != null) return next(request, principal.userId(), page);
        int size = request.pageSize() == null ? 20 : request.pageSize();
        if (request.sort() != null && !"comprehensive".equals(request.sort())) {
            return ordinary.search(request.keyword(), request.categoryId(), request.brandIds(), request.shopId(),
                    request.priceMin(), request.priceMax(), request.sort(), page, size, principal);
        }
        Criteria criteria = new Criteria(request.keyword(), request.categoryId(), request.brandIds(), request.shopId(),
                request.priceMin(), request.priceMax());
        if (page != 1 || size < 1 || size > 100) throw invalid();
        long userId = principal.userId();
        var selection = transaction.execute(status -> selectPreferences(userId, request.preferredCategoryIds()));

        var root = es.search(criteria.parameters(MAX_INDEX_RESULTS, null));
        if (root.path("hits").path("total").path("value").asLong() > MAX_INDEX_RESULTS
                || "gte".equals(root.path("hits").path("total").path("relation").asText())) {
            throw new BusinessException("SR40012", "Narrow the query to create a ranking session");
        }
        var indexed = sources(root);
        var live = catalog.eligible(new ArrayList<>(indexed.keySet()), criteria);
        List<Long> eligible = indexed.keySet().stream().filter(id -> live.containsKey(id)
                && currentText(criteria, indexed.get(id), live.get(id))).toList();
        List<Long> ordered = rerank(eligible, live, Set.copyOf(selection.categories()));
        var session = new Session(UUID.randomUUID().toString(), criteria, ordered, root.path("aggregations"), size,
                Instant.now().plusSeconds(300));
        transaction.executeWithoutResult(status -> {
            if (selectPreferences(userId, null).revision() != selection.revision()) throw expired();
            jdbc.update("""
                    INSERT INTO search_ranking_session(token,user_id,preference_revision,criteria,ordered_ids,facets,page_size,expires_at)
                    VALUES(?,?,?,?,?,?,?,?)
                    """, session.token(), userId, selection.revision(), json(criteria), json(ordered),
                    json(session.facets()), size, Timestamp.from(session.expiresAt()));
        });
        return validatePage(userId, session, 1);
    }

    static List<Long> rerank(List<Long> ids, Map<Long, JsonNode> products, Set<Long> categories) {
        List<Long> ordered = new ArrayList<>(ids);
        int limit = Math.min(WINDOW, ids.size());
        var ranks = new java.util.HashMap<Long, Integer>();
        for (int rank = 0; rank < limit; rank++) ranks.put(ids.get(rank), rank);
        ordered.subList(0, limit).sort(Comparator.comparing((Long id) ->
                        !categories.contains(products.get(id).path("categoryId").asLong()))
                .thenComparingInt(ranks::get).thenComparingLong(Long::longValue));
        return ordered;
    }

    private Map<String, Object> next(Request request, long userId, int page) {
        String token = request.querySessionToken();
        if (token.length() != 36 || page < 1 || request.hasQuery()) throw invalid();
        return validatePage(userId, session(userId, token), page);
    }

    private Map<String, Object> validatePage(long userId, Session session, int page) {
        String token = session.token();
        List<Long> ids = session.page(page);
        Map<Long, JsonNode> live = catalog.eligible(ids, session.criteria());
        if (!ids.isEmpty()) {
            var indexed = sources(es.search(session.criteria().parameters(ids.size(), ids)));
            if (ids.stream().anyMatch(id -> !live.containsKey(id) || !indexed.containsKey(id)
                    || !currentText(session.criteria(), indexed.get(id), live.get(id)))) {
                jdbc.update("DELETE FROM search_ranking_session WHERE token=? AND user_id=?", token, userId);
                throw expired();
            }
        }
        session(userId, token);
        return render(session, page, live);
    }

    private static boolean currentText(Criteria criteria, JsonNode indexed, JsonNode live) {
        return criteria.keyword().isBlank() || SEARCH_FIELDS.stream()
                .allMatch(field -> Objects.equals(indexed.path(field).asText(""), live.path(field).asText("")));
    }

    private static Map<Long, JsonNode> sources(JsonNode root) {
        if (root.path("timed_out").asBoolean() || root.path("_shards").path("failed").asInt() > 0) {
            throw new BusinessException("SR50311", "Incomplete search response");
        }
        var sources = new LinkedHashMap<Long, JsonNode>();
        for (var hit : root.path("hits").path("hits")) {
            JsonNode source = hit.path("_source");
            sources.put(source.path("id").asLong(), source);
        }
        return sources;
    }

    private Map<String, Object> render(Session session, int page, Map<Long, JsonNode> live) {
        return Map.of("items", session.page(page).stream().map(live::get).toList(), "page", page,
                "pageSize", session.pageSize(), "total", session.ids().size(), "facets", session.facets(),
                "hasNext", (long) page * session.pageSize() < session.ids().size(),
                "querySessionToken", session.token(), "expiresAt", session.expiresAt());
    }

    private Session session(long userId, String token) {
        var rows = jdbc.query("""
                SELECT s.* FROM search_ranking_session s JOIN search_personalization p ON p.user_id=s.user_id
                  AND p.revision=s.preference_revision
                WHERE s.token=? AND s.user_id=? AND s.expires_at>CURRENT_TIMESTAMP(6)
                """, (rs, n) -> new Session(token, decode(rs.getString("criteria"), new TypeReference<Criteria>() {}),
                decode(rs.getString("ordered_ids"), new TypeReference<List<Long>>() {}),
                decode(rs.getString("facets"), new TypeReference<JsonNode>() {}), rs.getInt("page_size"),
                rs.getTimestamp("expires_at").toInstant()), token, userId);
        if (rows.isEmpty()) throw expired();
        return rows.getFirst();
    }

    private Selection selectPreferences(long userId, List<Long> requested) {
        if (requested != null && (requested.size() > 40 || requested.stream().anyMatch(id -> id == null || id <= 0))) {
            throw invalid();
        }
        jdbc.update("""
                INSERT INTO search_personalization(user_id,preferred_categories,revision) VALUES(?,'[]',0)
                ON DUPLICATE KEY UPDATE user_id=user_id
                """, userId);
        var row = jdbc.queryForMap("""
                SELECT preferred_categories,revision FROM search_personalization WHERE user_id=? FOR UPDATE
                """, userId);
        long revision = ((Number) row.get("revision")).longValue();
        List<Long> categories = decode(row.get("preferred_categories").toString(), new TypeReference<>() {});
        if (requested == null) return new Selection(revision, categories);
        var selected = requested.stream().distinct().sorted().toList();
        if (selected.equals(categories)) return new Selection(revision, categories);
        return replace(userId, revision, selected);
    }

    void clear(long userId) {
        transaction.executeWithoutResult(status -> replace(userId, selectPreferences(userId, null).revision(), List.of()));
    }

    private Selection replace(long userId, long revision, List<Long> categories) {
        jdbc.update("UPDATE search_personalization SET preferred_categories=?,revision=? WHERE user_id=?",
                json(categories), revision + 1, userId);
        jdbc.update("DELETE FROM search_ranking_session WHERE user_id=?", userId);
        return new Selection(revision + 1, categories);
    }

    @Scheduled(fixedDelay = 60_000)
    void expireSessions() {
        jdbc.update("DELETE FROM search_ranking_session WHERE expires_at<=CURRENT_TIMESTAMP(6)");
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T decode(String value, TypeReference<T> type) {
        try {
            return mapper.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static BusinessException expired() {
        return new BusinessException("SR40911", "Ranking session expired. Start a new search");
    }

    private static BusinessException invalid() {
        return new BusinessException("SR40011", "Invalid personalized search request");
    }

    record Request(String keyword, Long categoryId, List<Long> brandIds, Long shopId, Double priceMin, Double priceMax,
                   String sort, Integer page, Integer pageSize, List<Long> preferredCategoryIds, String querySessionToken) {
        boolean hasQuery() {
            return keyword != null || categoryId != null || brandIds != null || shopId != null || priceMin != null
                    || priceMax != null || sort != null || pageSize != null || preferredCategoryIds != null;
        }
    }

    record Criteria(String keyword, Long categoryId, List<Long> brandIds, Long shopId, Double priceMin, Double priceMax) {
        Criteria {
            keyword = keyword == null ? "" : keyword.strip();
            if (keyword.length() > 250 || (brandIds != null && (brandIds.size() > 100 || brandIds.stream().anyMatch(Objects::isNull)))
                    || invalidPrice(priceMin) || invalidPrice(priceMax)
                    || (priceMin != null && priceMax != null && priceMin > priceMax)) throw invalid();
            brandIds = brandIds == null ? List.of() : List.copyOf(brandIds);
        }

        private static boolean invalidPrice(Double price) {
            return price != null && (!Double.isFinite(price) || price < 0);
        }

        Map<String, Object> parameters(int size, List<Long> ids) {
            var result = new LinkedHashMap<String, Object>();
            result.put("keyword", keyword);
            result.put("categoryId", categoryId);
            result.put("brandIds", brandIds);
            result.put("shopId", shopId);
            result.put("priceMin", priceMin);
            result.put("priceMax", priceMax);
            result.put("pageSize", size);
            result.put("personalizedIds", ids);
            result.put("trackTotal", true);
            return result;
        }

        boolean matches(JsonNode product) {
            return (categoryId == null || categoryId == product.path("categoryId").asLong())
                    && (brandIds.isEmpty() || brandIds.contains(product.path("brandId").asLong()))
                    && (shopId == null || shopId == product.path("shopId").asLong())
                    && matchesPrice(product.path("minPrice"));
        }

        boolean matchesPrice(JsonNode price) {
            if (!price.isNumber()) return false;
            var value = price.decimalValue();
            return (priceMin == null || value.compareTo(BigDecimal.valueOf(priceMin)) >= 0)
                    && (priceMax == null || value.compareTo(BigDecimal.valueOf(priceMax)) <= 0);
        }
    }

    private record Selection(long revision, List<Long> categories) {}

    private record Session(String token, Criteria criteria, List<Long> ids, JsonNode facets, int pageSize, Instant expiresAt) {
        List<Long> page(int page) {
            int offset = (int) Math.min((long) (page - 1) * pageSize, ids.size());
            return ids.subList(offset, Math.min(offset + pageSize, ids.size()));
        }
    }
}
