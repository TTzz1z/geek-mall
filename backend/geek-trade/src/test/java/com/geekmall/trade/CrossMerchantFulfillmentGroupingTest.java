package com.geekmall.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.geekmall.common.api.BusinessException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CrossMerchantFulfillmentGroupingTest {
    private JdbcDataSource ds;
    private JdbcTemplate jdbc;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:cross_merchant_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);
        mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        jdbc.execute("""
                CREATE TABLE trade_order (
                    id BIGINT PRIMARY KEY,
                    order_no VARCHAR(64) NOT NULL,
                    user_id BIGINT NOT NULL,
                    total_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    discount_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    freight_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    payable_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    paid_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    status VARCHAR(32) NOT NULL,
                    checkout_token VARCHAR(96) NOT NULL,
                    paid_payment_id BIGINT NULL,
                    inventory_status VARCHAR(32) NOT NULL,
                    version INT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    paid_at TIMESTAMP NULL,
                    closed_at TIMESTAMP NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE trade_sub_order (
                    id BIGINT PRIMARY KEY,
                    sub_order_no VARCHAR(64) NOT NULL,
                    order_id BIGINT NOT NULL,
                    merchant_id BIGINT NOT NULL,
                    shop_id BIGINT NOT NULL,
                    shop_name VARCHAR(128) NOT NULL,
                    total_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    discount_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    payable_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    status VARCHAR(32) NOT NULL,
                    remark VARCHAR(500) NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE trade_order_item (
                    id BIGINT PRIMARY KEY,
                    order_id BIGINT NOT NULL,
                    sub_order_id BIGINT NOT NULL,
                    spu_id BIGINT NOT NULL,
                    sku_id BIGINT NOT NULL,
                    title VARCHAR(255) NOT NULL,
                    cover_url VARCHAR(500) NULL,
                    sku_snapshot VARCHAR(1000) NOT NULL DEFAULT '{}',
                    quantity INT NOT NULL,
                    unit_price DECIMAL(18,2) NOT NULL DEFAULT 0,
                    discount_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    payable_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    aftersale_qty INT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE trade_fulfillment_plan (
                    id BIGINT PRIMARY KEY,
                    order_id BIGINT NOT NULL,
                    sub_order_id BIGINT NOT NULL,
                    warehouse_id BIGINT NOT NULL,
                    sku_id BIGINT NOT NULL,
                    quantity INT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    UNIQUE KEY uk_fulfillment_plan(order_id, warehouse_id, sku_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE trade_checkout_snapshot (
                    id BIGINT PRIMARY KEY,
                    checkout_token VARCHAR(96) NOT NULL,
                    user_id BIGINT NOT NULL,
                    request_hash VARCHAR(64) NOT NULL,
                    snapshot_json CLOB NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    result_order_no VARCHAR(64) NULL,
                    expires_at TIMESTAMP NOT NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    consumed_at TIMESTAMP NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE trade_order_timeout (
                    id BIGINT PRIMARY KEY,
                    order_id BIGINT NOT NULL,
                    timeout_type VARCHAR(32) NOT NULL,
                    execute_at TIMESTAMP NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    retry_count INT NOT NULL DEFAULT 0,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_order_timeout(order_id, timeout_type)
                )
                """);
        jdbc.execute("""
                CREATE TABLE trade_order_log (
                    id BIGINT PRIMARY KEY,
                    order_id BIGINT NOT NULL,
                    from_status VARCHAR(32) NULL,
                    to_status VARCHAR(32) NOT NULL,
                    operator_type VARCHAR(32) NOT NULL,
                    operator_id BIGINT NOT NULL,
                    detail VARCHAR(500) NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE trade_cart_item (
                    id BIGINT PRIMARY KEY
                )
                """);
        jdbc.execute("""
                CREATE TABLE event_outbox (
                    id BIGINT PRIMARY KEY,
                    event_id VARCHAR(64) NOT NULL,
                    aggregate_type VARCHAR(64) NOT NULL,
                    aggregate_id VARCHAR(64) NOT NULL,
                    event_type VARCHAR(128) NOT NULL,
                    payload_json VARCHAR(4000) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE trade_compensation_task (
                    id BIGINT PRIMARY KEY,
                    task_type VARCHAR(64) NOT NULL,
                    business_no VARCHAR(64) NOT NULL,
                    payload_json VARCHAR(1000) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    retry_count INT NOT NULL DEFAULT 0,
                    next_retry_at TIMESTAMP NOT NULL,
                    last_error VARCHAR(500) NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    lease_token VARCHAR(36) NULL,
                    lease_until TIMESTAMP NULL,
                    UNIQUE KEY uk_compensation_task(task_type, business_no)
                )
                """);
    }

    @Test
    @SuppressWarnings("unchecked")
    void createFulfillmentsGroupsByMerchantAndWarehouseInsteadOfWarehouseAlone() {
        jdbc.update("""
                INSERT INTO trade_order(id, order_no, user_id, payable_amount, status, checkout_token, inventory_status)
                VALUES(1, 'GM-CROSS-1', 4, 300.00, 'PAID', 'CHK-CROSS-1', 'DEDUCTED')
                """);
        jdbc.update("""
                INSERT INTO trade_sub_order(id, sub_order_no, order_id, merchant_id, shop_id, shop_name, total_amount, discount_amount, payable_amount, status)
                VALUES(101, 'GM-CROSS-1-1', 1, 2001, 3001, 'Shop A', 200.00, 0, 200.00, 'PAID'),
                      (102, 'GM-CROSS-1-2', 1, 2002, 3002, 'Shop B', 100.00, 0, 100.00, 'PAID')
                """);
        jdbc.update("""
                INSERT INTO trade_order_item(id, order_id, sub_order_id, spu_id, sku_id, title, quantity, unit_price, discount_amount, payable_amount)
                VALUES(1001, 1, 101, 5001, 11001, 'Merchant A Item 1', 3, 50.00, 0, 150.00),
                      (1002, 1, 101, 5002, 11002, 'Merchant A Item 2', 1, 50.00, 0, 50.00),
                      (1003, 1, 102, 5003, 11003, 'Merchant B Item 1', 1, 100.00, 0, 100.00)
                """);
        // Merchant A (2001) split across WH 9001 (skus 11001 & 11002) and WH 9002 (sku 11001);
        // Merchant B (2002) sharing WH 9001 (sku 11003).
        jdbc.update("""
                INSERT INTO trade_fulfillment_plan(id, order_id, sub_order_id, warehouse_id, sku_id, quantity, status)
                VALUES(20001, 1, 101, 9001, 11001, 2, 'RESERVED'),
                      (20002, 1, 101, 9001, 11002, 1, 'RESERVED'),
                      (20003, 1, 101, 9002, 11001, 1, 'RESERVED'),
                      (20004, 1, 102, 9001, 11003, 1, 'RESERVED')
                """);

        InventoryClient inventory = mock(InventoryClient.class);
        TradeTasks tasks = new TradeTasks(jdbc, 120);
        TradeEventStore events = new TradeEventStore(jdbc, mapper);
        UnavailableRealPaymentAdapters adapters = new UnavailableRealPaymentAdapters(List.of(new SimulatedPaymentChannelAdapter(jdbc)));
        PaymentService paymentService = new PaymentService(
                jdbc, new DataSourceTransactionManager(ds), adapters, inventory, events, tasks,
                "GEEK-MALL", "secret");

        paymentService.createFulfillments("GM-CROSS-1");

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(inventory, times(3)).createFulfillment(captor.capture());

        List<Map<String, Object>> calls = captor.getAllValues();
        assertThat(calls).hasSize(3);

        Map<String, Object> callA9001 = calls.get(0);
        assertThat(callA9001).containsEntry("orderNo", "GM-CROSS-1")
                .containsEntry("userId", 4L)
                .containsEntry("merchantId", 2001L)
                .containsEntry("warehouseId", 9001L);
        assertThat((List<Map<String, Object>>) callA9001.get("items"))
                .containsExactly(
                        Map.of("orderItemId", 1001L, "skuId", 11001L, "quantity", 2),
                        Map.of("orderItemId", 1002L, "skuId", 11002L, "quantity", 1)
                );

        Map<String, Object> callA9002 = calls.get(1);
        assertThat(callA9002).containsEntry("orderNo", "GM-CROSS-1")
                .containsEntry("userId", 4L)
                .containsEntry("merchantId", 2001L)
                .containsEntry("warehouseId", 9002L);
        assertThat((List<Map<String, Object>>) callA9002.get("items"))
                .containsExactly(Map.of("orderItemId", 1001L, "skuId", 11001L, "quantity", 1));

        Map<String, Object> callB9001 = calls.get(2);
        assertThat(callB9001).containsEntry("orderNo", "GM-CROSS-1")
                .containsEntry("userId", 4L)
                .containsEntry("merchantId", 2002L)
                .containsEntry("warehouseId", 9001L);
        assertThat((List<Map<String, Object>>) callB9001.get("items"))
                .containsExactly(Map.of("orderItemId", 1003L, "skuId", 11003L, "quantity", 1));
    }

    @Test
    void activateResolvesSubOrderIdByAllocationMerchantId() throws Exception {
        Instant expires = Instant.now().plusSeconds(1800);
        CheckoutAddress address = new CheckoutAddress(1L, "Alice", "13800138000", "310000", "Shanghai");
        List<CheckoutItem> items = List.of(
                new CheckoutItem(0L, 5001L, 11001L, 2001L, 3001L, "Shop A", "Shared SKU A", null, "SKU-A",
                        new BigDecimal("100.00"), 1, new BigDecimal("100.00"), BigDecimal.ZERO, new BigDecimal("100.00")),
                new CheckoutItem(0L, 5002L, 11001L, 2002L, 3002L, "Shop B", "Shared SKU B", null, "SKU-B",
                        new BigDecimal("100.00"), 1, new BigDecimal("100.00"), BigDecimal.ZERO, new BigDecimal("100.00")),
                new CheckoutItem(0L, 5003L, 11002L, 2001L, 3001L, "Shop A", "Fallback SKU", null, "SKU-C",
                        new BigDecimal("50.00"), 1, new BigDecimal("50.00"), BigDecimal.ZERO, new BigDecimal("50.00"))
        );
        CheckoutPayload payload = new CheckoutPayload(
                "CHK-ACT-1", expires, address,
                new BigDecimal("250.00"), BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("250.00"),
                "NONE", "NONE", null, 0, List.of(), items, List.of());

        jdbc.update("""
                INSERT INTO trade_checkout_snapshot(id, checkout_token, user_id, request_hash, snapshot_json, status, result_order_no, expires_at)
                VALUES(10, 'CHK-ACT-1', 4, 'hash', ?, 'CONSUMED', 'GM-ACT-1', ?)
                """, mapper.writeValueAsString(payload), java.sql.Timestamp.from(expires));
        jdbc.update("""
                INSERT INTO trade_order(id, order_no, user_id, total_amount, payable_amount, status, checkout_token, inventory_status)
                VALUES(1, 'GM-ACT-1', 4, 250.00, 250.00, 'RESERVING', 'CHK-ACT-1', 'RESERVING')
                """);
        jdbc.update("""
                INSERT INTO trade_sub_order(id, sub_order_no, order_id, merchant_id, shop_id, shop_name, total_amount, discount_amount, payable_amount, status)
                VALUES(101, 'GM-ACT-1-1', 1, 2001, 3001, 'Shop A', 150.00, 0, 150.00, 'RESERVING'),
                      (102, 'GM-ACT-1-2', 1, 2002, 3002, 'Shop B', 100.00, 0, 100.00, 'RESERVING')
                """);
        // Insert sub_order_id=101 first for sku_id=11001 so LIMIT 1 without merchant_id filter picks 101 instead of 102.
        jdbc.update("""
                INSERT INTO trade_order_item(id, order_id, sub_order_id, spu_id, sku_id, title, quantity, unit_price, discount_amount, payable_amount)
                VALUES(1001, 1, 101, 5001, 11001, 'Shared SKU A', 1, 100.00, 0, 100.00),
                      (1002, 1, 102, 5002, 11001, 'Shared SKU B', 1, 100.00, 0, 100.00),
                      (1003, 1, 101, 5003, 11002, 'Fallback SKU', 1, 50.00, 0, 50.00)
                """);

        TradeTasks tasks = new TradeTasks(jdbc, 120);
        tasks.enqueue("RESERVE_STOCK", "GM-ACT-1");
        long taskId = jdbc.queryForObject("SELECT id FROM trade_compensation_task WHERE business_no='GM-ACT-1'", Long.class);
        String token = tasks.claim(taskId);
        assertThat(token).isNotBlank();

        InventoryClient inventory = mock(InventoryClient.class);
        when(inventory.reserve(anyLong(), anyString(), anyString(), any(), any())).thenReturn(List.of(
                new StockAllocation("RES-1", 1L, "GM-ACT-1", 2002L, 9001L, 11001L, 1, "RESERVED", expires),
                new StockAllocation("RES-2", 1L, "GM-ACT-1", 0L, 9002L, 11002L, 1, "RESERVED", expires)
        ));

        CheckoutService checkout = new CheckoutService(
                jdbc, mock(CartService.class), mock(ProductSnapshotClient.class), inventory,
                mock(MarketingClient.class), mock(MemberClient.class), mapper, mock(CheckoutAttributionClient.class),
                new TradeEventStore(jdbc, mapper), new DataSourceTransactionManager(ds), 900);
        OrderService orderService = new OrderService(
                jdbc, checkout, inventory, new TradeEventStore(jdbc, mapper), mapper,
                new DataSourceTransactionManager(ds), mock(MarketingClient.class), mock(MemberClient.class),
                tasks, 1800);

        orderService.resumeReservation("GM-ACT-1", taskId, token);

        Long resolvedSubOrderForMerchantB = jdbc.queryForObject(
                "SELECT sub_order_id FROM trade_fulfillment_plan WHERE order_id=1 AND warehouse_id=9001 AND sku_id=11001",
                Long.class);
        assertThat(resolvedSubOrderForMerchantB).isEqualTo(102L);

        Long fallbackSubOrder = jdbc.queryForObject(
                "SELECT sub_order_id FROM trade_fulfillment_plan WHERE order_id=1 AND warehouse_id=9002 AND sku_id=11002",
                Long.class);
        assertThat(fallbackSubOrder).isEqualTo(101L);
    }

    @Test
    void advanceFulfillmentIsIdempotentAndRejectsInvalidTransitions() throws Exception {
        jdbc.update("""
                INSERT INTO trade_order(id, order_no, user_id, payable_amount, status, checkout_token, inventory_status)
                VALUES(1, 'GM-ADV-1', 4, 100.00, 'PENDING_PAYMENT', 'CHK-ADV-1', 'RESERVED')
                """);
        jdbc.update("""
                INSERT INTO trade_sub_order(id, sub_order_no, order_id, merchant_id, shop_id, shop_name, total_amount, discount_amount, payable_amount, status)
                VALUES(101, 'GM-ADV-1-1', 1, 2001, 3001, 'Shop A', 100.00, 0, 100.00, 'PENDING_PAYMENT')
                """);

        TradeTasks tasks = new TradeTasks(jdbc, 120);
        TradeInternalController controller = new TradeInternalController(jdbc, mock(OrderService.class), tasks, mapper, "fixture");
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("requestId", "req-1");

        assertThatThrownBy(() -> controller.fulfillmentStatus("GM-ADV-1", "SHIPPED", "fixture", req))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("TR40921");
        assertThatThrownBy(() -> controller.fulfillmentStatus("GM-ADV-1", "COMPLETED", "fixture", req))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("TR40922");

        jdbc.update("UPDATE trade_order SET status='PAID', inventory_status='DEDUCTED' WHERE id=1");
        jdbc.update("UPDATE trade_sub_order SET status='PAID' WHERE order_id=1");

        var firstShipped = controller.fulfillmentStatus("GM-ADV-1", "SHIPPED", "fixture", req).data();
        assertThat(firstShipped).containsEntry("orderNo", "GM-ADV-1").containsEntry("status", "SHIPPED").doesNotContainKey("idempotentReplay");

        var replayShipped = controller.fulfillmentStatus("GM-ADV-1", "SHIPPED", "fixture", req).data();
        assertThat(replayShipped).containsEntry("orderNo", "GM-ADV-1").containsEntry("status", "SHIPPED").containsEntry("idempotentReplay", true);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_order_log WHERE order_id=1 AND to_status='SHIPPED'", Integer.class)).isEqualTo(1);

        var firstCompleted = controller.fulfillmentStatus("GM-ADV-1", "COMPLETED", "fixture", req).data();
        assertThat(firstCompleted).containsEntry("orderNo", "GM-ADV-1").containsEntry("status", "COMPLETED").doesNotContainKey("idempotentReplay");

        var replayCompleted = controller.fulfillmentStatus("GM-ADV-1", "COMPLETED", "fixture", req).data();
        assertThat(replayCompleted).containsEntry("orderNo", "GM-ADV-1").containsEntry("status", "COMPLETED").containsEntry("idempotentReplay", true);

        // Late SHIPPED after COMPLETED must replay COMPLETED without regressing order status
        var lateShipped = controller.fulfillmentStatus("GM-ADV-1", "SHIPPED", "fixture", req).data();
        assertThat(lateShipped).containsEntry("orderNo", "GM-ADV-1").containsEntry("status", "COMPLETED").containsEntry("idempotentReplay", true);
        assertThat(jdbc.queryForObject("SELECT status FROM trade_order WHERE id=1", String.class)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT status FROM trade_sub_order WHERE id=101", String.class)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_order_log WHERE order_id=1 AND to_status='COMPLETED'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_compensation_task WHERE task_type='ORDER_SETTLEMENT' AND business_no='GM-ADV-1'", Integer.class)).isEqualTo(1);
    }
}
