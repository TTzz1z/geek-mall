package com.geekmall.settlement;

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
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SettlementRefundIdempotencyTest {
    private static final String INTERNAL_KEY = "test-internal-key";
    private static final AuthPrincipal MERCHANT =
            new AuthPrincipal(21L, "merchant_a", "BACKOFFICE", 2001L, 3001L, Set.of("MERCHANT"), Set.of());

    private JdbcTemplate jdbc;
    private MockMvc mockMvc;
    private ObjectMapper mapper;
    private final AtomicReference<AuthPrincipal> principalRef = new AtomicReference<>(MERCHANT);

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:settlement_idem_" + UUID.randomUUID()
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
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
        jdbc.execute("""
                CREATE TABLE settlement_statement (
                    id BIGINT PRIMARY KEY,
                    settlement_no VARCHAR(64) NOT NULL UNIQUE,
                    merchant_id BIGINT NOT NULL,
                    period_start DATE NOT NULL,
                    period_end DATE NOT NULL,
                    income DECIMAL(18,2) NOT NULL,
                    commission DECIMAL(18,2) NOT NULL,
                    refund DECIMAL(18,2) NOT NULL,
                    adjustment DECIMAL(18,2) NOT NULL DEFAULT 0,
                    payable DECIMAL(18,2) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP(3) NOT NULL,
                    updated_at TIMESTAMP(3) NOT NULL,
                    confirmed_at TIMESTAMP(3) NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE settlement_statement_item (
                    id BIGINT PRIMARY KEY,
                    statement_id BIGINT NOT NULL,
                    source_type VARCHAR(32) NOT NULL,
                    source_id VARCHAR(64) NOT NULL,
                    amount DECIMAL(18,2) NOT NULL,
                    UNIQUE (source_type, source_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE withdrawal_request (
                    id BIGINT PRIMARY KEY,
                    withdrawal_no VARCHAR(64) NOT NULL UNIQUE,
                    merchant_id BIGINT NOT NULL,
                    amount DECIMAL(18,2) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    bank_snapshot VARCHAR(255) NULL,
                    created_at TIMESTAMP(3) NOT NULL,
                    updated_at TIMESTAMP(3) NOT NULL,
                    approved_at TIMESTAMP(3) NULL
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
        jdbc.update("""
                INSERT INTO settlement_commission_rule(id,merchant_id,category_id,rate,start_at,end_at,status)
                VALUES(92001,NULL,NULL,0.0500,CURRENT_TIMESTAMP,NULL,'ENABLED')
                """);
        mapper = new ObjectMapper();
        var txManager = new DataSourceTransactionManager(dataSource);
        var carryJob = new AnalyticsDailyCarryJob(jdbc);
        var controller = new SettlementController(jdbc, mapper, carryJob, INTERNAL_KEY, new BigDecimal("0.05"));

        HandlerMethodArgumentResolver principalResolver = new HandlerMethodArgumentResolver() {
            @Override
            public boolean supportsParameter(MethodParameter parameter) {
                return parameter.hasParameterAnnotation(AuthenticationPrincipal.class)
                        && AuthPrincipal.class.isAssignableFrom(parameter.getParameterType());
            }

            @Override
            public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                          NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
                return principalRef.get();
            }
        };

        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ServiceErrorHandler())
                .setCustomArgumentResolvers(principalResolver)
                .build();
        TenantContext.setMerchantId(2001L);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void interruptedRefundRetryWritesSingleEntryAndUpdatesWithdrawableBalance() throws Exception {
        // Order completed: income 100.00, commission 5.00 -> net 95.00
        mockMvc.perform(post("/api/v1/internal/settlement/order-completed")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-oc-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "merchantId", 2001L,
                                "orderNo", "GM-S1",
                                "orderItemId", 7001L,
                                "income", new BigDecimal("100.00")
                        ))))
                .andExpect(status().isOk());

        // Generate & confirm statement
        String genRes = mockMvc.perform(post("/api/v1/merchant/settlements/generate")
                        .requestAttr("requestId", "req-gen-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payable").value(95.00))
                .andReturn().getResponse().getContentAsString();
        String settlementNo = mapper.readTree(genRes).path("data").path("settlementNo").asText();

        mockMvc.perform(post("/api/v1/merchant/settlements/" + settlementNo + "/confirm")
                        .requestAttr("requestId", "req-confirm-1"))
                .andExpect(status().isOk());

        // Partial refund RF-7001-A (33.33) arrives, then retried with same refundNo AND same aftersaleNo
        String refundPayload = mapper.writeValueAsString(Map.of(
                "refundNo", "RF-7001-A",
                "orderItemId", 7001L,
                "refundAmount", new BigDecimal("33.33"),
                "aftersaleNo", "AS-7001-A"
        ));
        mockMvc.perform(post("/api/v1/internal/settlement/refund")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-rf-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(refundPayload))
                .andExpect(status().isOk());

        // Retry 1: exact same refundNo
        mockMvc.perform(post("/api/v1/internal/settlement/refund")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-rf-1-retry")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(refundPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("IDEMPOTENT"));

        // Retry 2: interrupted retry with regenerated refundNo for same (aftersaleNo, orderItemId)
        mockMvc.perform(post("/api/v1/internal/settlement/refund")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-rf-1-aftersale-retry")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "refundNo", "RF-7001-A-DUP",
                                "orderItemId", 7001L,
                                "refundAmount", new BigDecimal("33.33"),
                                "aftersaleNo", "AS-7001-A"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("IDEMPOTENT"));

        // Statement must contain exactly 1 REFUND entry and payable = 95.00 - 33.33 = 61.67
        Integer refundItemRows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM settlement_statement_item WHERE source_type='REFUND'",
                Integer.class);
        assertThat(refundItemRows).isEqualTo(1);

        mockMvc.perform(get("/api/v1/merchant/settlements/" + settlementNo)
                        .requestAttr("requestId", "req-detail-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.refund").value(33.33))
                .andExpect(jsonPath("$.data.payable").value(61.67));

        mockMvc.perform(get("/api/v1/merchant/settlements/balance")
                        .requestAttr("requestId", "req-balance-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.availableBalance").value(61.67));

        // Second partial refund RF-7001-B (33.33) -> availableBalance = 28.34
        mockMvc.perform(post("/api/v1/internal/settlement/refund")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-rf-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "refundNo", "RF-7001-B",
                                "orderItemId", 7001L,
                                "refundAmount", new BigDecimal("33.33"),
                                "aftersaleNo", "AS-7001-B"
                        ))))
                .andExpect(status().isOk());

        // Over-withdrawal blocked (30.00 > 28.34)
        mockMvc.perform(post("/api/v1/merchant/withdrawals")
                        .requestAttr("requestId", "req-wd-over")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("amount", new BigDecimal("30.00")))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ST40003"));

        // Exact remaining withdrawal (28.34) succeeds
        mockMvc.perform(post("/api/v1/merchant/withdrawals")
                        .requestAttr("requestId", "req-wd-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("amount", new BigDecimal("28.34")))))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/merchant/settlements/balance")
                        .requestAttr("requestId", "req-balance-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.availableBalance").value(0.00));
    }

    @Test
    void preSettlementPartialRefundCarriedIntoStatementAndPostWithdrawRefundCapsWithdrawable() throws Exception {
        mockMvc.perform(post("/api/v1/internal/settlement/order-completed")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-oc-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "merchantId", 2001L,
                                "orderNo", "GM-S2",
                                "orderItemId", 7002L,
                                "income", new BigDecimal("100.00")
                        ))))
                .andExpect(status().isOk());

        // Refund 40.00 before generate()
        mockMvc.perform(post("/api/v1/internal/settlement/refund")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-rf-pre")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "refundNo", "RF-7002-A",
                                "orderItemId", 7002L,
                                "refundAmount", new BigDecimal("40.00"),
                                "aftersaleNo", "AS-7002-A"
                        ))))
                .andExpect(status().isOk());

        String genRes = mockMvc.perform(post("/api/v1/merchant/settlements/generate")
                        .requestAttr("requestId", "req-gen-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.refund").value(40.00))
                .andExpect(jsonPath("$.data.payable").value(55.00))
                .andReturn().getResponse().getContentAsString();
        String settlementNo = mapper.readTree(genRes).path("data").path("settlementNo").asText();

        Integer refundItems = jdbc.queryForObject(
                "SELECT COUNT(*) FROM settlement_statement_item WHERE source_type='REFUND' AND source_id='RF-7002-A'",
                Integer.class);
        assertThat(refundItems).isEqualTo(1);

        mockMvc.perform(post("/api/v1/merchant/settlements/" + settlementNo + "/confirm")
                        .requestAttr("requestId", "req-confirm-2"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/merchant/withdrawals")
                        .requestAttr("requestId", "req-wd-50")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("amount", new BigDecimal("50.00")))))
                .andExpect(status().isOk());

        // Post-withdrawal refund of 20.00 leaves netBalance=-15.00 and availableBalance=0.00
        mockMvc.perform(post("/api/v1/internal/settlement/refund")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-rf-post-wd")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "refundNo", "RF-7002-B",
                                "orderItemId", 7002L,
                                "refundAmount", new BigDecimal("20.00"),
                                "aftersaleNo", "AS-7002-B"
                        ))))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/merchant/settlements/balance")
                        .requestAttr("requestId", "req-balance-3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.availableBalance").value(0))
                .andExpect(jsonPath("$.data.netBalance").value(-15.00));
    }

    @Test
    void concurrentWithdrawalsCannotOverdrawConfirmedBalance() throws Exception {
        mockMvc.perform(post("/api/v1/internal/settlement/order-completed")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-oc-3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "merchantId", 2001L,
                                "orderNo", "GM-S3",
                                "orderItemId", 7003L,
                                "income", new BigDecimal("100.00")
                        ))))
                .andExpect(status().isOk());

        String genRes = mockMvc.perform(post("/api/v1/merchant/settlements/generate")
                        .requestAttr("requestId", "req-gen-3"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String settlementNo = mapper.readTree(genRes).path("data").path("settlementNo").asText();

        mockMvc.perform(post("/api/v1/merchant/settlements/" + settlementNo + "/confirm")
                        .requestAttr("requestId", "req-confirm-3"))
                .andExpect(status().isOk());

        String body = mapper.writeValueAsString(Map.of("amount", new BigDecimal("95.00")));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var gate = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<Integer>> futures = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    TenantContext.setMerchantId(2001L);
                    try {
                        gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                        return mockMvc.perform(post("/api/v1/merchant/withdrawals")
                                        .requestAttr("requestId", "req-conc-wd-" + idx)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(body))
                                .andReturn().getResponse().getStatus();
                    } finally {
                        TenantContext.clear();
                    }
                }));
            }
            gate.countDown();
            java.util.List<Integer> statuses = new java.util.ArrayList<>();
            for (var f : futures) {
                statuses.add(f.get(10, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertThat(statuses).containsExactlyInAnyOrder(200, 400);
        } finally {
            pool.shutdownNow();
        }
    }
}
