package com.geekmall.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.TenantContext;
import com.sun.net.httpserver.HttpServer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FulfillmentAttributionTest {
    private JdbcTemplate jdbc;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:fulfillment_attr_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);
        mapper = new ObjectMapper();

        jdbc.execute("""
                CREATE TABLE inventory_fulfillment (
                    id BIGINT PRIMARY KEY,
                    fulfillment_no VARCHAR(64) NOT NULL UNIQUE,
                    order_no VARCHAR(64) NOT NULL,
                    user_id BIGINT NOT NULL,
                    merchant_id BIGINT NOT NULL,
                    warehouse_id BIGINT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP(3) NOT NULL,
                    updated_at TIMESTAMP(3) NOT NULL,
                    UNIQUE KEY uk_fulfillment_order_merchant_warehouse (order_no, merchant_id, warehouse_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE inventory_fulfillment_item (
                    id BIGINT PRIMARY KEY,
                    fulfillment_id BIGINT NOT NULL,
                    order_item_id BIGINT NOT NULL,
                    sku_id BIGINT NOT NULL,
                    quantity INT NOT NULL,
                    shipped_qty INT NOT NULL DEFAULT 0,
                    UNIQUE KEY uk_fulfillment_item (fulfillment_id, order_item_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE inventory_package (
                    id BIGINT PRIMARY KEY,
                    package_no VARCHAR(64) NOT NULL UNIQUE,
                    fulfillment_id BIGINT NOT NULL,
                    carrier_code VARCHAR(32) NOT NULL,
                    tracking_no VARCHAR(64) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    shipped_at TIMESTAMP(3) NULL,
                    received_at TIMESTAMP(3) NULL,
                    created_at TIMESTAMP(3) NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE inventory_logistics_track (
                    id BIGINT PRIMARY KEY,
                    package_id BIGINT NOT NULL,
                    node_code VARCHAR(32) NOT NULL,
                    detail VARCHAR(500) NOT NULL,
                    occurred_at TIMESTAMP(3) NOT NULL,
                    created_at TIMESTAMP(3) NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE inventory_stock_reservation (
                    id BIGINT PRIMARY KEY,
                    reservation_no VARCHAR(64) NOT NULL,
                    order_id BIGINT NOT NULL,
                    order_no VARCHAR(64) NOT NULL,
                    merchant_id BIGINT NOT NULL,
                    warehouse_id BIGINT NOT NULL,
                    sku_id BIGINT NOT NULL,
                    quantity INT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    expires_at TIMESTAMP(3) NOT NULL,
                    created_at TIMESTAMP(3) NOT NULL,
                    updated_at TIMESTAMP(3) NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE event_outbox (
                    id BIGINT PRIMARY KEY,
                    event_id VARCHAR(64) NOT NULL UNIQUE,
                    aggregate_type VARCHAR(64) NOT NULL,
                    aggregate_id VARCHAR(64) NOT NULL,
                    event_type VARCHAR(128) NOT NULL,
                    payload_json VARCHAR(4000) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP(3) NOT NULL
                )
                """);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private FulfillmentController controller(String aftersaleUrl) {
        return new FulfillmentController(jdbc, "internal-secret", aftersaleUrl, mapper);
    }

    private static MockHttpServletRequest req() {
        var r = new MockHttpServletRequest();
        r.setAttribute("requestId", "req-test-1");
        return r;
    }

    private void seedDeductedReservation(long id, String orderNo, long merchantId, long warehouseId, long skuId, int qty) {
        jdbc.update("""
                INSERT INTO inventory_stock_reservation
                (id,reservation_no,order_id,order_no,merchant_id,warehouse_id,sku_id,quantity,status,expires_at,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,'DEDUCTED',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, "RS" + id, 100L, orderNo, merchantId, warehouseId, skuId, qty, Timestamp.from(Instant.now().plusSeconds(600)));
    }

    @Test
    void twoMerchantsSharingWarehouseAndMultiWarehouseSplitCreateDistinctFulfillments() {
        String orderNo = "GM-MULTI-1";
        seedDeductedReservation(1L, orderNo, 2001L, 9001L, 11001L, 2);
        seedDeductedReservation(2L, orderNo, 2001L, 9002L, 11002L, 1);
        seedDeductedReservation(3L, orderNo, 2002L, 9001L, 21001L, 3);

        var c = controller("http://localhost:1");
        var res1 = c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2001L, 9001L,
                        List.of(new FulfillmentController.Item(501L, 11001L, 2))), req()).data();
        var res2 = c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2001L, 9002L,
                        List.of(new FulfillmentController.Item(502L, 11002L, 1))), req()).data();
        var res3 = c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2002L, 9001L,
                        List.of(new FulfillmentController.Item(503L, 21001L, 3))), req()).data();

        assertThat(res1.get("fulfillmentNo")).isNotEqualTo(res3.get("fulfillmentNo"));
        assertThat(res2.get("fulfillmentNo")).isNotEqualTo(res1.get("fulfillmentNo"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_fulfillment WHERE order_no=?", Integer.class, orderNo))
                .isEqualTo(3);

        // Idempotent replay with identical items succeeds with idempotentReplay=true
        var replay = c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2002L, 9001L,
                        List.of(new FulfillmentController.Item(503L, 21001L, 3))), req()).data();
        assertThat(replay).containsEntry("fulfillmentNo", res3.get("fulfillmentNo"))
                .containsEntry("idempotentReplay", true);

        // Duplicate create with mismatched items must reject with FL40903
        assertThatThrownBy(() -> c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2002L, 9001L,
                        List.of(new FulfillmentController.Item(503L, 21001L, 9))), req()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("FL40903");
    }

    @Test
    void createRejectsDuplicateOrderItemIdAndReservationMismatch() {
        String orderNo = "GM-RES-CHECK";
        seedDeductedReservation(10L, orderNo, 2001L, 9001L, 11001L, 2);
        var c = controller("http://localhost:1");

        // Duplicate orderItemId
        assertThatThrownBy(() -> c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2001L, 9001L,
                        List.of(new FulfillmentController.Item(601L, 11001L, 1),
                                new FulfillmentController.Item(601L, 11001L, 1))), req()))
                .isInstanceOf(BusinessException.class);

        // Quantity mismatch vs DEDUCTED reservation
        assertThatThrownBy(() -> c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2001L, 9001L,
                        List.of(new FulfillmentController.Item(601L, 11001L, 5))), req()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("FL40904");
    }

    @Test
    void prematureShipEventIsSuppressedUntilAllExpectedGroupsShipped() throws Exception {
        String orderNo = "GM-SHIP-GATE";
        seedDeductedReservation(21L, orderNo, 2001L, 9001L, 11001L, 1);
        seedDeductedReservation(22L, orderNo, 2001L, 9002L, 11002L, 1);
        seedDeductedReservation(23L, orderNo, 2002L, 9001L, 21001L, 1);

        var c = controller("http://localhost:1");
        String ff1 = (String) c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2001L, 9001L,
                        List.of(new FulfillmentController.Item(701L, 11001L, 1))), req()).data().get("fulfillmentNo");

        // Even if only 1 of 3 fulfillments exists so far and it ships, order must NOT become SHIPPED prematurely
        TenantContext.setMerchantId(2001L);
        c.ship(ff1, new FulfillmentController.Ship("SF", "TRK-1",
                List.of(new FulfillmentController.ShipLine(701L, 1))), req());
        TenantContext.clear();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_outbox WHERE aggregate_id=?", Integer.class, orderNo))
                .isZero();

        // Create remaining 2 fulfillments and ship them
        String ff2 = (String) c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2001L, 9002L,
                        List.of(new FulfillmentController.Item(702L, 11002L, 1))), req()).data().get("fulfillmentNo");
        String ff3 = (String) c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2002L, 9001L,
                        List.of(new FulfillmentController.Item(703L, 21001L, 1))), req()).data().get("fulfillmentNo");

        TenantContext.setMerchantId(2001L);
        c.ship(ff2, new FulfillmentController.Ship("SF", "TRK-2",
                List.of(new FulfillmentController.ShipLine(702L, 1))), req());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_outbox WHERE aggregate_id=?", Integer.class, orderNo))
                .isZero();

        TenantContext.setMerchantId(2002L);
        c.ship(ff3, new FulfillmentController.Ship("YTO", "TRK-3",
                List.of(new FulfillmentController.ShipLine(703L, 1))), req());

        var events = jdbc.queryForList("SELECT payload_json FROM event_outbox WHERE aggregate_id=?", String.class, orderNo);
        assertThat(events).hasSize(1);
        JsonNode eventJson = mapper.readTree(events.getFirst());
        assertThat(eventJson.path("eventType").asText()).isEqualTo("inventory.fulfillment.status-changed.v1");
        assertThat(eventJson.path("payload").path("orderNo").asText()).isEqualTo(orderNo);
        assertThat(eventJson.path("payload").path("status").asText()).isEqualTo("SHIPPED");
    }

    @Test
    void warehouseReceiveSendsAttributedPayloadPreserves403AndEnforcesTenantViews() throws Exception {
        String orderNo = "GM-WH-ATTR";
        var c = controller("http://localhost:1");
        String ffA1 = (String) c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2001L, 9001L,
                        List.of(new FulfillmentController.Item(801L, 11001L, 2))), req()).data().get("fulfillmentNo");
        String ffA2 = (String) c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2001L, 9002L,
                        List.of(new FulfillmentController.Item(801L, 11001L, 1))), req()).data().get("fulfillmentNo");
        String ffB1 = (String) c.create("internal-secret",
                new FulfillmentController.Create(orderNo, 1001L, 2002L, 9001L,
                        List.of(new FulfillmentController.Item(802L, 21001L, 1))), req()).data().get("fulfillmentNo");

        TenantContext.setMerchantId(2001L);
        c.ship(ffA1, new FulfillmentController.Ship("SF", "TRK-A1",
                List.of(new FulfillmentController.ShipLine(801L, 2))), req());
        c.ship(ffA2, new FulfillmentController.Ship("SF", "TRK-A2",
                List.of(new FulfillmentController.ShipLine(801L, 1))), req());

        // Cross-merchant detail/ship/warehouseReceive must throw 404 FL40402
        TenantContext.setMerchantId(2002L);
        var merchantB = new AuthPrincipal(99L, "merchant_b", "BACKOFFICE", 2002L, 3002L, Set.of("MERCHANT"), Set.of());
        assertThatThrownBy(() -> c.detail(ffA1, req()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("FL40402");
        assertThatThrownBy(() -> c.ship(ffA1, new FulfillmentController.Ship("SF", "TRK-X",
                List.of(new FulfillmentController.ShipLine(801L, 1))), req()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("FL40402");
        assertThatThrownBy(() -> c.warehouseReceive(ffA1, "AS-1", merchantB, req()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("FL40402");

        // Admin views must expose merchantId & userId
        var adminList = c.adminList(req()).data();
        assertThat(adminList).hasSize(3);
        assertThat(adminList.getFirst()).containsKeys("merchantId", "userId");
        var adminDetail = c.adminDetail(ffA1, req()).data();
        assertThat(adminDetail).containsEntry("merchantId", 2001L).containsEntry("userId", 1001L);

        // Buyer view filters strictly by user_id
        var buyer = new AuthPrincipal(1001L, "buyer", "MALL", null, null, Set.of("USER"), Set.of());
        var otherBuyer = new AuthPrincipal(1002L, "other", "MALL", null, null, Set.of("USER"), Set.of());
        assertThat(c.buyerOrderFulfillments(orderNo, buyer, req()).data()).hasSize(3);
        assertThat(c.buyerOrderFulfillments(orderNo, otherBuyer, req()).data()).isEmpty();

        // WarehouseReceive forwards rich JSON body and preserves downstream BusinessException (403 AS40311)
        AtomicReference<JsonNode> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/internal/aftersales/AS-OK/warehouse-receive", exchange -> {
            byte[] bytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(mapper.readTree(bytes));
            byte[] resp = "{\"code\":\"0\",\"message\":\"success\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (var out = exchange.getResponseBody()) { out.write(resp); }
        });
        server.createContext("/api/v1/internal/aftersales/AS-CROSS/warehouse-receive", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] resp = "{\"code\":\"AS40311\",\"message\":\"售后单不属于当前商家\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(403, resp.length);
            try (var out = exchange.getResponseBody()) { out.write(resp); }
        });
        server.start();
        try {
            var wired = controller("http://127.0.0.1:" + server.getAddress().getPort());
            TenantContext.setMerchantId(2001L);
            var merchantA = new AuthPrincipal(88L, "merchant_a", "BACKOFFICE", 2001L, 3001L, Set.of("MERCHANT"), Set.of());
            wired.warehouseReceive(ffA1, "AS-OK", merchantA, req());

            JsonNode sent = capturedBody.get();
            assertThat(sent.path("fulfillmentNo").asText()).isEqualTo(ffA1);
            assertThat(sent.path("merchantId").asLong()).isEqualTo(2001L);
            assertThat(sent.path("orderNo").asText()).isEqualTo(orderNo);
            assertThat(sent.path("operatorId").asLong()).isEqualTo(88L);
            assertThat(sent.path("items")).hasSize(1);
            assertThat(sent.path("items").get(0).path("orderItemId").asLong()).isEqualTo(801L);
            assertThat(sent.path("items").get(0).path("shippedQty").asInt()).isEqualTo(2);
            assertThat(sent.path("items").get(0).path("merchantTotalShippedQty").asInt()).isEqualTo(3);

            assertThatThrownBy(() -> wired.warehouseReceive(ffA1, "AS-CROSS", merchantA, req()))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo("AS40311"));
        } finally {
            server.stop(0);
        }
    }
}
