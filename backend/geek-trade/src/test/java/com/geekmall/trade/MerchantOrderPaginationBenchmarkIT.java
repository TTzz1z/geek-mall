package com.geekmall.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.geekmall.common.security.TenantContext;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Batch 08 reproducible MySQL 8.4 benchmark & invariant verification on a fixed
 * 2-merchant, 10,000-sub-order dataset (5,000 sub-orders per merchant, ~20,000 items).
 *
 * Verifies:
 *  - EXPLAIN index usage on count, paginated sub-order list, and batch IN(...) item queries
 *  - Strict fixed SQL query upper bound (<= 3 per page) vs legacy unbounded N+1 (5,001 SQL/req)
 *  - Zero cross-merchant leakage and zero duplicates/gaps across full page traversal
 *  - Warmup, concurrency, sample count, error rate, p50/p95 latency, and HikariCP pool wait before vs after
 */
@Testcontainers
class MerchantOrderPaginationBenchmarkIT {
    private static final long MERCHANT_A = 2001L;
    private static final long MERCHANT_B = 2002L;
    private static final int SUB_ORDERS_PER_MERCHANT = 5_000;
    private static final int TOTAL_SUB_ORDERS = SUB_ORDERS_PER_MERCHANT * 2;
    private static final int POOL_SIZE = 16;

    @Container
    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("geek_trade_bench")
            .withUsername("bench")
            .withPassword("bench");

    private static HikariDataSource hikari;
    private static JdbcTemplate rawJdbc;
    private static final ThreadLocal<AtomicInteger> SQL_COUNTER = new ThreadLocal<>();
    private static final ThreadLocal<List<Double>> POOL_WAIT_MS = new ThreadLocal<>();
    private static MerchantOrderService service;

    @BeforeAll
    static void initDataset() throws Exception {
        String migrationDir = Path.of("src", "main", "resources", "db", "migration")
                .toAbsolutePath().normalize().toString();
        Flyway flyway = Flyway.configure()
                .locations("filesystem:" + migrationDir)
                .dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                .load();
        flyway.migrate();

        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(mysql.getJdbcUrl() + "?rewriteBatchedStatements=true&useSSL=false&allowPublicKeyRetrieval=true");
        cfg.setUsername(mysql.getUsername());
        cfg.setPassword(mysql.getPassword());
        cfg.setMaximumPoolSize(POOL_SIZE);
        cfg.setMinimumIdle(POOL_SIZE);
        cfg.setPoolName("trade-bench-pool");
        hikari = new HikariDataSource(cfg);
        rawJdbc = new JdbcTemplate(hikari);

        seedFixed10kDataset(hikari);
        rawJdbc.execute("ANALYZE TABLE trade_order, trade_sub_order, trade_order_item");

        DataSource instrumented = instrumentDataSource(hikari);
        service = new MerchantOrderService(new JdbcTemplate(instrumented));
    }

    @AfterAll
    static void closePool() {
        if (hikari != null) {
            hikari.close();
        }
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
        SQL_COUNTER.remove();
        POOL_WAIT_MS.remove();
    }

