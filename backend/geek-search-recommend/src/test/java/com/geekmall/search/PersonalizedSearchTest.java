package com.geekmall.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.util.*;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PersonalizedSearchTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AuthPrincipal USER = new AuthPrincipal(9, "fixture", "USER", null, null, Set.of("USER"), Set.of());
    private final SearchService ordinary = mock(SearchService.class);
    private final ElasticsearchGateway es = mock(ElasticsearchGateway.class);
    private final PersonalizedCatalog catalog = mock(PersonalizedCatalog.class);
    private final Map<Long, JsonNode> products = new LinkedHashMap<>();
    private final Set<Long> outOfStock = new HashSet<>();
    private PersonalizedSearch search;

    @BeforeEach
    void setup() {
        var datasource = new JdbcDataSource();
        datasource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(datasource);
        jdbc.execute("""
                CREATE TABLE search_personalization (
                  user_id BIGINT PRIMARY KEY, preferred_categories VARCHAR(500), revision BIGINT);
                CREATE TABLE search_ranking_session (
                  token CHAR(36) PRIMARY KEY, user_id BIGINT, preference_revision BIGINT, criteria VARCHAR(2000),
                  ordered_ids VARCHAR(2000), facets VARCHAR(2000), page_size INT, expires_at TIMESTAMP(6));
                """);
        for (long id = 1; id <= 44; id++) {
            products.put(id, JSON.valueToTree(Map.of("id", id, "categoryId", id == 35 || id == 43 ? 2 : 1,
                    "minPrice", id == 44 ? 200 : 100, "title", "fixture")));
        }
        when(es.search(anyMap())).thenAnswer(call -> {
            Map<String, Object> query = call.getArgument(0);
            var ids = query.get("personalizedIds") instanceof List<?> selected ? selected : products.keySet();
            List<?> hits = ids.stream().map(id -> Map.of("_source", products.get(id))).toList();
            return JSON.valueToTree(Map.of("hits", Map.of("hits", hits, "total", Map.of("value", hits.size(), "relation", "eq")),
                    "aggregations", Map.of()));
        });
        when(catalog.eligible(anyList(), any())).thenAnswer(call -> {
            List<Long> ids = call.getArgument(0);
            PersonalizedSearch.Criteria criteria = call.getArgument(1);
            var live = new HashMap<Long, JsonNode>();
            ids.stream().filter(id -> !outOfStock.contains(id) && criteria.matches(products.get(id)))
                    .forEach(id -> live.put(id, products.get(id)));
            return live;
        });
        search = new PersonalizedSearch(ordinary, es, catalog, jdbc, JSON, new DataSourceTransactionManager(datasource));
    }

    @Test
    void reranksOnlyFirstFortyAndPreservesFilteredPagination() {
        var first = search.search(start(150.0, "comprehensive"), USER);
        String token = (String) first.get("querySessionToken");
        List<Long> ids = new ArrayList<>(ids(first));
        for (int page = 2; page <= 4; page++) ids.addAll(ids(search.search(page(token, page), USER)));
        var expected = new ArrayList<>(LongStream.rangeClosed(1, 43).boxed().toList());
        expected.remove(35L);
        expected.addFirst(35L);
        assertThat(ids).containsExactlyElementsOf(expected).doesNotHaveDuplicates();
        assertThat(first).containsEntry("total", 43);
    }

    @Test
    void staleStockAndResetInvalidateTokensWithoutShiftingPages() {
        var token = (String) search.search(start(null, null), USER).get("querySessionToken");
        outOfStock.add(20L);
        assertExpired(token);
        var next = (String) search.search(start(null, null), USER).get("querySessionToken");
        var foreign = new AuthPrincipal(10, "other", "USER", null, null, Set.of("USER"), Set.of());
        assertThatThrownBy(() -> search.search(page(next, 2), foreign)).isInstanceOf(BusinessException.class);
        search.clear(USER.userId());
        assertExpired(next);
        var afterReset = search.search(new PersonalizedSearch.Request(null, null, null, null,
                null, null, null, 1, 11, null, null), USER);
        assertThat(ids(afterReset)).startsWith(1L);
    }

    @Test
    void explicitSortUsesOrdinarySearchWithoutRankingSession() {
        when(ordinary.search(null, null, null, null, null, null, "priceAsc", 1, 11, USER))
                .thenReturn(Map.of("items", List.of()));
        assertThat(search.search(start(null, "priceAsc"), USER)).containsOnlyKeys("items");
        verifyNoInteractions(es, catalog);
    }

    private void assertExpired(String token) {
        assertThatThrownBy(() -> search.search(page(token, 2), USER))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.code()).isEqualTo("SR40911"));
    }

    private static List<Long> ids(Map<String, Object> response) {
        return ((List<?>) response.get("items")).stream().map(item -> ((JsonNode) item).path("id").asLong()).toList();
    }

    private static PersonalizedSearch.Request start(Double max, String sort) {
        return new PersonalizedSearch.Request(null, null, null, null, null, max, sort, 1, 11, List.of(2L), null);
    }

    private static PersonalizedSearch.Request page(String token, int page) {
        return new PersonalizedSearch.Request(null, null, null, null, null, null, null, page, null, null, token);
    }
}
