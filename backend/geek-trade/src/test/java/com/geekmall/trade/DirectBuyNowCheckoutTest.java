package com.geekmall.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AnalyticsActorKeys;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DirectBuyNowCheckoutTest {
    private static final String SESSION = "89b993e4-c099-4dff-8578-1d840af717fe";
    private static final String ANALYTICS_SECRET = "test-analytics-secret";
    private HikariDataSource pool;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager txManager;
    private ObjectMapper mapper;
    private ProductSnapshotClient products;
    private InventoryClient inventory;
    private MarketingClient marketing;
    private MemberClient member;
    private CartService cartService;
    private CheckoutService checkoutService;
    private OrderService orderService;
    private PaymentService paymentService;
    private CheckoutAttributionClient attributionClient;

    @BeforeEach
    void setUp() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:buy_now_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setMaximumPoolSize(1);
        pool = new HikariDataSource(config);
        jdbc = new JdbcTemplate(pool);
        txManager = new DataSourceTransactionManager(pool);
        new TradeApplication().tradeJdbcTransactions().customize(txManager);
        mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        jdbc.execute("""
                CREATE TABLE trade_cart_item (
                    id BIGINT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    shop_id BIGINT NOT NULL,
                    merchant_id BIGINT NOT NULL,
                    spu_id BIGINT NOT NULL,
                    sku_id BIGINT NOT NULL,
                    quantity INT NOT NULL,
                    selected BOOLEAN NOT NULL DEFAULT TRUE,
                    added_price DECIMAL(18,2) NOT NULL,
                    title_snapshot VARCHAR(255) NOT NULL,
                    sku_snapshot VARCHAR(2000) NOT NULL,
                    cover_url VARCHAR(500) NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_cart_user_sku(user_id, sku_id)
                );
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
                    consumed_at TIMESTAMP NULL,
                    preview_id VARCHAR(36), actor_key VARCHAR(46), session_key VARCHAR(36),
                    ai_turn_id VARCHAR(255), exposure_id VARCHAR(255)
                );
                CREATE TABLE trade_idempotency (
                    idempotency_key VARCHAR(96) NOT NULL,
                    user_id BIGINT NOT NULL,
                    business_type VARCHAR(32) NOT NULL,
                    request_hash VARCHAR(64) NOT NULL,
                    result_ref VARCHAR(64) NOT NULL,
                    expires_at TIMESTAMP NOT NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY(idempotency_key, user_id, business_type)
                );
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
                    closed_at TIMESTAMP NULL,
                    preview_id VARCHAR(36), actor_key VARCHAR(46), session_key VARCHAR(36),
                    ai_turn_id VARCHAR(255), exposure_id VARCHAR(255)
                );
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
                );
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
                );
                CREATE TABLE trade_order_address (
                    order_id BIGINT PRIMARY KEY,
                    address_id BIGINT NULL,
                    receiver VARCHAR(96) NOT NULL,
                    mobile VARCHAR(32) NOT NULL,
                    region_code VARCHAR(32) NOT NULL,
                    detail VARCHAR(255) NOT NULL
                );
                CREATE TABLE trade_order_discount (
                    id BIGINT PRIMARY KEY,
                    order_id BIGINT NOT NULL,
                    order_item_id BIGINT NULL,
                    discount_type VARCHAR(64) NOT NULL,
                    source_id VARCHAR(64) NULL,
                    amount DECIMAL(18,2) NOT NULL,
                    snapshot_json VARCHAR(1000) NOT NULL
                );
                CREATE TABLE trade_discount_reservation (
                    id BIGINT PRIMARY KEY,
                    order_id BIGINT NOT NULL,
                    source_type VARCHAR(64) NOT NULL,
                    source_id VARCHAR(64) NOT NULL,
                    amount DECIMAL(18,2) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                );
                CREATE TABLE trade_fulfillment_plan (
                    id BIGINT PRIMARY KEY,
                    order_id BIGINT NOT NULL,
                    sub_order_id BIGINT NOT NULL,
                    warehouse_id BIGINT NOT NULL,
                    sku_id BIGINT NOT NULL,
                    quantity INT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    UNIQUE KEY uk_fulfillment_plan(order_id, warehouse_id, sku_id)
                );
                CREATE TABLE trade_order_timeout (
                    id BIGINT PRIMARY KEY,
                    order_id BIGINT NOT NULL,
                    timeout_type VARCHAR(32) NOT NULL,
                    execute_at TIMESTAMP NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    retry_count INT NOT NULL DEFAULT 0,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_order_timeout(order_id, timeout_type)
                );
                CREATE TABLE trade_order_log (
                    id BIGINT PRIMARY KEY,
                    order_id BIGINT NOT NULL,
                    from_status VARCHAR(32) NULL,
                    to_status VARCHAR(32) NOT NULL,
                    operator_type VARCHAR(32) NOT NULL,
                    operator_id BIGINT NOT NULL,
                    detail VARCHAR(500) NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                );
                CREATE TABLE event_outbox (
                    id BIGINT PRIMARY KEY,
                    event_id VARCHAR(64) NOT NULL,
                    aggregate_type VARCHAR(64) NOT NULL,
                    aggregate_id VARCHAR(64) NOT NULL,
                    event_type VARCHAR(128) NOT NULL,
                    payload_json VARCHAR(4000) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                );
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
                );
                CREATE TABLE trade_payment (
                    id BIGINT PRIMARY KEY,
                    payment_no VARCHAR(64) NOT NULL,
                    order_id BIGINT NOT NULL,
                    user_id BIGINT NOT NULL,
                    channel VARCHAR(32) NOT NULL,
                    merchant_no VARCHAR(64) NOT NULL,
                    amount DECIMAL(18,2) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    channel_trade_no VARCHAR(96) NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    paid_at TIMESTAMP NULL
                );
                CREATE TABLE trade_payment_callback (
                    id BIGINT PRIMARY KEY,
                    channel VARCHAR(32) NOT NULL,
                    callback_id VARCHAR(96) NOT NULL,
                    payload_hash VARCHAR(64) NOT NULL,
                    payment_no VARCHAR(64) NOT NULL,
                    process_status VARCHAR(32) NOT NULL,
                    detail VARCHAR(500) NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    processed_at TIMESTAMP NULL,
                    UNIQUE KEY uk_payment_callback(channel, callback_id)
                );
                CREATE TABLE trade_late_payment_return (
                    payment_no VARCHAR(64) PRIMARY KEY,
                    order_no VARCHAR(64) NOT NULL,
                    channel VARCHAR(32) NOT NULL,
                    channel_trade_no VARCHAR(96) NOT NULL,
                    amount DECIMAL(18,2) NOT NULL,
                    return_no VARCHAR(64) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    channel_return_no VARCHAR(96) NULL,
                    retry_count INT DEFAULT 0,
                    last_error VARCHAR(500) NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    succeeded_at TIMESTAMP NULL
                );
                CREATE TABLE trade_simulated_payment_return (
                    payment_no VARCHAR(64) PRIMARY KEY,
                    channel_trade_no VARCHAR(96) NOT NULL,
                    amount DECIMAL(18,2) NOT NULL,
                    channel_return_no VARCHAR(96) NOT NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                );
                CREATE TABLE trade_refund (
                    id BIGINT PRIMARY KEY,
                    refund_no VARCHAR(64) NOT NULL,
                    payment_id BIGINT NOT NULL,
                    order_id BIGINT NOT NULL,
                    order_item_id BIGINT NOT NULL,
                    aftersale_id VARCHAR(64) UNIQUE NOT NULL,
                    quantity INT NOT NULL,
                    amount DECIMAL(18,2) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    channel_refund_no VARCHAR(96) NULL,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    succeeded_at TIMESTAMP NULL
                );
                """);

        products = mock(ProductSnapshotClient.class);
        inventory = mock(InventoryClient.class);
        marketing = mock(MarketingClient.class);
        member = mock(MemberClient.class);

        SkuSnapshot skuX = new SkuSnapshot(11001L, 5001L, "SKU-X", new BigDecimal("100.00"), new BigDecimal("120.00"),
                "ENABLED", "极客机械键盘", "无线三模", "http://example.com/k.jpg", 2001L, 3001L, "APPROVED", "ON_SALE", "Geek Shop");
        when(products.snapshots(List.of(11001L))).thenReturn(List.of(skuX));
        when(inventory.availability(anyList())).thenReturn(List.of(
                new StockAvailability(2001L, 11001L, 1, 10, true,
                        List.of(new WarehouseAvailability(9001L, "华东主仓", "310000", 10, 10)))
        ));
        when(member.profile(4L)).thenReturn(Map.of("levelCode", "GOLD", "pointBalance", 500));
        when(member.address(4L, 81004L)).thenReturn(Map.of(
                "receiver", "张三",
                "mobile", "13800138000",
                "regionCode", "310000",
                "detail", "张江高科技园区 88 号"
        ));
        when(marketing.quote(eq(4L), any(BigDecimal.class), any())).thenReturn(Map.of(
                "discountAmount", new BigDecimal("10.00"),
                "promotionLines", List.of(Map.of("type", "COUPON", "sourceId", "7001", "label", "满90减10", "amount", new BigDecimal("10.00")))
        ));
        when(inventory.reserve(anyLong(), anyString(), anyString(), any(), anyList())).thenAnswer(inv -> List.of(
                new StockAllocation("RES-1", inv.getArgument(0), inv.getArgument(1), 2001L, 9001L, 11001L, 1, "RESERVED", inv.getArgument(3))
        ));

        TradeTasks tasks = new TradeTasks(jdbc, 120);
        TradeEventStore events = new TradeEventStore(jdbc, mapper);
        cartService = spy(new CartService(jdbc, products, inventory, mapper));
        attributionClient = spy(new CheckoutAttributionClient("", "", "fixture", ANALYTICS_SECRET));
        var checkout = new CheckoutService(jdbc, cartService, products, inventory, marketing, member, mapper,
                attributionClient, events, txManager, 900);
        var proxy = new ProxyFactory(checkout);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(txManager, new AnnotationTransactionAttributeSource(false)));
        checkoutService = (CheckoutService) proxy.getProxy();
        orderService = new OrderService(jdbc, checkoutService, inventory, events, mapper, txManager, marketing, member, tasks, 1800);
        paymentService = new PaymentService(jdbc, txManager, new UnavailableRealPaymentAdapters(List.of(new SimulatedPaymentChannelAdapter(jdbc))),
                inventory, events, tasks, "GEEK-MALL", "secret");
    }

    @AfterEach
    void closePool() {
        if (pool != null) pool.close();
    }

    @Test
    void delayedProductSnapshotHoldsZeroConnectionsAndKeepsTheCapturedCartSelection() throws Exception {
        cartService.add(4L, new CartController.AddItem(11001L, 2));
        long cartItemId = jdbc.queryForObject("SELECT id FROM trade_cart_item", Long.class);
        var request = new CheckoutController.PreviewRequest(List.of(cartItemId), 81004L, null, null,
                null, null, "EXPRESS", null, 0);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        List<SkuSnapshot> capturedSkus = products.snapshots(List.of(11001L));
        when(products.snapshots(List.of(11001L))).thenAnswer(call -> {
            try {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(TransactionSynchronizationManager.hasResource(pool)).isFalse();
            } finally {
                reached.countDown();
            }
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return capturedSkus;
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var preview = executor.submit(() -> checkoutService.preview(4L, request));
            Instant releasedAt;
            try {
                assertThat(reached.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_checkout_snapshot", Integer.class)).isZero();
                jdbc.update("UPDATE trade_cart_item SET quantity=3 WHERE id=?", cartItemId);
                releasedAt = Instant.now();
            } finally {
                release.countDown();
            }
            CheckoutPayload result = preview.get(5, TimeUnit.SECONDS);
            assertThat(result.items().getFirst().quantity()).isEqualTo(2);
            verify(cartService, times(1)).selectedRows(4L, List.of(cartItemId));
            Instant createdAt = jdbc.queryForObject("SELECT created_at FROM trade_checkout_snapshot", Timestamp.class).toInstant();
            assertThat(createdAt).isAfterOrEqualTo(releasedAt.truncatedTo(ChronoUnit.MILLIS));
            assertThat(result.expiresAt()).isEqualTo(createdAt.plusSeconds(900));
            assertThat(checkoutService.preview(4L, request).items().getFirst().quantity()).isEqualTo(3);
        }
    }

    @Test
    void previewRejectsAnAmbientTransactionAndRollsBackWhenTheOutboxInsertFails() {
        var request = directRequest(null);
        assertThatThrownBy(() -> new TransactionTemplate(txManager)
                .execute(status -> checkoutService.preview(4L, request, SESSION)))
                .isInstanceOf(IllegalTransactionStateException.class);
        verify(member, never()).address(4L, 81004L);

        jdbc.execute("ALTER TABLE event_outbox ADD CONSTRAINT reject_preview CHECK (event_type <> 'trade.checkout.previewed.v1')");
        assertThatThrownBy(() -> checkoutService.preview(4L, request, SESSION))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_checkout_snapshot", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_outbox", Integer.class)).isZero();
        verify(cartService, never()).selectedRows(4L, null);
    }

    @Test
    void paymentUsesOnlyTheConsumedSnapshotsAttributionAndEmitsOneConversion() throws Exception {
        var refs = new CheckoutController.AttributionRequest("TURN1", "UNVERIFIED");
        String actorKey = AnalyticsActorKeys.user(ANALYTICS_SECRET.getBytes(StandardCharsets.UTF_8), 4L);
        when(attributionClient.verify(4L, SESSION, refs)).thenReturn(
                new CheckoutAttribution("preview-1", actorKey, SESSION, "TURN1", null));
        CheckoutPayload preview = checkoutService.preview(4L, directRequest(refs), SESSION);
        checkoutService.preview(4L, directRequest(null), null);
        JsonNode previewEvent = mapper.readTree(jdbc.queryForObject("""
                SELECT payload_json FROM event_outbox WHERE event_type='trade.checkout.previewed.v1' AND aggregate_id='preview-1'
                """, String.class));
        JsonNode telemetry = previewEvent.path("payload");
        assertThat(previewEvent.path("aggregateId").asText()).isEqualTo("preview-1").isNotEqualTo(preview.checkoutToken());
        assertThat(telemetry).isEqualTo(mapper.readTree("""
                {"previewId":"preview-1","actorKey":"%s","sessionKey":"%s","checkoutSource":"BUY_NOW","source":"LIVE","aiTurnId":"TURN1"}
                """.formatted(actorKey, SESSION)));
        assertThat(mapper.readTree(jdbc.queryForObject("""
                SELECT payload_json FROM event_outbox WHERE event_type='trade.checkout.previewed.v1' AND aggregate_id<>'preview-1'
                """, String.class)).path("payload").path("sessionKey").isNull()).isTrue();
        Map<String, Object> order = orderService.create(4L,
                new OrderController.CreateOrder(preview.checkoutToken(), 81004L, Map.of()), "attributed-order");
        var pay = paymentService.create(4L, new PaymentController.CreatePayment((String) order.get("orderNo"), "SIMULATED"));
        String paymentNo = (String) pay.get("paymentNo");
        paymentService.simulate(4L, paymentNo);
        paymentService.simulate(4L, paymentNo);

        JsonNode paymentEvent = mapper.readTree(jdbc.queryForObject("""
                SELECT payload_json FROM event_outbox WHERE event_type='payment.payment.succeeded.v1' AND aggregate_id=?
                """, String.class, paymentNo));
        JsonNode payment = paymentEvent.path("payload");
        assertThat(payment.path("orderNo").asText()).isEqualTo(order.get("orderNo"));
        assertThat(payment.path("channel").asText()).isEqualTo("SIMULATED");
        assertThat(payment.path("amount").decimalValue()).isEqualByComparingTo("85.00");
        assertThat(payment.path("attribution")).isEqualTo(mapper.readTree("""
                {"previewId":"preview-1","actorKey":"%s","sessionKey":"%s","source":"LIVE","aiTurnId":"TURN1"}
                """.formatted(actorKey, SESSION)));
    }

    private static CheckoutController.PreviewRequest directRequest(CheckoutController.AttributionRequest refs) {
        return new CheckoutController.PreviewRequest(null, 81004L, null, null, null, null, "EXPRESS", null, 0,
                "BUY_NOW", new CheckoutController.DirectItemRequest(11001L, 1), null, refs);
    }

    @Test
    void buyNowDoesNotReadOrMutateCartAndCancelLeavesCartIntact() {
        // Cart already has 2 of SKU 11001
        cartService.add(4L, new CartController.AddItem(11001L, 2));
        assertThat(jdbc.queryForObject("SELECT quantity FROM trade_cart_item WHERE user_id=4 AND sku_id=11001", Integer.class)).isEqualTo(2);

        CheckoutController.PreviewRequest req = new CheckoutController.PreviewRequest(
                null, 81004L, null, null, null, null, "EXPRESS", 7001L, 200,
                "BUY_NOW", new CheckoutController.DirectItemRequest(11001L, 1), null);
        CheckoutPayload preview = checkoutService.preview(4L, req);

        assertThat(preview.source()).isEqualTo("BUY_NOW");
        assertThat(preview.items()).singleElement().satisfies(item -> {
            assertThat(item.cartItemId()).isZero();
            assertThat(item.skuId()).isEqualTo(11001L);
            assertThat(item.quantity()).isEqualTo(1);
            assertThat(item.unitPrice()).isEqualByComparingTo("100.00");
        });
        // 100.00 - 5.00 (GOLD 5%) - 10.00 (COUPON) - 2.00 (200 points) = 83.00
        assertThat(preview.totalAmount()).isEqualByComparingTo("100.00");
        assertThat(preview.discountAmount()).isEqualByComparingTo("17.00");
        assertThat(preview.payableAmount()).isEqualByComparingTo("83.00");
        assertThat(preview.address()).isEqualTo(new CheckoutAddress(81004L, "张三", "13800138000", "310000", "张江高科技园区 88 号"));

        // Double-click / retry with same Idempotency-Key creates exactly 1 order + 1 inventory reserve
        OrderController.CreateOrder createBody = new OrderController.CreateOrder(preview.checkoutToken(), 81004L, Map.of());
        Map<String, Object> first = orderService.create(4L, createBody, "idem-buy-now-1");
        Map<String, Object> retry = orderService.create(4L, createBody, "idem-buy-now-1");
        String orderNo = String.valueOf(first.get("orderNo"));
        assertThat(retry.get("orderNo")).isEqualTo(orderNo);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_order WHERE user_id=4", Integer.class)).isEqualTo(1);
        verify(inventory, times(1)).reserve(anyLong(), eq(orderNo), eq("310000"), any(), anyList());

        // Cart still has quantity 2 after order activation
        assertThat(jdbc.queryForObject("SELECT quantity FROM trade_cart_item WHERE user_id=4 AND sku_id=11001", Integer.class)).isEqualTo(2);

        // Cancel order -> cart still has 2
        orderService.cancel(4L, orderNo, "USER");
        assertThat(jdbc.queryForObject("SELECT quantity FROM trade_cart_item WHERE user_id=4 AND sku_id=11001", Integer.class)).isEqualTo(2);
    }

    @Test
    void cartPreviewDefaultSourceIsBackwardCompatible() {
        cartService.add(4L, new CartController.AddItem(11001L, 2));
        CheckoutController.PreviewRequest legacyReq = new CheckoutController.PreviewRequest(
                List.of(), 81004L, null, null, null, null, "STANDARD", null, null);
        CheckoutPayload preview = checkoutService.preview(4L, legacyReq);
        assertThat(preview.source()).isEqualTo("CART");
        assertThat(preview.items()).singleElement().satisfies(item -> {
            assertThat(item.cartItemId()).isPositive();
            assertThat(item.quantity()).isEqualTo(2);
        });
    }

    @Test
    void buyNowHandlesStockInsufficientExpiredCouponAndInsufficientPoints() {
        CheckoutController.PreviewRequest expiredCouponReq = new CheckoutController.PreviewRequest(
                null, 81004L, null, null, null, null, "EXPRESS", 9999L, 0,
                "BUY_NOW", new CheckoutController.DirectItemRequest(11001L, 1), null);
        when(marketing.quote(eq(4L), any(BigDecimal.class), eq(9999L)))
                .thenThrow(new BusinessException("MK40905", "优惠券不可用"));
        assertThatThrownBy(() -> checkoutService.preview(4L, expiredCouponReq))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MK40905");

        CheckoutController.PreviewRequest tooManyPointsReq = new CheckoutController.PreviewRequest(
                null, 81004L, null, null, null, null, "EXPRESS", null, 1000,
                "BUY_NOW", new CheckoutController.DirectItemRequest(11001L, 1), null);
        assertThatThrownBy(() -> checkoutService.preview(4L, tooManyPointsReq))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("TR40910");

        when(inventory.availability(anyList())).thenReturn(List.of(
                new StockAvailability(2001L, 11001L, 5, 2, false, List.of())
        ));
        CheckoutController.PreviewRequest stockShortReq = new CheckoutController.PreviewRequest(
                null, 81004L, null, null, null, null, "EXPRESS", null, null,
                "BUY_NOW", null, List.of(new CheckoutController.DirectItemRequest(11001L, 5)));
        assertThatThrownBy(() -> checkoutService.preview(4L, stockShortReq))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("TR40902");

        when(products.snapshots(List.of(11001L))).thenReturn(List.of(
                new SkuSnapshot(11001L, 5001L, "SKU-X", new BigDecimal("100.00"), new BigDecimal("120.00"),
                        "ENABLED", "极客机械键盘", "无线三模", "http://example.com/k.jpg", 2001L, 3001L, "APPROVED", "OFF_SALE", "Geek Shop")
        ));
        CheckoutController.PreviewRequest offSaleReq = new CheckoutController.PreviewRequest(
                null, 81004L, null, null, null, null, "EXPRESS", null, null,
                "BUY_NOW", new CheckoutController.DirectItemRequest(11001L, 1), null);
        assertThatThrownBy(() -> checkoutService.preview(4L, offSaleReq))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("TR40903");
    }

    @Test
    void buyNowPaymentRetryProducesSingleSideEffectAndExposesRemainingRefundableOnDetail() {
        cartService.add(4L, new CartController.AddItem(11001L, 2));
        CheckoutController.PreviewRequest req = new CheckoutController.PreviewRequest(
                null, 81004L, null, null, null, null, "EXPRESS", null, 0,
                "BUY_NOW", new CheckoutController.DirectItemRequest(11001L, 1), null);
        CheckoutPayload preview = checkoutService.preview(4L, req);
        Map<String, Object> order = orderService.create(4L,
                new OrderController.CreateOrder(preview.checkoutToken(), 81004L, Map.of()), "idem-pay-once-1");
        String orderNo = String.valueOf(order.get("orderNo"));

        Map<String, Object> pay = paymentService.create(4L, new PaymentController.CreatePayment(orderNo, "SIMULATED"));
        String paymentNo = String.valueOf(pay.get("paymentNo"));

        Map<String, Object> firstPay = paymentService.simulate(4L, paymentNo);
        Map<String, Object> retryPay = paymentService.simulate(4L, paymentNo);
        assertThat(firstPay).containsEntry("status", "SUCCESS").containsEntry("idempotentReplay", false);
        assertThat(retryPay).containsEntry("status", "SUCCESS").containsEntry("idempotentReplay", true);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_compensation_task WHERE business_no=? AND task_type='DEDUCT_STOCK'",
                Integer.class, orderNo)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT quantity FROM trade_cart_item WHERE user_id=4 AND sku_id=11001", Integer.class)).isEqualTo(2);

        Map<String, Object> detail = orderService.detail(4L, orderNo);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subOrders = (List<Map<String, Object>>) detail.get("subOrders");
        @SuppressWarnings("unchecked")
        Map<String, Object> item = ((List<Map<String, Object>>) subOrders.getFirst().get("items")).getFirst();
        assertThat(item.get("remainingRefundableQty")).isEqualTo(1);
        assertThat((BigDecimal) item.get("remainingRefundableAmount")).isEqualByComparingTo("85.00");
    }

    @Test
    void buyNowOrderCancelWithLatePaymentTriggersReturnRecovery() {
        CheckoutController.PreviewRequest req = new CheckoutController.PreviewRequest(
                null, 81004L, null, null, null, null, "EXPRESS", null, 0,
                "BUY_NOW", new CheckoutController.DirectItemRequest(11001L, 1), null);
        CheckoutPayload preview = checkoutService.preview(4L, req);
        Map<String, Object> order = orderService.create(4L,
                new OrderController.CreateOrder(preview.checkoutToken(), 81004L, Map.of()), "idem-late-1");
        String orderNo = String.valueOf(order.get("orderNo"));

        Map<String, Object> pay = paymentService.create(4L, new PaymentController.CreatePayment(orderNo, "SIMULATED"));
        String paymentNo = String.valueOf(pay.get("paymentNo"));

        orderService.cancel(4L, orderNo, "USER");
        // Late payment callback arrives after order is already cancelled
        Map<String, Object> cb = paymentService.simulate(4L, paymentNo);
        assertThat(cb).containsEntry("status", "RETURN_PENDING");

        paymentService.returnLatePayment(paymentNo);
        Map<String, Object> paymentAfter = paymentService.payment(4L, paymentNo);
        assertThat(paymentAfter).containsEntry("status", "LATE_RETURNED");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM event_outbox WHERE event_type='payment.payment.succeeded.v1'
                """, Integer.class)).isZero();
    }
}