    @Test
    void verifiesExplainBatchBoundsFullTraversalIntegrityAndBeforeAfterBenchmark() throws Exception {
        // 1. Verify dataset scale
        Long totalSub = rawJdbc.queryForObject("SELECT COUNT(*) FROM trade_sub_order", Long.class);
        Long totalItems = rawJdbc.queryForObject("SELECT COUNT(*) FROM trade_order_item", Long.class);
        assertThat(totalSub).isEqualTo(TOTAL_SUB_ORDERS);
        assertThat(totalItems).isEqualTo(20_000L);

        // 2. Capture and assert EXPLAIN plans on all 3 paginated queries
        List<Map<String, Object>> explainCount = rawJdbc.queryForList(
                "EXPLAIN SELECT COUNT(*) FROM trade_sub_order WHERE merchant_id = ?", MERCHANT_A);
        List<Map<String, Object>> explainPage = rawJdbc.queryForList("""
                EXPLAIN SELECT s.id, o.order_no AS orderNo, s.sub_order_no AS subOrderNo,
                       s.merchant_id AS merchantId, s.shop_id AS shopId, s.shop_name AS shopName,
                       s.total_amount AS totalAmount, s.discount_amount AS discountAmount,
                       s.payable_amount AS payableAmount, s.status, s.remark,
                       o.inventory_status AS inventoryStatus, o.created_at AS createdAt,
                       o.paid_at AS paidAt, o.closed_at AS closedAt
                FROM trade_sub_order s
                JOIN trade_order o ON o.id = s.order_id
                WHERE s.merchant_id = ?
                ORDER BY o.created_at DESC, s.id DESC
                LIMIT 20 OFFSET 0
                """, MERCHANT_A);
        List<Map<String, Object>> explainItems = rawJdbc.queryForList("""
                EXPLAIN SELECT i.sub_order_id AS sub_order_id, i.id, i.spu_id AS spuId, i.sku_id AS skuId, i.title,
                       i.cover_url AS coverUrl, i.sku_snapshot AS skuSnapshot,
                       i.quantity, i.unit_price AS unitPrice,
                       i.discount_amount AS discountAmount, i.payable_amount AS payableAmount,
                       i.aftersale_qty AS aftersaleQty
                FROM trade_order_item i
                JOIN trade_sub_order owner ON owner.id = i.sub_order_id
                WHERE i.sub_order_id IN (1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20)
                  AND owner.merchant_id = ?
                ORDER BY i.sub_order_id, i.id
                """, MERCHANT_A);

        assertThat(explainCount).anySatisfy(row ->
                assertThat(String.valueOf(row.get("key"))).isEqualTo("idx_sub_order_merchant_created"));
        assertThat(explainPage).anySatisfy(row ->
                assertThat(String.valueOf(row.get("key"))).isEqualTo("idx_sub_order_merchant_created"));
        assertThat(explainPage).anySatisfy(row ->
                assertThat(String.valueOf(row.get("key"))).isEqualTo("PRIMARY"));
        assertThat(explainItems).anySatisfy(row ->
                assertThat(String.valueOf(row.get("key"))).isEqualTo("idx_order_item_sub_order"));

        // 3. Full traversal integrity across all 50 pages (pageSize=100) for Merchant A:
        //    zero duplicates, zero gaps, zero cross-merchant leakage, SQL count <= 3 per page.
        TenantContext.setMerchantId(MERCHANT_A);
        Set<String> seenMerchantA = new HashSet<>(SUB_ORDERS_PER_MERCHANT);
        int maxSqlPerPage = 0;
        int traversedPages = 0;
        long totalAttachedItems = 0L;
        Timestamp prevCreatedAt = null;
        String prevSubOrderNo = null;
        for (int p = 1; p <= 50; p++) {
            AtomicInteger counter = new AtomicInteger();
            SQL_COUNTER.set(counter);
            MerchantOrderService.MerchantOrderPage page = service.ordersPage(p, 100);
            int executed = counter.get();
            SQL_COUNTER.remove();
            maxSqlPerPage = Math.max(maxSqlPerPage, executed);
            assertThat(executed).as("SQL count on page " + p).isLessThanOrEqualTo(3);
            assertThat(page.total()).isEqualTo(SUB_ORDERS_PER_MERCHANT);
            assertThat(page.totalPages()).isEqualTo(50);
            assertThat(page.hasMore()).isEqualTo(p < 50);
            assertThat(page.items()).hasSize(100);
            traversedPages++;

            for (Map<String, Object> row : page.items()) {
                assertThat(((Number) row.get("merchantId")).longValue()).isEqualTo(MERCHANT_A);
                assertThat(row).doesNotContainKey("id");
                String subNo = String.valueOf(row.get("subOrderNo"));
                assertThat(seenMerchantA.add(subNo)).as("No duplicate subOrderNo " + subNo).isTrue();
                Timestamp createdAt = (Timestamp) row.get("createdAt");
                if (prevCreatedAt != null) {
                    assertThat(createdAt.compareTo(prevCreatedAt))
                            .as("Non-increasing createdAt at " + subNo + " after " + prevSubOrderNo)
                            .isLessThanOrEqualTo(0);
                }
                prevCreatedAt = createdAt;
                prevSubOrderNo = subNo;

                @SuppressWarnings("unchecked")
                List<Map<String, Object>> items = (List<Map<String, Object>>) row.get("items");
                assertThat(items).hasSize(2);
                totalAttachedItems += items.size();
            }
        }
        assertThat(traversedPages).isEqualTo(50);
        assertThat(seenMerchantA).hasSize(SUB_ORDERS_PER_MERCHANT);
        assertThat(totalAttachedItems).isEqualTo(SUB_ORDERS_PER_MERCHANT * 2L);

        // Cross-check Merchant B isolation
        TenantContext.setMerchantId(MERCHANT_B);
        AtomicInteger merchantBCounter = new AtomicInteger();
        SQL_COUNTER.set(merchantBCounter);
        MerchantOrderService.MerchantOrderPage merchantBPage1 = service.ordersPage(1, 20);
        assertThat(merchantBCounter.get()).isLessThanOrEqualTo(3);
        SQL_COUNTER.remove();
        assertThat(merchantBPage1.total()).isEqualTo(SUB_ORDERS_PER_MERCHANT);
        assertThat(merchantBPage1.items()).hasSize(20)
                .allSatisfy(row -> assertThat(((Number) row.get("merchantId")).longValue()).isEqualTo(MERCHANT_B));
        TenantContext.clear();

        // 4. Before (Legacy Unbounded N+1) vs After (Paginated Batch IN) Benchmark
        JdbcTemplate instrumentedJdbc = new JdbcTemplate(instrumentDataSource(hikari));
        BenchmarkResult beforeLegacyNPlusOne = runBenchmark(
                "before_legacy_unbounded_n_plus_1",
                /* warmupRuns */ 1,
                /* concurrency */ 4,
                /* samples */ 8,
                idx -> {
                    long merchantId = (idx % 2 == 0) ? MERCHANT_A : MERCHANT_B;
                    List<Map<String, Object>> rows = legacyUnboundedNPlusOne(instrumentedJdbc, merchantId);
                    assertThat(rows).hasSize(SUB_ORDERS_PER_MERCHANT);
                });

        BenchmarkResult afterPaged20 = runBenchmark(
                "after_paginated_batch_pageSize_20",
                /* warmupRuns */ 20,
                /* concurrency */ 8,
                /* samples */ 200,
                idx -> {
                    long merchantId = (idx % 2 == 0) ? MERCHANT_A : MERCHANT_B;
                    int targetPage = (idx % 50) + 1;
                    TenantContext.setMerchantId(merchantId);
                    try {
                        MerchantOrderService.MerchantOrderPage res = service.ordersPage(targetPage, 20);
                        assertThat(res.items()).hasSize(20);
                    } finally {
                        TenantContext.clear();
                    }
                });

        BenchmarkResult afterPaged100 = runBenchmark(
                "after_paginated_batch_pageSize_100",
                /* warmupRuns */ 16,
                /* concurrency */ 8,
                /* samples */ 120,
                idx -> {
                    long merchantId = (idx % 2 == 0) ? MERCHANT_A : MERCHANT_B;
                    int targetPage = (idx % 50) + 1;
                    TenantContext.setMerchantId(merchantId);
                    try {
                        MerchantOrderService.MerchantOrderPage res = service.ordersPage(targetPage, 100);
                        assertThat(res.items()).hasSize(100);
                    } finally {
                        TenantContext.clear();
                    }
                });

        assertThat(beforeLegacyNPlusOne.errorCount()).isZero();
        assertThat(beforeLegacyNPlusOne.maxSqlPerRequest()).isEqualTo(SUB_ORDERS_PER_MERCHANT + 1);
        assertThat(afterPaged20.errorCount()).isZero();
        assertThat(afterPaged20.maxSqlPerRequest()).isLessThanOrEqualTo(3);
        assertThat(afterPaged100.errorCount()).isZero();
        assertThat(afterPaged100.maxSqlPerRequest()).isLessThanOrEqualTo(3);
        assertThat(afterPaged20.p95Ms()).isLessThan(beforeLegacyNPlusOne.p50Ms());

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("dataset", Map.of(
                "merchants", 2,
                "subOrdersPerMerchant", SUB_ORDERS_PER_MERCHANT,
                "totalSubOrders", TOTAL_SUB_ORDERS,
                "totalOrderItems", totalItems,
                "hikariMaxPoolSize", POOL_SIZE,
                "mysqlVersion", rawJdbc.queryForObject("SELECT VERSION()", String.class)));
        report.put("fullTraversalIntegrity", Map.of(
                "merchantId", MERCHANT_A,
                "pagesTraversed", traversedPages,
                "uniqueSubOrders", seenMerchantA.size(),
                "duplicates", 0,
                "gaps", 0,
                "crossMerchantLeakage", 0,
                "maxSqlPerPage", maxSqlPerPage));
        report.put("explain", Map.of(
                "countQuery", explainCount,
                "pageQuery", explainPage,
                "batchItemsQuery", explainItems));
        report.put("benchmarks", List.of(beforeLegacyNPlusOne, afterPaged20, afterPaged100));

        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        String json = mapper.writeValueAsString(report);
        System.out.println("=== MERCHANT_ORDER_BENCHMARK_JSON_START ===");
        System.out.println(json);
        System.out.println("=== MERCHANT_ORDER_BENCHMARK_JSON_END ===");

        String tempDir = System.getenv("ACCEPTANCE_TEMP_DIR");
        if (tempDir != null && !tempDir.isBlank()) {
            Path outDir = Path.of(tempDir).getParent().resolve("batch-08");
            Files.createDirectories(outDir);
            Files.writeString(outDir.resolve("merchant-order-benchmark.json"), json);
        }
    }

