package com.geekmall.marketing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MarketingEdgeCaseTest {
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager txManager;
    private PromotionService promotionService;
    private SeckillInventoryService seckillService;
    private MarketingController marketingController;
    private InternalMarketingController internalController;
    private MockHttpServletRequest request;

    @BeforeEach
    void setUp() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mk_edge_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);
        txManager = new DataSourceTransactionManager(ds);
        jdbc.execute("""
                CREATE TABLE marketing_coupon_template (
                    id BIGINT PRIMARY KEY,
                    name VARCHAR(128) NOT NULL,
                    threshold_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    discount_amount DECIMAL(18,2) NOT NULL,
                    total_qty INT NOT NULL,
                    received_qty INT NOT NULL DEFAULT 0,
                    start_at TIMESTAMP NOT NULL,
                    end_at TIMESTAMP NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP NOT NULL
                );
                CREATE TABLE marketing_user_coupon (
                    id BIGINT PRIMARY KEY,
                    template_id BIGINT NOT NULL,
                    user_id BIGINT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    received_at TIMESTAMP NOT NULL,
                    freeze_order_no VARCHAR(64) NULL,
                    used_order_no VARCHAR(64) NULL,
                    frozen_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    used_at TIMESTAMP NULL,
                    UNIQUE KEY uk_user_coupon(template_id, user_id)
                );
                CREATE TABLE marketing_coupon_reservation (
                    id BIGINT PRIMARY KEY,
                    order_no VARCHAR(64) NOT NULL,
                    user_coupon_id BIGINT NOT NULL,
                    template_id BIGINT NOT NULL,
                    amount DECIMAL(18,2) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    UNIQUE KEY uk_coupon_res_order(order_no)
                );
                CREATE TABLE marketing_coupon_order_lock (
                    order_no VARCHAR(64) NOT NULL PRIMARY KEY,
                    closed BOOLEAN NOT NULL DEFAULT FALSE
                );
                CREATE TABLE marketing_campaign (
                    id BIGINT PRIMARY KEY,
                    campaign_type VARCHAR(32) NOT NULL,
                    name VARCHAR(128) NOT NULL,
                    rule_json VARCHAR(2000) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP NOT NULL
                );
                CREATE TABLE marketing_seckill_session (
                    id BIGINT PRIMARY KEY,
                    session_code VARCHAR(64) NOT NULL,
                    start_at TIMESTAMP NOT NULL,
                    end_at TIMESTAMP NOT NULL,
                    status VARCHAR(32) NOT NULL
                );
                CREATE TABLE marketing_seckill_item (
                    id BIGINT PRIMARY KEY,
                    session_id BIGINT NOT NULL,
                    sku_id BIGINT NOT NULL,
                    price DECIMAL(18,2) NOT NULL,
                    stock_qty INT NOT NULL,
                    reserved_qty BIGINT NOT NULL DEFAULT 0,
                    limit_per_user INT NOT NULL DEFAULT 1,
                    status VARCHAR(32) NOT NULL,
                    warm_status VARCHAR(32) NOT NULL DEFAULT 'COLD',
                    UNIQUE KEY uk_seckill_sku(session_id, sku_id)
                );
                CREATE TABLE marketing_seckill_order (
                    id BIGINT PRIMARY KEY,
                    session_id BIGINT NOT NULL,
                    sku_id BIGINT NOT NULL,
                    user_id BIGINT NOT NULL,
                    quantity INT NOT NULL,
                    request_id VARCHAR(64) NOT NULL,
                    address_id BIGINT NULL,
                    status VARCHAR(32) NOT NULL,
                    trade_order_no VARCHAR(64) NULL,
                    expires_at TIMESTAMP NULL,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    UNIQUE KEY uk_seckill_user(session_id, sku_id, user_id),
                    UNIQUE KEY uk_seckill_request(request_id)
                );
                CREATE TABLE marketing_event_outbox (
                    id BIGINT PRIMARY KEY,
                    event_id VARCHAR(64) NOT NULL,
                    aggregate_type VARCHAR(64) NOT NULL,
                    aggregate_id VARCHAR(64) NOT NULL,
                    event_type VARCHAR(128) NOT NULL,
                    payload_json VARCHAR(4000) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP NOT NULL
                );
                """);
        var mapper = new ObjectMapper();
        promotionService = new PromotionService(jdbc);
        seckillService = new SeckillInventoryService(jdbc, new MarketingEventStore(jdbc, mapper), txManager);
        marketingController = new MarketingController(jdbc, seckillService, txManager);
        internalController = new InternalMarketingController(jdbc, promotionService, seckillService, "internal-secret");
        request = new MockHttpServletRequest();
        request.setAttribute("requestId", "req-mk-1");
    }

    @Test
    void concurrent20RequestsFor5StockEnforcesExactStockLimit() throws Exception {
        jdbc.update("""
                INSERT INTO marketing_seckill_session(id,session_code,start_at,end_at,status)
                VALUES(10,'S-5',DATEADD('MINUTE',-5,CURRENT_TIMESTAMP),DATEADD('MINUTE',30,CURRENT_TIMESTAMP),'ENABLED')
                """);
        jdbc.update("""
                INSERT INTO marketing_seckill_item(id,session_id,sku_id,price,stock_qty,reserved_qty,limit_per_user,status,warm_status)
                VALUES(11,10,11001,99.00,5,0,1,'ENABLED','COLD')
                """);

        List<String> outcomes = concurrent(20, i -> {
            try {
                seckillService.order(10L, 11001L, 1000L + i, 1, 81001L, "req-20-" + i);
                return "QUEUED";
            } catch (BusinessException e) {
                return e.code();
            }
        });

        assertThat(outcomes).filteredOn("QUEUED"::equals).hasSize(5);
        assertThat(outcomes).filteredOn("MK40903"::equals).hasSize(15);
        assertThat(jdbc.queryForObject("SELECT reserved_qty FROM marketing_seckill_item WHERE id=11", Long.class)).isEqualTo(5L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_seckill_order", Integer.class)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_event_outbox", Integer.class)).isEqualTo(5);
    }

    @Test
    void lastCouponRaceAllowsSingleWinnerAndFreezesUsesReleasesCleanly() throws Exception {
        jdbc.update("""
                INSERT INTO marketing_coupon_template(id,name,threshold_amount,discount_amount,total_qty,received_qty,start_at,end_at,status,created_at)
                VALUES(71099,'限量1张券',100.00,20.00,1,0,DATEADD('DAY',-1,CURRENT_TIMESTAMP),DATEADD('DAY',7,CURRENT_TIMESTAMP),'ENABLED',CURRENT_TIMESTAMP)
                """);

        List<String> race = concurrent(10, i -> {
            try {
                AuthPrincipal p = new AuthPrincipal(2000L + i, "u" + i, "mall", null, null, Set.of("USER"), Set.of());
                marketingController.receive(71099L, p, request);
                return "OK";
            } catch (BusinessException e) {
                return e.code();
            }
        });

        assertThat(race).filteredOn("OK"::equals).hasSize(1);
        assertThat(race).filteredOn("MK40901"::equals).hasSize(9);
        assertThat(jdbc.queryForObject("SELECT received_qty FROM marketing_coupon_template WHERE id=71099", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_user_coupon WHERE template_id=71099", Integer.class)).isEqualTo(1);

        long winnerUserId = jdbc.queryForObject("SELECT user_id FROM marketing_user_coupon WHERE template_id=71099", Long.class);
        long userCouponId = jdbc.queryForObject("SELECT id FROM marketing_user_coupon WHERE template_id=71099", Long.class);
        AuthPrincipal winner = new AuthPrincipal(winnerUserId, "winner", "mall", null, null, Set.of("USER"), Set.of());

        // Duplicate receive by winner must fail without inflating received_qty
        assertThatThrownBy(() -> marketingController.receive(71099L, winner, request))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MK40902");
        assertThat(jdbc.queryForObject("SELECT received_qty FROM marketing_coupon_template WHERE id=71099", Integer.class)).isEqualTo(1);

        // Non-owner cannot quote or freeze another user's coupon
        long intruderId = winnerUserId + 999L;
        assertThatThrownBy(() -> promotionService.quote(intruderId, new BigDecimal("200.00"), userCouponId))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MK40905");
        assertThatThrownBy(() -> promotionService.freezeCoupon("GM-INTRUDER", intruderId, userCouponId, new BigDecimal("20.00")))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MK40907");

        // Freeze -> Release -> Re-freeze -> Use
        promotionService.freezeCoupon("GM-C1", winnerUserId, userCouponId, new BigDecimal("20.00"));
        assertThat(jdbc.queryForObject("SELECT status FROM marketing_user_coupon WHERE id=?", String.class, userCouponId))
                .isEqualTo("FROZEN");

        promotionService.settleCoupon("GM-C1", "release");
        assertThat(jdbc.queryForObject("SELECT status FROM marketing_user_coupon WHERE id=?", String.class, userCouponId))
                .isEqualTo("UNUSED");

        // Coupon is reusable after release on a new order, then permanently USED on payment
        promotionService.freezeCoupon("GM-C2", winnerUserId, userCouponId, new BigDecimal("20.00"));
        promotionService.settleCoupon("GM-C2", "use");
        assertThat(jdbc.queryForObject("SELECT status FROM marketing_user_coupon WHERE id=?", String.class, userCouponId))
                .isEqualTo("USED");
        assertThatThrownBy(() -> promotionService.settleCoupon("GM-C2", "release"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MK40908");
    }

    @Test
    void timeoutCloseReleaseAndDuplicateEventsAreIdempotent() {
        jdbc.update("""
                INSERT INTO marketing_coupon_template(id,name,threshold_amount,discount_amount,total_qty,received_qty,start_at,end_at,status,created_at)
                VALUES(71088,'超时与幂等券',50.00,10.00,10,1,DATEADD('DAY',-1,CURRENT_TIMESTAMP),DATEADD('DAY',7,CURRENT_TIMESTAMP),'ENABLED',CURRENT_TIMESTAMP)
                """);
        jdbc.update("""
                INSERT INTO marketing_user_coupon(id,template_id,user_id,status,received_at)
                VALUES(88001,71088,4,'UNUSED',CURRENT_TIMESTAMP)
                """);

        // Timeout-close release before freeze prevents late freeze
        Map<String, Object> close1 = promotionService.settleCoupon("GM-TIMEOUT", "release");
        Map<String, Object> close2 = promotionService.settleCoupon("GM-TIMEOUT", "release");
        assertThat(close1).containsEntry("status", "RELEASED");
        assertThat(close2).containsEntry("status", "RELEASED").containsEntry("idempotentReplay", true);
        assertThatThrownBy(() -> promotionService.freezeCoupon("GM-TIMEOUT", 4L, 88001L, new BigDecimal("10.00")))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MK40909");

        // Duplicate freeze/use/release reconciliation
        Map<String, Object> f1 = promotionService.freezeCoupon("GM-DUP", 4L, 88001L, new BigDecimal("10.00"));
        Map<String, Object> f2 = promotionService.freezeCoupon("GM-DUP", 4L, 88001L, new BigDecimal("10.00"));
        assertThat(f1).containsEntry("idempotentReplay", false);
        assertThat(f2).containsEntry("idempotentReplay", true);
        Map<String, Object> u1 = promotionService.settleCoupon("GM-DUP", "use");
        Map<String, Object> u2 = promotionService.settleCoupon("GM-DUP", "use");
        assertThat(u1).containsEntry("status", "USED").containsEntry("idempotentReplay", false);
        assertThat(u2).containsEntry("status", "USED").containsEntry("idempotentReplay", true);

        // Duplicate seckill release & markCreated reconciliation
        jdbc.update("""
                INSERT INTO marketing_seckill_session(id,session_code,start_at,end_at,status)
                VALUES(20,'S-DUP',DATEADD('MINUTE',-5,CURRENT_TIMESTAMP),DATEADD('MINUTE',30,CURRENT_TIMESTAMP),'ENABLED')
                """);
        jdbc.update("""
                INSERT INTO marketing_seckill_item(id,session_id,sku_id,price,stock_qty,reserved_qty,limit_per_user,status,warm_status)
                VALUES(21,20,12001,50.00,5,0,1,'ENABLED','COLD')
                """);
        var admission = seckillService.order(20L, 12001L, 4L, 1, 81004L, "sk-dup-1");
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            internalController.markCreated("internal-secret", admission.id(), "SK-TRADE-1");
            internalController.markCreated("internal-secret", admission.id(), "SK-TRADE-1");
        });
        seckillService.release(20L, 12001L, 4L, 1);
        seckillService.release(20L, 12001L, 4L, 1);
        assertThat(jdbc.queryForObject("SELECT reserved_qty FROM marketing_seckill_item WHERE id=21", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM marketing_seckill_order WHERE id=?", String.class, admission.id()))
                .isEqualTo("RELEASED");
    }

    private static <T> List<T> concurrent(int count, IntFunction<T> call) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(count)) {
            var pending = IntStream.range(0, count).mapToObj(i -> pool.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                return call.apply(i);
            })).toList();
            start.countDown();
            var out = new ArrayList<T>();
            for (var f : pending) out.add(f.get(20, TimeUnit.SECONDS));
            return out;
        }
    }
}
