package com.geekmall.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.TenantContext;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class CrossMerchantFulfillmentIT {
    @Container
    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("inv_it_fixture")
            .withUsername("fixture")
            .withPassword("fixture");

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private static MockHttpServletRequest req() {
        var r = new MockHttpServletRequest();
        r.setAttribute("requestId", "it-req-1");
        return r;
    }

    private static void createDatabase(String db) throws Exception {
        try (var conn = DriverManager.getConnection(mysql.getJdbcUrl(), "root", mysql.getPassword());
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE DATABASE " + db + " CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
    }

    private static DriverManagerDataSource dataSource(String db) {
        String url = mysql.getJdbcUrl().replace("/inv_it_fixture", "/" + db);
        return new DriverManagerDataSource(url, "root", mysql.getPassword());
    }

    @Test
    void cleanV1ToV7MigrationAndEndToEndCrossMerchantFlow() throws Exception {
        createDatabase("clean_inv");
        var ds = dataSource("clean_inv");
        var flyway = Flyway.configure()
                .dataSource(ds)
                .locations("filesystem:src/main/resources/db/migration")
                .load();
        assertThat(flyway.migrate().migrationsExecuted).isPositive();
        flyway.validate();

        var jdbc = new JdbcTemplate(ds);
        var mapper = new ObjectMapper();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));

        List<String> indexNames = jdbc.queryForList("""
                SELECT DISTINCT INDEX_NAME
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA='clean_inv' AND TABLE_NAME='inventory_fulfillment'
                """, String.class);
        assertThat(indexNames).contains("uk_fulfillment_order_merchant_warehouse");
        assertThat(indexNames).doesNotContain("uk_fulfillment_order_warehouse");

        // Reserve & deduct across WH 9002 (2001/11001), WH 9001 (2001/11002), WH 9001 (2002/12001)
        var inventoryService = new InventoryService(jdbc, mapper);
        String orderNo = "GM-IT-CROSS-1";
        long orderId = 88001L;
        inventoryService.reserve(new InventoryController.ReservationRequest(
                orderId, orderNo, "510000", Instant.now().plusSeconds(600),
                List.of(
                        new InventoryController.ReservationItem(2001L, 3001L, 11001L, 2),
                        new InventoryController.ReservationItem(2001L, 3001L, 11002L, 1),
                        new InventoryController.ReservationItem(2002L, 3002L, 12001L, 3)
                )));
        inventoryService.deduct(orderNo);

        AtomicReference<JsonNode> capturedAftersaleReq = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/internal/aftersales/AS-IT-OK/warehouse-receive", exchange -> {
            capturedAftersaleReq.set(mapper.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] resp = "{\"code\":\"0\",\"message\":\"success\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (var out = exchange.getResponseBody()) { out.write(resp); }
        });
        server.createContext("/api/v1/internal/aftersales/AS-IT-409/warehouse-receive", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] resp = "{\"code\":\"AS40911\",\"message\":\"超可退数量\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(409, resp.length);
            try (var out = exchange.getResponseBody()) { out.write(resp); }
        });
        server.start();

        try {
            var controller = new FulfillmentController(jdbc, "internal-it-key",
                    "http://127.0.0.1:" + server.getAddress().getPort(), mapper);

            // Reservation mismatch rejected with FL40904
            assertThatThrownBy(() -> tx.execute(s -> controller.create("internal-it-key",
                    new FulfillmentController.Create(orderNo, 1001L, 2001L, 9001L,
                            List.of(new FulfillmentController.Item(91002L, 11002L, 9))), req())))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).code())
                    .isEqualTo("FL40904");

            // Concurrent create for (orderNo, 2001, 9001) resolves via initial SELECT or DuplicateKeyException fallback
            var pool = Executors.newFixedThreadPool(2);
            try {
                var latch = new CountDownLatch(1);
                var reqA1 = new FulfillmentController.Create(orderNo, 1001L, 2001L, 9001L,
                        List.of(new FulfillmentController.Item(91002L, 11002L, 1)));
                Future<String> f1 = pool.submit(() -> {
                    latch.await();
                    return (String) tx.execute(s -> controller.create("internal-it-key", reqA1, req()).data().get("fulfillmentNo"));
                });
                Future<String> f2 = pool.submit(() -> {
                    latch.await();
                    return (String) tx.execute(s -> controller.create("internal-it-key", reqA1, req()).data().get("fulfillmentNo"));
                });
                latch.countDown();
                String ffA1 = f1.get();
                assertThat(f2.get()).isEqualTo(ffA1);

                String ffA2 = (String) tx.execute(s -> controller.create("internal-it-key",
                        new FulfillmentController.Create(orderNo, 1001L, 2001L, 9002L,
                                List.of(new FulfillmentController.Item(91001L, 11001L, 2))), req()).data().get("fulfillmentNo"));
                String ffB1 = (String) tx.execute(s -> controller.create("internal-it-key",
                        new FulfillmentController.Create(orderNo, 1001L, 2002L, 9001L,
                                List.of(new FulfillmentController.Item(91003L, 12001L, 3))), req()).data().get("fulfillmentNo"));

                assertThat(Set.of(ffA1, ffA2, ffB1)).hasSize(3);

                // Mismatched replay throws FL40903
                assertThatThrownBy(() -> tx.execute(s -> controller.create("internal-it-key",
                        new FulfillmentController.Create(orderNo, 1001L, 2002L, 9001L,
                                List.of(new FulfillmentController.Item(91003L, 12001L, 4))), req())))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).code())
                        .isEqualTo("FL40903");

                // Ship 1/3 & 2/3 -> NO SHIPPED event yet
                TenantContext.setMerchantId(2001L);
                String pk1 = (String) tx.execute(s -> controller.ship(ffA1,
                        new FulfillmentController.Ship("SF", "IT-TRK-1", List.of(new FulfillmentController.ShipLine(91002L, 1))),
                        req()).data().get("packageNo"));
                assertThat(outboxStatuses(jdbc, orderNo)).isEmpty();

                String pk2 = (String) tx.execute(s -> controller.ship(ffA2,
                        new FulfillmentController.Ship("SF", "IT-TRK-2", List.of(new FulfillmentController.ShipLine(91001L, 2))),
                        req()).data().get("packageNo"));
                assertThat(outboxStatuses(jdbc, orderNo)).isEmpty();

                // Ship 3/3 -> SHIPPED event emitted with exact contract payload
                TenantContext.setMerchantId(2002L);
                String pk3 = (String) tx.execute(s -> controller.ship(ffB1,
                        new FulfillmentController.Ship("YTO", "IT-TRK-3", List.of(new FulfillmentController.ShipLine(91003L, 3))),
                        req()).data().get("packageNo"));
                assertThat(outboxStatuses(jdbc, orderNo)).containsExactly("SHIPPED");

                // Buyer receive 1/3, 2/3, 3/3 -> COMPLETED event emitted only on 3/3
                var buyer = new AuthPrincipal(1001L, "buyer", "MALL", null, null, Set.of("USER"), Set.of());
                tx.executeWithoutResult(s -> controller.receive(pk1, buyer, req()));
                tx.executeWithoutResult(s -> controller.receive(pk2, buyer, req()));
                assertThat(outboxStatuses(jdbc, orderNo)).containsExactly("SHIPPED");
                tx.executeWithoutResult(s -> controller.receive(pk3, buyer, req()));
                assertThat(outboxStatuses(jdbc, orderNo)).containsExactly("SHIPPED", "COMPLETED");

                // Buyer order fulfillments endpoint
                assertThat(controller.buyerOrderFulfillments(orderNo, buyer, req()).data()).hasSize(3);
                var otherBuyer = new AuthPrincipal(9999L, "other", "MALL", null, null, Set.of("USER"), Set.of());
                assertThat(controller.buyerOrderFulfillments(orderNo, otherBuyer, req()).data()).isEmpty();

                // WarehouseReceive sends accurate payload and preserves 409 AS40911
                TenantContext.setMerchantId(2001L);
                var merchantA = new AuthPrincipal(21L, "m_a", "BACKOFFICE", 2001L, 3001L, Set.of("MERCHANT"), Set.of());
                controller.warehouseReceive(ffA2, "AS-IT-OK", merchantA, req());
                assertThat(capturedAftersaleReq.get().path("merchantId").asLong()).isEqualTo(2001L);
                assertThat(capturedAftersaleReq.get().path("items").get(0).path("merchantTotalShippedQty").asInt()).isEqualTo(2);

                assertThatThrownBy(() -> controller.warehouseReceive(ffA2, "AS-IT-409", merchantA, req()))
                        .isInstanceOf(BusinessException.class)
                        .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo("AS40911"));
            } finally {
                pool.shutdownNow();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void upgradeFromV6ToV7PreservesExistingDataAndAllowsCrossMerchantSameWarehouse() throws Exception {
        String root = System.getenv().getOrDefault("ACCEPTANCE_TEMP_DIR", System.getProperty("java.io.tmpdir"));
        Path staging = Files.createTempDirectory(Path.of(root), "inv-v6-");
        try {
            Path migrationDir = Path.of("src/main/resources/db/migration").toAbsolutePath().normalize();
            try (var files = Files.list(migrationDir)) {
                for (Path file : files.filter(p -> p.getFileName().toString().matches("V[1-6]__.*\\.sql")).toList()) {
                    Files.copy(file, staging.resolve(file.getFileName()));
                }
            }
            createDatabase("upgrade_inv");
            var ds = dataSource("upgrade_inv");
            var oldFlyway = Flyway.configure().dataSource(ds).locations("filesystem:" + staging).load();
            assertThat(oldFlyway.migrate().migrationsExecuted).isEqualTo(6);
            assertThat(oldFlyway.info().current().getVersion().getVersion()).isEqualTo("6");

            var jdbc = new JdbcTemplate(ds);
            jdbc.update("""
                    INSERT INTO inventory_fulfillment
                    (id,fulfillment_no,order_no,user_id,merchant_id,warehouse_id,status,created_at,updated_at)
                    VALUES(7001,'FF-V6-1','GM-V6',1001,2001,9001,'PICKING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """);

            var headFlyway = Flyway.configure().dataSource(ds).locations("filesystem:" + migrationDir).load();
            assertThat(headFlyway.migrate().migrationsExecuted).isPositive();
            headFlyway.validate();
            assertThat(headFlyway.info().current().getVersion().getVersion()).isEqualTo("7");

            // Now merchant 2002 can also create a fulfillment on the same order_no & warehouse_id=9001
            jdbc.update("""
                    INSERT INTO inventory_fulfillment
                    (id,fulfillment_no,order_no,user_id,merchant_id,warehouse_id,status,created_at,updated_at)
                    VALUES(7002,'FF-V7-2','GM-V6',1001,2002,9001,'PICKING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_fulfillment WHERE order_no='GM-V6'", Integer.class))
                    .isEqualTo(2);
        } finally {
            try (var files = Files.list(staging)) {
                for (Path p : files.toList()) Files.delete(p);
            }
            Files.deleteIfExists(staging);
        }
    }

    private static List<String> outboxStatuses(JdbcTemplate jdbc, String orderNo) throws Exception {
        var mapper = new ObjectMapper();
        var payloads = jdbc.queryForList("""
                SELECT payload_json FROM event_outbox
                WHERE aggregate_id=? AND event_type='inventory.fulfillment.status-changed.v1'
                ORDER BY id
                """, String.class, orderNo);
        var result = new java.util.ArrayList<String>();
        for (String p : payloads) {
            result.add(mapper.readTree(p).path("payload").path("status").asText());
        }
        return result;
    }
}