    /**
     * Exact pre-Batch-08 implementation (unbounded SELECT + 1-per-sub-order item query)
     * kept strictly inside the benchmark IT for apples-to-apples before/after comparison.
     */
    private static List<Map<String, Object>> legacyUnboundedNPlusOne(JdbcTemplate jdbc, long merchantId) {
        List<Map<String, Object>> orders = jdbc.queryForList("""
                SELECT s.id, o.order_no AS orderNo, s.sub_order_no AS subOrderNo,
                       s.merchant_id AS merchantId, s.shop_id AS shopId, s.shop_name AS shopName,
                       s.total_amount AS totalAmount, s.discount_amount AS discountAmount,
                       s.payable_amount AS payableAmount, s.status, s.remark,
                       o.inventory_status AS inventoryStatus, o.created_at AS createdAt,
                       o.paid_at AS paidAt, o.closed_at AS closedAt
                FROM trade_sub_order s
                JOIN trade_order o ON o.id = s.order_id
                WHERE s.merchant_id = ?
                ORDER BY o.created_at DESC, s.sub_order_no DESC
                """, merchantId);
        for (Map<String, Object> order : orders) {
            long subOrderId = ((Number) order.remove("id")).longValue();
            order.put("items", jdbc.queryForList("""
                    SELECT i.id, i.spu_id AS spuId, i.sku_id AS skuId, i.title,
                           i.cover_url AS coverUrl, i.sku_snapshot AS skuSnapshot,
                           i.quantity, i.unit_price AS unitPrice,
                           i.discount_amount AS discountAmount, i.payable_amount AS payableAmount,
                           i.aftersale_qty AS aftersaleQty
                    FROM trade_order_item i
                    JOIN trade_sub_order owner ON owner.id = i.sub_order_id
                    WHERE i.sub_order_id = ? AND owner.merchant_id = ?
                    ORDER BY i.id
                    """, subOrderId, merchantId));
        }
        return orders;
    }

