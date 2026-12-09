package com.geekmall.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Verifies member-profile deduplication inside a single CheckoutService.preview() call.
 * Baseline before deduplication (git HEAD c81a614): member.profile(userId) was invoked 2 times
 * per preview() when pointsToUse > 0 (once for levelCode, once for pointBalance).
 * After deduplication: member.profile(userId) is invoked exactly 1 time per preview().
 */
class CheckoutServiceMemberDedupTest {
    private MemberClient member;
    private CheckoutService checkoutService;

    @BeforeEach
    void setUp() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:member_dedup_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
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
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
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
                CREATE TABLE event_outbox (
                    id BIGINT PRIMARY KEY, event_id VARCHAR(64), aggregate_type VARCHAR(64), aggregate_id VARCHAR(64),
                    event_type VARCHAR(128), payload_json CLOB, status VARCHAR(32), created_at TIMESTAMP
                );
                """);

        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        ProductSnapshotClient products = mock(ProductSnapshotClient.class);
        InventoryClient inventory = mock(InventoryClient.class);
        MarketingClient marketing = mock(MarketingClient.class);
        member = mock(MemberClient.class);

        when(products.snapshots(List.of(11001L))).thenReturn(List.of(
                new SkuSnapshot(11001L, 5001L, "SKU-11001", new BigDecimal("200.00"), new BigDecimal("240.00"),
                        "ENABLED", "极客耳机", "降噪版", "http://example.com/h.jpg", 2001L, 3001L, "APPROVED", "ON_SALE", "Geek Shop")
        ));
        when(inventory.availability(anyList())).thenReturn(List.of(
                new StockAvailability(2001L, 11001L, 1, 10, true,
                        List.of(new WarehouseAvailability(9001L, "华东主仓", "310000", 10, 10)))
        ));
        when(marketing.quote(eq(4L), any(BigDecimal.class), any())).thenReturn(Map.of(
                "discountAmount", BigDecimal.ZERO,
                "promotionLines", List.of()
        ));
        when(member.profile(4L)).thenReturn(Map.of("levelCode", "GOLD", "pointBalance", 500));
        when(member.address(4L, 81004L)).thenReturn(Map.of(
                "receiver", "极客用户",
                "mobile", "13800000001",
                "regionCode", "310000",
                "detail", "嘉定区极客路 88 号"
        ));

        CartService cartService = new CartService(jdbc, products, inventory, mapper);
        checkoutService = new CheckoutService(jdbc, cartService, products, inventory, marketing, member, mapper,
                new CheckoutAttributionClient("", "", "fixture", "test-analytics-secret"),
                new TradeEventStore(jdbc, mapper), new DataSourceTransactionManager(ds), 900);
    }

    @Test
    void previewWithGoldDiscountAndPointsInvokesMemberProfileOnlyOnce() {
        CheckoutController.PreviewRequest req = new CheckoutController.PreviewRequest(
                null, 81004L, null, null, null, null, "EXPRESS", null, 200,
                "BUY_NOW", new CheckoutController.DirectItemRequest(11001L, 1), null);

        CheckoutPayload payload = checkoutService.preview(4L, req);

        // 200.00 - 10.00 (GOLD 5%) - 2.00 (200 points) = 188.00
        assertThat(payload.discountAmount()).isEqualByComparingTo("12.00");
        assertThat(payload.payableAmount()).isEqualByComparingTo("188.00");
        assertThat(payload.pointsUsed()).isEqualTo(200);

        // Before deduplication: member.profile(4L) was called 2 times; after deduplication: exactly 1 time.
        verify(member, times(1)).address(4L, 81004L);
        verify(member, times(1)).profile(4L);
        verifyNoMoreInteractions(member);
    }
}
