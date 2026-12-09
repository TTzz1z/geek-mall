package com.geekmall.aftersale;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.TenantContext;
import com.geekmall.common.web.ServiceErrorHandler;
import com.sun.net.httpserver.HttpServer;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AftersaleRefundLedgerTest {
    private static final String INTERNAL_KEY = "test-internal-key";
    private static final AuthPrincipal BUYER =
            new AuthPrincipal(10L, "buyer_10", "MEMBER", null, null, Set.of("USER"), Set.of());
    private static final AuthPrincipal MERCHANT =
            new AuthPrincipal(21L, "merchant_a", "BACKOFFICE", 2001L, 3001L, Set.of("MERCHANT"), Set.of());

    private JdbcTemplate jdbc;
    private MockMvc mockMvc;
    private ObjectMapper mapper;
    private HttpServer tradeServer;
    private AftersaleRefundJob refundJob;
    private final AtomicReference<AuthPrincipal> principalRef = new AtomicReference<>(BUYER);
    private final AtomicReference<String> refundResponseJson = new AtomicReference<>(
            "{\"code\":\"0\",\"data\":{\"refundNo\":\"RF-1\",\"amount\":33.33,\"status\":\"SUCCESS\",\"idempotentReplay\":false}}");

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:aftersale_ledger_" + UUID.randomUUID()
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", "");

        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE aftersale_order (
                    id BIGINT PRIMARY KEY,
                    aftersale_no VARCHAR(64) NOT NULL,
                    order_no VARCHAR(64) NOT NULL,
                    order_item_id BIGINT NOT NULL,
                    user_id BIGINT NOT NULL,
                    merchant_id BIGINT NOT NULL,
                    type VARCHAR(32) NOT NULL,
                    quantity INT NOT NULL,
                    reason VARCHAR(500) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    requested_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    estimated_amount DECIMAL(18,2) NULL,
                    approved_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    approve_reason VARCHAR(500) NULL,
                    actual_refund_amount DECIMAL(18,2) NULL,
                    snapshot_json VARCHAR(2000) NOT NULL,
                    refund_retry_at TIMESTAMP(3) NULL,
                    refund_retry_count INT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP(3) NOT NULL,
                    updated_at TIMESTAMP(3) NOT NULL
                )
                """);
        jdbc.execute("CREATE TABLE aftersale_order_item_lock (order_item_id BIGINT PRIMARY KEY)");
        jdbc.execute("""
                CREATE TABLE aftersale_log (
                    id BIGINT PRIMARY KEY,
                    aftersale_id BIGINT NOT NULL,
                    from_status VARCHAR(32) NULL,
                    to_status VARCHAR(32) NOT NULL,
                    operator_type VARCHAR(32) NOT NULL,
                    operator_id BIGINT NOT NULL,
                    reason VARCHAR(500) NULL,
                    created_at TIMESTAMP(3) NOT NULL
                )
                """);
        org.springframework.jdbc.datasource.init.ResourceDatabasePopulator migration =
                new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource("db/migration/V4__round2_exchange_repair_workflow.sql"));
        migration.execute(dataSource);

        PlatformTransactionManager txManager = new DataSourceTransactionManager(dataSource);
        mapper = new ObjectMapper();

        tradeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        tradeServer.createContext("/api/v1/internal/trade/orders/ORD-100", exchange -> {
            String body = """
                    {
                      "code": "0",
                      "data": {
                        "orderNo": "ORD-100",
                        "status": "PAID",
                        "subOrders": [
                          {
                            "merchantId": 2001,
                            "items": [
                              {
                                "id": 5001,
                                "quantity": 3,
                                "payableAmount": 100.00,
                                "title": "极客键盘"
                              }
                            ]
                          }
                        ]
                      }
                    }
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        tradeServer.createContext("/api/v1/internal/trade/refunds", exchange -> {
            byte[] bytes = refundResponseJson.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        tradeServer.start();

        String tradeBaseUrl = "http://127.0.0.1:" + tradeServer.getAddress().getPort();
        TradeOrderClient tradeOrders = new TradeOrderClient(tradeBaseUrl, INTERNAL_KEY);
        TradeRefundClient tradeRefunds = new TradeRefundClient(tradeBaseUrl, INTERNAL_KEY);
        AftersaleController controller = new AftersaleController(jdbc, mapper, tradeOrders, txManager);
        refundJob = new AftersaleRefundJob(jdbc, tradeRefunds, txManager);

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
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        if (tradeServer != null) {
            tradeServer.stop(0);
        }
    }

    @Test
    void partialAftersaleComputesProratedEstimateWithTailAndRejectsOverRemainingRefundable() throws Exception {
        principalRef.set(BUYER);

        // 1st apply: qty 1 of 3 on 100.00 with omitted amount -> prorated 33.33
        String firstRes = mockMvc.perform(post("/api/v1/aftersales")
                        .requestAttr("requestId", "req-apply-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "orderNo", "ORD-100",
                                "orderItemId", 5001L,
                                "merchantId", 2001L,
                                "type", "REFUND_ONLY",
                                "quantity", 1,
                                "reason", "部分退款1"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.estimatedAmount").value(33.33))
                .andExpect(jsonPath("$.data.requestedAmount").value(33.33))
                .andExpect(jsonPath("$.data.remainingRefundableQty").value(2))
                .andReturn().getResponse().getContentAsString();
        String firstNo = mapper.readTree(firstRes).path("data").path("aftersaleNo").asText();

        // Approve & complete 1st for 40.00 (merchant overrides with reason)
        principalRef.set(MERCHANT);
        TenantContext.setMerchantId(2001L);
        mockMvc.perform(post("/api/v1/merchant/aftersales/" + firstNo + "/approve")
                        .param("amount", "40.00")
                        .param("reason", "协商补差")
                        .requestAttr("requestId", "req-approve-1"))
                .andExpect(status().isOk());
        TenantContext.clear();

        refundResponseJson.set("{\"code\":\"0\",\"data\":{\"refundNo\":\"RF-1\",\"amount\":40.00,\"status\":\"SUCCESS\",\"idempotentReplay\":false}}");
        refundJob.advanceRefunds();

        // 2nd apply exceeding remaining refundable (100 - 40 = 60) must be rejected
        principalRef.set(BUYER);
        mockMvc.perform(post("/api/v1/aftersales")
                        .requestAttr("requestId", "req-apply-over")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "orderNo", "ORD-100",
                                "orderItemId", 5001L,
                                "merchantId", 2001L,
                                "type", "REFUND_ONLY",
                                "quantity", 1,
                                "reason", "超额申请",
                                "amount", 70.00
                        ))))
                .andExpect(status().is4xxClientError());

        // 2nd apply for remaining 2 units with omitted amount captures remaining 60.00 tail
        String secondRes = mockMvc.perform(post("/api/v1/aftersales")
                        .requestAttr("requestId", "req-apply-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "orderNo", "ORD-100",
                                "orderItemId", 5001L,
                                "merchantId", 2001L,
                                "type", "REFUND_ONLY",
                                "quantity", 2,
                                "reason", "剩余两件"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.estimatedAmount").value(60.00))
                .andExpect(jsonPath("$.data.requestedAmount").value(60.00))
                .andExpect(jsonPath("$.data.remainingRefundableQty").value(0))
                .andExpect(jsonPath("$.data.remainingRefundableAmount").value(0))
                .andReturn().getResponse().getContentAsString();
        String secondNo = mapper.readTree(secondRes).path("data").path("aftersaleNo").asText();

        mockMvc.perform(get("/api/v1/aftersales/" + secondNo)
                        .requestAttr("requestId", "req-detail-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.estimatedAmount").value(60.00))
                .andExpect(jsonPath("$.data.remainingRefundableQty").value(0));

        mockMvc.perform(get("/api/v1/aftersales")
                        .requestAttr("requestId", "req-list"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].estimatedAmount").exists());
    }

    @Test
    void merchantApproveRequiresReasonOnOverrideGuardsBalanceAndBlocksDuplicateApproval() throws Exception {
        principalRef.set(BUYER);
        String applied = mockMvc.perform(post("/api/v1/aftersales")
                        .requestAttr("requestId", "req-apply-override")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "orderNo", "ORD-100",
                                "orderItemId", 5001L,
                                "merchantId", 2001L,
                                "type", "REFUND_ONLY",
                                "quantity", 1,
                                "reason", "质量问题"
                        ))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String no = mapper.readTree(applied).path("data").path("aftersaleNo").asText();

        principalRef.set(MERCHANT);
        TenantContext.setMerchantId(2001L);

        // Override without reason -> rejected
        mockMvc.perform(post("/api/v1/merchant/aftersales/" + no + "/approve")
                        .param("amount", "45.00")
                        .requestAttr("requestId", "req-override-no-reason"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AS40003"));

        // Override exceeding remaining refundable balance -> rejected
        mockMvc.perform(post("/api/v1/merchant/aftersales/" + no + "/approve")
                        .param("amount", "120.00")
                        .param("reason", "超额审核")
                        .requestAttr("requestId", "req-override-over"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AS40002"));

        // Valid override with reason -> approved & ledger fields persisted
        mockMvc.perform(post("/api/v1/merchant/aftersales/" + no + "/approve")
                        .param("amount", "45.00")
                        .param("reason", "协商补偿部分运费")
                        .requestAttr("requestId", "req-override-ok"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("REFUNDING"))
                .andExpect(jsonPath("$.data.estimatedAmount").value(33.33))
                .andExpect(jsonPath("$.data.approvedAmount").value(45.00))
                .andExpect(jsonPath("$.data.approveReason").value("协商补偿部分运费"));

        // Duplicate approval -> rejected by state machine
        mockMvc.perform(post("/api/v1/merchant/aftersales/" + no + "/approve")
                        .param("amount", "45.00")
                        .param("reason", "重复审核")
                        .requestAttr("requestId", "req-override-dup"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("AS40901"));
        TenantContext.clear();

        // Refund job syncs actualRefundAmount from TradeRefundClient
        refundResponseJson.set("{\"code\":\"0\",\"data\":{\"refundNo\":\"RF-45\",\"amount\":45.00,\"status\":\"SUCCESS\",\"idempotentReplay\":true}}");
        refundJob.advanceRefunds();

        principalRef.set(BUYER);
        mockMvc.perform(get("/api/v1/aftersales/" + no)
                        .requestAttr("requestId", "req-after-refund"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.actualRefundAmount").value(45.00));

        BigDecimal storedActual = jdbc.queryForObject(
                "SELECT actual_refund_amount FROM aftersale_order WHERE aftersale_no=?",
                BigDecimal.class, no);
        assertThat(storedActual).isEqualByComparingTo("45.00");
    }

    @Test
    void concurrentApplyOnSameOrderItemSerializesAndCreatesOnlyOneOpenAftersale() throws Exception {
        principalRef.set(BUYER);
        String body = mapper.writeValueAsString(Map.of(
                "orderNo", "ORD-100",
                "orderItemId", 5001L,
                "merchantId", 2001L,
                "type", "REFUND_ONLY",
                "quantity", 1,
                "reason", "并发申请"
        ));

        var pool = Executors.newFixedThreadPool(2);
        var gate = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return mockMvc.perform(post("/api/v1/aftersales")
                                    .requestAttr("requestId", "req-conc-" + idx)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body))
                            .andReturn().getResponse().getStatus();
                }));
            }
            gate.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : futures) {
                statuses.add(f.get(10, TimeUnit.SECONDS));
            }
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM aftersale_order WHERE order_item_id=5001 AND status NOT IN ('CANCELLED','REJECTED','COMPLETED')",
                    Integer.class);
            assertThat(count).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void threeSequentialSingleUnitRefundsConserveExactCentAndConcurrentApproveAllowsOnlyOne() throws Exception {
        // Use orderItemId 5002 (not touched by other tests, though DB is isolated per test)
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = 1; i <= 3; i++) {
            principalRef.set(BUYER);
            String res = mockMvc.perform(post("/api/v1/aftersales")
                            .requestAttr("requestId", "req-seq-" + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(Map.of(
                                    "orderNo", "ORD-100",
                                    "orderItemId", 5001L,
                                    "merchantId", 2001L,
                                    "type", "REFUND_ONLY",
                                    "quantity", 1,
                                    "reason", "第" + i + "件退款"
                            ))))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            var data = mapper.readTree(res).path("data");
            String no = data.path("aftersaleNo").asText();
            BigDecimal est = new BigDecimal(data.path("estimatedAmount").asText());
            if (i < 3) {
                assertThat(est).isEqualByComparingTo("33.33");
            } else {
                assertThat(est).isEqualByComparingTo("33.34");
            }

            if (i == 1) {
                // Concurrent approve on the 1st aftersale: only one succeeds (200), second fails (409)
                var pool = Executors.newFixedThreadPool(2);
                var gate = new CountDownLatch(1);
                List<Future<Integer>> futures = new ArrayList<>();
                try {
                    for (int t = 0; t < 2; t++) {
                        final int idx = t;
                        futures.add(pool.submit(() -> {
                            TenantContext.setMerchantId(2001L);
                            try {
                                principalRef.set(MERCHANT);
                                gate.await(5, TimeUnit.SECONDS);
                                return mockMvc.perform(post("/api/v1/merchant/aftersales/" + no + "/approve")
                                                .requestAttr("requestId", "req-conc-ap-" + idx))
                                        .andReturn().getResponse().getStatus();
                            } finally {
                                TenantContext.clear();
                            }
                        }));
                    }
                    gate.countDown();
                    List<Integer> statuses = new ArrayList<>();
                    for (Future<Integer> f : futures) {
                        statuses.add(f.get(10, TimeUnit.SECONDS));
                    }
                    assertThat(statuses).containsExactlyInAnyOrder(200, 409);
                } finally {
                    pool.shutdownNow();
                }
            } else {
                principalRef.set(MERCHANT);
                TenantContext.setMerchantId(2001L);
                mockMvc.perform(post("/api/v1/merchant/aftersales/" + no + "/approve")
                                .requestAttr("requestId", "req-seq-ap-" + i))
                        .andExpect(status().isOk());
                TenantContext.clear();
            }

            refundResponseJson.set("{\"code\":\"0\",\"data\":{\"refundNo\":\"RF-SEQ-" + i + "\",\"amount\":" + est.toPlainString() + ",\"status\":\"SUCCESS\",\"idempotentReplay\":false}}");
            refundJob.advanceRefunds();
            sum = sum.add(est);
        }
        assertThat(sum).isEqualByComparingTo("100.00");
    }
}