    @FunctionalInterface
    private interface IndexedAction {
        void run(int idx);
    }

    private static BenchmarkResult runBenchmark(
            String name, int warmupRuns, int concurrency, int samples, IndexedAction action) throws Exception {
        for (int w = 0; w < warmupRuns; w++) {
            action.run(w);
        }

        double[] latenciesMs = new double[samples];
        int[] sqlCounts = new int[samples];
        List<Double> allPoolWaitsMs = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicInteger errors = new AtomicInteger();
        AtomicInteger cursor = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        long wallStartNs = System.nanoTime();
        try {
            List<Callable<Void>> workers = new ArrayList<>();
            for (int t = 0; t < concurrency; t++) {
                workers.add(() -> {
                    while (true) {
                        int i = cursor.getAndIncrement();
                        if (i >= samples) {
                            return null;
                        }
                        AtomicInteger counter = new AtomicInteger();
                        List<Double> waits = new ArrayList<>();
                        SQL_COUNTER.set(counter);
                        POOL_WAIT_MS.set(waits);
                        long start = System.nanoTime();
                        try {
                            action.run(i);
                        } catch (Throwable ex) {
                            errors.incrementAndGet();
                        } finally {
                            long elapsedNs = System.nanoTime() - start;
                            latenciesMs[i] = elapsedNs / 1_000_000.0;
                            sqlCounts[i] = counter.get();
                            allPoolWaitsMs.addAll(waits);
                            SQL_COUNTER.remove();
                            POOL_WAIT_MS.remove();
                        }
                    }
                });
            }
            for (Future<Void> f : pool.invokeAll(workers)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        double totalWallMs = (System.nanoTime() - wallStartNs) / 1_000_000.0;

        Arrays.sort(latenciesMs);
        double[] waitsArr = allPoolWaitsMs.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        double avgMs = Arrays.stream(latenciesMs).average().orElse(0.0);
        int maxSql = Arrays.stream(sqlCounts).max().orElse(0);
        int minSql = Arrays.stream(sqlCounts).min().orElse(0);
        double errorRatePct = samples == 0 ? 0.0 : (errors.get() * 100.0) / samples;

        return new BenchmarkResult(
                name, warmupRuns, concurrency, samples, errors.get(), round2(errorRatePct),
                minSql, maxSql,
                round2(percentile(latenciesMs, 50)),
                round2(percentile(latenciesMs, 95)),
                round2(avgMs),
                round2(latenciesMs[latenciesMs.length - 1]),
                round2(waitsArr.length == 0 ? 0.0 : percentile(waitsArr, 50)),
                round2(waitsArr.length == 0 ? 0.0 : percentile(waitsArr, 95)),
                round2(waitsArr.length == 0 ? 0.0 : waitsArr[waitsArr.length - 1]),
                round2(totalWallMs));
    }

    private static double percentile(double[] sorted, int pct) {
        if (sorted.length == 0) return 0.0;
        int idx = Math.min(sorted.length - 1, Math.max(0, (int) Math.ceil((pct / 100.0) * sorted.length) - 1));
        return sorted[idx];
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static void seedFixed10kDataset(DataSource ds) throws Exception {
        Instant base = Instant.parse("2026-11-01T00:00:00Z");
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement insertOrder = conn.prepareStatement("""
                        INSERT INTO trade_order(id, order_no, user_id, total_amount, discount_amount,
                            freight_amount, payable_amount, paid_amount, status, checkout_token,
                            inventory_status, version, created_at, updated_at, paid_at)
                        VALUES (?, ?, ?, ?, 0, 0, ?, ?, 'PAID', ?, 'DEDUCTED', 1, ?, ?, ?)
                        """);
                 PreparedStatement insertSub = conn.prepareStatement("""
                        INSERT INTO trade_sub_order(id, sub_order_no, order_id, merchant_id, shop_id,
                            shop_name, total_amount, discount_amount, payable_amount, status, remark,
                            created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, 'PAID', NULL, ?, ?)
                        """);
                 PreparedStatement insertItem = conn.prepareStatement("""
                        INSERT INTO trade_order_item(id, order_id, sub_order_id, spu_id, sku_id, title,
                            cover_url, sku_snapshot, quantity, unit_price, discount_amount, payable_amount,
                            aftersale_qty, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, NULL, '{"skuCode":"BENCH"}', 1, ?, 0, ?, 0, ?)
                        """)) {
                long itemId = 1_000_000L;
                for (int i = 1; i <= TOTAL_SUB_ORDERS; i++) {
                    long orderId = i;
                    long subId = i;
                    boolean firstMerchant = (i <= SUB_ORDERS_PER_MERCHANT);
                    long merchantId = firstMerchant ? MERCHANT_A : MERCHANT_B;
                    long shopId = firstMerchant ? 3001L : 3002L;
                    String shopName = firstMerchant ? "极客旗舰店A" : "声学工坊B";
                    // Deliberately create 5-way timestamp ties to verify stable s.id DESC tie-breaker
                    Timestamp created = Timestamp.from(base.plusSeconds(((i - 1) / 5L) * 30L));
                    BigDecimal amount = BigDecimal.valueOf(199.00);

                    insertOrder.setLong(1, orderId);
                    insertOrder.setString(2, "GMB" + orderId);
                    insertOrder.setLong(3, 100L + (i % 50));
                    insertOrder.setBigDecimal(4, amount);
                    insertOrder.setBigDecimal(5, amount);
                    insertOrder.setBigDecimal(6, amount);
                    insertOrder.setString(7, "CKB-" + orderId);
                    insertOrder.setTimestamp(8, created);
                    insertOrder.setTimestamp(9, created);
                    insertOrder.setTimestamp(10, created);
                    insertOrder.addBatch();

                    insertSub.setLong(1, subId);
                    insertSub.setString(2, "GMB" + orderId + "-1");
                    insertSub.setLong(3, orderId);
                    insertSub.setLong(4, merchantId);
                    insertSub.setLong(5, shopId);
                    insertSub.setString(6, shopName);
                    insertSub.setBigDecimal(7, amount);
                    insertSub.setBigDecimal(8, amount);
                    insertSub.setTimestamp(9, created);
                    insertSub.setTimestamp(10, created);
                    insertSub.addBatch();

                    for (int k = 0; k < 2; k++) {
                        BigDecimal unit = BigDecimal.valueOf(k == 0 ? 129.00 : 70.00);
                        insertItem.setLong(1, itemId++);
                        insertItem.setLong(2, orderId);
                        insertItem.setLong(3, subId);
                        insertItem.setLong(4, firstMerchant ? 10001L : 10002L);
                        insertItem.setLong(5, (firstMerchant ? 11001L : 12001L) + k);
                        insertItem.setString(6, (firstMerchant ? "极客外设-" : "声学设备-") + k);
                        insertItem.setBigDecimal(7, unit);
                        insertItem.setBigDecimal(8, unit);
                        insertItem.setTimestamp(9, created);
                        insertItem.addBatch();
                    }

                    if (i % 1_000 == 0) {
                        insertOrder.executeBatch();
                        insertSub.executeBatch();
                        insertItem.executeBatch();
                    }
                }
                insertOrder.executeBatch();
                insertSub.executeBatch();
                insertItem.executeBatch();
            }
            conn.commit();
        }
    }

    private static DataSource instrumentDataSource(DataSource delegate) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        long t0 = System.nanoTime();
                        Connection conn = (Connection) method.invoke(delegate, args);
                        List<Double> waits = POOL_WAIT_MS.get();
                        if (waits != null) {
                            waits.add((System.nanoTime() - t0) / 1_000_000.0);
                        }
                        return instrumentConnection(conn);
                    }
                    return method.invoke(delegate, args);
                });
    }

    private static Connection instrumentConnection(Connection delegate) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName()) || "createStatement".equals(method.getName())) {
                        AtomicInteger counter = SQL_COUNTER.get();
                        if (counter != null) {
                            counter.incrementAndGet();
                        }
                    }
                    return method.invoke(delegate, args);
                });
    }

    record BenchmarkResult(
            String scenario,
            int warmupRuns,
            int concurrency,
            int samples,
            int errorCount,
            double errorRatePct,
            int minSqlPerRequest,
            int maxSqlPerRequest,
            double p50Ms,
            double p95Ms,
            double avgMs,
            double maxMs,
            double poolWaitP50Ms,
            double poolWaitP95Ms,
            double poolWaitMaxMs,
            double totalWallMs
    ) {}
}
