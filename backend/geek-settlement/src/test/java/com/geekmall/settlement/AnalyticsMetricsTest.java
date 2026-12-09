package com.geekmall.settlement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.TenantContext;
import com.geekmall.common.web.ServiceErrorHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AnalyticsMetricsTest {
    private static final String INTERNAL_KEY = "test-internal-key";
    private static final ZoneId BIZ_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-08T02:05:00Z"), BIZ_ZONE); // 2026-12-08 10:05:00+08:00
    private static final AuthPrincipal MERCHANT_A =
            new AuthPrincipal(21L, "merchant_a", "BACKOFFICE", 2001L, 3001L, Set.of("MERCHANT"), Set.of());
    private static final AuthPrincipal MERCHANT_B =
            new AuthPrincipal(22L, "merchant_b", "BACKOFFICE", 2002L, 3002L, Set.of("MERCHANT"), Set.of());

    private JdbcTemplate jdbc;
    private MockMvc mockMvc;
    private ObjectMapper mapper;
    private AnalyticsDailyCarryJob carryJob;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:settlement_metrics_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE settlement_commission_rule (
                    id BIGINT PRIMARY KEY,
                    merchant_id BIGINT NULL,
                    category_id BIGINT NULL,
                    rate DECIMAL(8,4) NOT NULL,
                    start_at TIMESTAMP(3) NOT NULL,
                    end_at TIMESTAMP(3) NULL,
                    status VARCHAR(32) NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE settlement_pending_item (
                    id BIGINT PRIMARY KEY,
                    merchant_id BIGINT NOT NULL,
                    user_id BIGINT NULL,
                    order_no VARCHAR(64) NOT NULL,
                    order_item_id BIGINT NOT NULL UNIQUE,
                    income DECIMAL(18,2) NOT NULL,
                    commission DECIMAL(18,2) NOT NULL,
                    refund_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    status VARCHAR(32) NOT NULL,
                    metric_date DATE NULL,
                    data_source VARCHAR(16) NOT NULL DEFAULT 'LIVE',
                    settle_at TIMESTAMP(3) NULL,
                    created_at TIMESTAMP(3) NOT NULL,
                    updated_at TIMESTAMP(3) NOT NULL
                )
                """);
        jdbc.execute("CREATE TABLE settlement_order_item_lock (order_item_id BIGINT PRIMARY KEY)");
        jdbc.execute("""
                CREATE TABLE settlement_refund_application (
                    refund_no VARCHAR(64) PRIMARY KEY,
                    order_item_id BIGINT NOT NULL,
                    amount DECIMAL(18,2) NOT NULL,
                    aftersale_no VARCHAR(64) NULL,
                    metric_date DATE NULL,
                    data_source VARCHAR(16) NOT NULL DEFAULT 'LIVE',
                    created_at TIMESTAMP(3) NOT NULL,
                    UNIQUE (aftersale_no, order_item_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE analytics_metric_daily (
                    id BIGINT PRIMARY KEY,
                    metric_date DATE NOT NULL,
                    metric_code VARCHAR(64) NOT NULL,
                    dimension VARCHAR(64) NOT NULL DEFAULT 'ALL',
                    data_source VARCHAR(16) NOT NULL DEFAULT 'LIVE',
                    metric_value DECIMAL(18,4) NOT NULL,
                    updated_at TIMESTAMP(3) NOT NULL,
                    UNIQUE (metric_date, metric_code, dimension, data_source)
                )
                """);
        jdbc.update("""
                INSERT INTO settlement_commission_rule(id,merchant_id,category_id,rate,start_at,end_at,status)
                VALUES(92001,NULL,NULL,0.0500,CURRENT_TIMESTAMP,NULL,'ENABLED')
                """);

        mapper = new ObjectMapper();
        carryJob = new AnalyticsDailyCarryJob(jdbc, FIXED_CLOCK);
        var controller = new SettlementController(jdbc, mapper, carryJob, INTERNAL_KEY, new BigDecimal("0.05"), FIXED_CLOCK);

        HandlerMethodArgumentResolver principalResolver = new HandlerMethodArgumentResolver() {
            @Override
            public boolean supportsParameter(MethodParameter parameter) {
                return parameter.hasParameterAnnotation(AuthenticationPrincipal.class)
                        && AuthPrincipal.class.isAssignableFrom(parameter.getParameterType());
            }

            @Override
            public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                          NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
                return MERCHANT_A;
            }
        };

        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ServiceErrorHandler())
                .setCustomArgumentResolvers(principalResolver)
                .build();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void historicalExperiment4_carryForwardDoesNotPolluteToday_andOrdersLinesUsersCountDistinctly() throws Exception {
        LocalDate today = LocalDate.now(FIXED_CLOCK.withZone(BIZ_ZONE));
        LocalDate yesterday = today.minusDays(1);

        // Yesterday had ORDER_COUNT = 7; today is initially empty
        jdbc.update("""
                INSERT INTO analytics_metric_daily(id, metric_date, metric_code, dimension, data_source, metric_value, updated_at)
                VALUES(1, ?, 'ORDER_COUNT', 'ALL', 'LIVE', 7, CURRENT_TIMESTAMP)
                """, Date.valueOf(yesterday));

        // Carry-forward job runs on empty today -> must NOT copy 7 into today's actuals!
        int inserted = carryJob.runOnce();
        assertThat(inserted).isEqualTo(0);
        Integer todayRowsBefore = jdbc.queryForObject(
                "SELECT COUNT(*) FROM analytics_metric_daily WHERE metric_date=? AND data_source='LIVE'",
                Integer.class, Date.valueOf(today));
        assertThat(todayRowsBefore).isEqualTo(0);

        // Settle 1 new order with 2 lines + 1 replayed line
        for (long itemId : new long[]{8001L, 8002L, 8001L}) {
            mockMvc.perform(post("/api/v1/internal/settlement/order-completed")
                            .header("X-Internal-Key", INTERNAL_KEY)
                            .requestAttr("requestId", "req-" + itemId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(Map.of(
                                    "merchantId", 2001L,
                                    "userId", 5001L,
                                    "orderNo", "GM-EXP4-1",
                                    "orderItemId", itemId,
                                    "income", itemId == 8001L ? new BigDecimal("100.00") : new BigDecimal("200.00")
                            ))))
                    .andExpect(status().isOk());
        }

        String res = mockMvc.perform(get("/api/v1/admin/analytics/dashboard").requestAttr("requestId", "req-dash"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode data = mapper.readTree(res).path("data");

        assertThat(data.path("carryForward").asBoolean()).isFalse();
        assertThat(data.path("dataSource").asText()).isEqualTo("LIVE");
        assertThat(data.path("timezone").asText()).isEqualTo("Asia/Shanghai");
        assertThat(data.path("overview").path("ORDER_COUNT").asInt()).isEqualTo(1);
        assertThat(data.path("overview").path("SETTLEMENT_LINE_COUNT").asInt()).isEqualTo(2);
        assertThat(data.path("overview").path("PAID_USERS").asInt()).isEqualTo(1);
        assertThat(data.path("overview").path("PAID_USERS").asInt())
                .isLessThanOrEqualTo(data.path("overview").path("ORDER_COUNT").asInt());
        assertThat(data.path("overview").path("GMV").decimalValue()).isEqualByComparingTo("300.00");
        assertThat(data.path("overview").path("PAYABLE_AMOUNT").decimalValue()).isEqualByComparingTo("285.00");
        assertThat(data.path("referenceDate").asText()).isEqualTo(yesterday.toString());
        assertThat(data.path("referenceOverview").path("ORDER_COUNT").asInt()).isEqualTo(7);

        // Recompute directly from detail table
        Integer recomputedOrders = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT order_no) FROM settlement_pending_item WHERE data_source='LIVE' AND metric_date=?",
                Integer.class, Date.valueOf(today));
        Integer recomputedLines = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT order_item_id) FROM settlement_pending_item WHERE data_source='LIVE' AND metric_date=?",
                Integer.class, Date.valueOf(today));
        assertThat(recomputedOrders).isEqualTo(1);
        assertThat(recomputedLines).isEqualTo(2);
    }

    @Test
    void crossMerchantOrder_platformOrderCountIsOne_whilePerMerchantCountsSumToTwo() throws Exception {
        mockMvc.perform(post("/api/v1/internal/settlement/order-completed")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-cm-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "merchantId", 2001L,
                                "userId", 6001L,
                                "orderNo", "GM-CROSS-1",
                                "orderItemId", 8101L,
                                "income", new BigDecimal("120.00")
                        ))))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/internal/settlement/order-completed")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-cm-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "merchantId", 2002L,
                                "userId", 6001L,
                                "orderNo", "GM-CROSS-1",
                                "orderItemId", 8102L,
                                "income", new BigDecimal("80.00")
                        ))))
                .andExpect(status().isOk());

        JsonNode platform = mapper.readTree(mockMvc.perform(get("/api/v1/admin/analytics/dashboard")
                        .requestAttr("requestId", "req-plat"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("overview");

        TenantContext.setMerchantId(MERCHANT_A.merchantId());
        JsonNode m1 = mapper.readTree(mockMvc.perform(get("/api/v1/merchant/analytics/dashboard")
                        .requestAttr("requestId", "req-m1"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("overview");

        TenantContext.setMerchantId(MERCHANT_B.merchantId());
        JsonNode m2 = mapper.readTree(mockMvc.perform(get("/api/v1/merchant/analytics/dashboard")
                        .requestAttr("requestId", "req-m2"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("overview");

        assertThat(platform.path("ORDER_COUNT").asInt()).isEqualTo(1);
        assertThat(platform.path("SETTLEMENT_LINE_COUNT").asInt()).isEqualTo(2);
        assertThat(platform.path("PAID_USERS").asInt()).isEqualTo(1);
        assertThat(m1.path("ORDER_COUNT").asInt() + m2.path("ORDER_COUNT").asInt()).isEqualTo(2);
        assertThat(platform.path("GMV").decimalValue()).isEqualByComparingTo("200.00");
        assertThat(m1.path("GMV").decimalValue().add(m2.path("GMV").decimalValue())).isEqualByComparingTo("200.00");
    }

    @Test
    void crossDayRefundAttribution_andMultipleOrdersBySameUser_keepPaidUsersLeOrderCount() throws Exception {
        LocalDate day1 = LocalDate.of(2026, 12, 7);
        LocalDate day2 = LocalDate.of(2026, 12, 8);

        // User 7001 places 2 distinct orders on Day 1
        mockMvc.perform(post("/api/v1/internal/settlement/order-completed")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-d1-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "merchantId", 2001L,
                                "userId", 7001L,
                                "orderNo", "GM-D1-A",
                                "orderItemId", 8201L,
                                "income", new BigDecimal("100.00"),
                                "metricDate", day1.toString()
                        ))))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/internal/settlement/order-completed")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-d1-b")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "merchantId", 2001L,
                                "userId", 7001L,
                                "orderNo", "GM-D1-B",
                                "orderItemId", 8202L,
                                "income", new BigDecimal("50.00"),
                                "metricDate", day1.toString()
                        ))))
                .andExpect(status().isOk());

        // Refund of 30.00 happens on Day 2 for Day 1's item 8201
        mockMvc.perform(post("/api/v1/internal/settlement/refund")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-rf-d2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "refundNo", "RF-D2-1",
                                "orderItemId", 8201L,
                                "refundAmount", new BigDecimal("30.00"),
                                "aftersaleNo", "AS-D2-1",
                                "metricDate", day2.toString()
                        ))))
                .andExpect(status().isOk());

        // Today (Day 2) dashboard: 0 orders today, 30.00 refund today, yesterday reference has ORDER_COUNT=2, PAID_USERS=1
        JsonNode dash = mapper.readTree(mockMvc.perform(get("/api/v1/admin/analytics/dashboard")
                        .requestAttr("requestId", "req-d2-dash"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data");

        assertThat(dash.path("overview").path("ORDER_COUNT").asInt()).isEqualTo(0);
        assertThat(dash.path("overview").path("GMV").decimalValue()).isEqualByComparingTo("0.00");
        assertThat(dash.path("overview").path("REFUND_AMOUNT").decimalValue()).isEqualByComparingTo("30.00");
        assertThat(dash.path("referenceDate").asText()).isEqualTo("2026-12-07");
        assertThat(dash.path("referenceOverview").path("ORDER_COUNT").asInt()).isEqualTo(2);
        assertThat(dash.path("referenceOverview").path("PAID_USERS").asInt()).isEqualTo(1);
        assertThat(dash.path("referenceOverview").path("PAID_USERS").asInt())
                .isLessThanOrEqualTo(dash.path("referenceOverview").path("ORDER_COUNT").asInt());

        // Merchant metrics time series attributes GMV/orders to Day 1 and REFUND_AMOUNT to Day 2
        TenantContext.setMerchantId(MERCHANT_A.merchantId());
        JsonNode series = mapper.readTree(mockMvc.perform(get("/api/v1/merchant/analytics/metrics?from=2026-12-07&to=2026-12-08")
                        .requestAttr("requestId", "req-m-series"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data");

        assertThat(series.toString()).contains("2026-12-07");
        assertThat(series.toString()).contains("2026-12-08");
        boolean foundDay2Refund = false;
        for (JsonNode row : series) {
            if ("2026-12-08".equals(row.path("metricDate").asText())
                    && "REFUND_AMOUNT".equals(row.path("metricCode").asText())) {
                assertThat(row.path("metricValue").decimalValue()).isEqualByComparingTo("30.00");
                foundDay2Refund = true;
            }
        }
        assertThat(foundDay2Refund).isTrue();
    }

    @Test
    void seedRowsAreIsolatedFromLiveMetrics_andNullUserIdDoesNotFabricatePaidUsers() throws Exception {
        LocalDate today = LocalDate.now(FIXED_CLOCK.withZone(BIZ_ZONE));
        // Simulate R__phase5_settlement_seed.sql SEED rows for today
        jdbc.update("""
                INSERT INTO analytics_metric_daily(id, metric_date, metric_code, dimension, data_source, metric_value, updated_at)
                VALUES(74032302, ?, 'ORDER_COUNT', 'ALL', 'SEED', 8492, CURRENT_TIMESTAMP),
                      (74032303, ?, 'PAID_USERS', 'ALL', 'SEED', 26104, CURRENT_TIMESTAMP)
                """, Date.valueOf(today), Date.valueOf(today));
        jdbc.update("""
                INSERT INTO settlement_pending_item(id, merchant_id, user_id, order_no, order_item_id, income, commission, refund_amount, status, metric_date, data_source, created_at, updated_at)
                VALUES(93003, 2001, NULL, 'GM202607190021', 9300103, 899.00, 44.95, 120.00, 'PENDING', ?, 'SEED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, Date.valueOf(today));

        // 1 LIVE order arrives without userId (legacy caller)
        mockMvc.perform(post("/api/v1/internal/settlement/order-completed")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-live-null-uid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "merchantId", 2001L,
                                "orderNo", "GM-LIVE-1",
                                "orderItemId", 8301L,
                                "income", new BigDecimal("99.00")
                        ))))
                .andExpect(status().isOk());

        JsonNode dash = mapper.readTree(mockMvc.perform(get("/api/v1/admin/analytics/dashboard")
                        .requestAttr("requestId", "req-live-dash"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data");

        assertThat(dash.path("dataSource").asText()).isEqualTo("LIVE");
        assertThat(dash.path("seedExcluded").asBoolean()).isTrue();
        assertThat(dash.path("overview").path("ORDER_COUNT").asInt()).isEqualTo(1);
        assertThat(dash.path("overview").path("PAID_USERS").asInt()).isEqualTo(0);
        assertThat(dash.path("unattributedOrderCount").asInt()).isEqualTo(1);
        assertThat(dash.path("seedOverview").path("ORDER_COUNT").asInt()).isEqualTo(8492);
    }
}
