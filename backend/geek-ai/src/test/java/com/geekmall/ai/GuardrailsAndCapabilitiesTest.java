package com.geekmall.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.security.AuthPrincipal;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class GuardrailsAndCapabilitiesTest {
    private static final AuthPrincipal SHOPPER = new AuthPrincipal(4, "shopper", "USER", null, null, Set.of("USER"), Set.of());

    @Test
    void livePricingQueryRoutesToProductApiAndIgnoresStaleKnowledgeDocPrice() throws Exception {
        var mapper = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/search/products", exchange -> {
            byte[] body = mapper.writeValueAsBytes(Map.of("data", Map.of(
                    "items", List.of(Map.of("id", 1001L, "title", "极客本 Air 14", "categoryId", 110L, "minPrice", 6999.0))
            )));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.createContext("/api/v1/products/spus/1001", exchange -> {
            byte[] body = mapper.writeValueAsBytes(Map.of("data", Map.of(
                    "id", 1001L,
                    "title", "极客本 Air 14",
                    "minPrice", 6999.0,
                    "maxPrice", 7499.0,
                    "skus", List.of(Map.of("id", 100101L, "skuCode", "AIR14-32G", "price", 6999.0))
            )));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            var env = setupOrchestrator("http://127.0.0.1:" + server.getAddress().getPort(), "");
            // Simulate a stale knowledge doc containing an outdated ¥4999 price
            when(env.rag().retrieve(anyString(), anyInt(), anyString())).thenReturn(List.of(
                    new HybridRagService.Citation(96201L, 96301L, "极客本 Air 14 说明书", "PRODUCT_MANUAL", "SPU-1001",
                            "概述", "1", "极客本 Air 14 历史参考价 ¥4999（已过期），内存 32GB LPDDR5x。", 0.9, Map.of("scope", "PRODUCT"))
            ));
            when(env.rag().retrieveWithAssessment(anyString(), anyInt(), anyString())).thenReturn(
                    new HybridRagService.RetrievalAssessment(List.of(
                            new HybridRagService.Citation(96201L, 96301L, "极客本 Air 14 说明书", "PRODUCT_MANUAL", "SPU-1001",
                                    "概述", "1", "极客本 Air 14 历史参考价 ¥4999（已过期），内存 32GB LPDDR5x。", 0.9, Map.of("scope", "PRODUCT"))
                    ), null, List.of(), true));
            var conv = env.orchestrator().createConversation(SHOPPER, "PRODUCT_KNOWLEDGE", Map.of());
            var result = env.orchestrator().postMessage(String.valueOf(conv.get("conversationNo")),
                    "极客本 Air 14 内存和售价是多少？", null, SHOPPER, "Bearer user-jwt");
            String content = String.valueOf(result.get("content"));
            assertThat(content).contains("6999");
            assertThat(content).doesNotContain("4999");
            @SuppressWarnings("unchecked")
            var tools = (List<Map<String, Object>>) result.get("tools");
            assertThat(tools).anyMatch(t -> "search_products".equals(t.get("toolName")) && "SUCCESS".equals(t.get("status")));
            assertThat(tools).anyMatch(t -> "get_product_detail".equals(t.get("toolName")) && "SUCCESS".equals(t.get("status")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unsupportedPolicyClaimAbstainsAndDisclosesMissingFieldWithoutCreatingDraft() {
        var env = setupOrchestrator("http://127.0.0.1:9", "");
        when(env.rag().retrieve(anyString(), anyInt(), anyString())).thenReturn(List.of());
        when(env.rag().retrieveWithAssessment(anyString(), anyInt(), anyString())).thenReturn(
                new HybridRagService.RetrievalAssessment(List.of(), "退款到账时限", List.of("MISSING_FIELD_EVIDENCE"), true));
        var conv = env.orchestrator().createConversation(SHOPPER, "AFTERSALE", Map.of());
        var result = env.orchestrator().postMessage(String.valueOf(conv.get("conversationNo")),
                "退款会在几个小时内到账？", null, SHOPPER, "Bearer user-jwt");
        String content = String.valueOf(result.get("content"));
        assertThat(result.get("noEvidence")).isEqualTo(true);
        assertThat(content).contains("未检索到").contains("退款到账时限");
        @SuppressWarnings("unchecked")
        var tools = (List<Map<String, Object>>) result.get("tools");
        assertThat(tools).noneMatch(t -> "create_aftersale_draft".equals(t.get("toolName")));
    }

    @Test
    void orderExplanationSummarizesRealOrderDetailsAndGroundsAmounts() throws Exception {
        var mapper = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/trade/orders/GM20261208001", exchange -> {
            byte[] body = mapper.writeValueAsBytes(Map.of("data", Map.of(
                    "orderNo", "GM20261208001",
                    "status", "PAID",
                    "payAmount", 6999.0,
                    "items", List.of(Map.of("title", "极客本 Air 14", "quantity", 1))
            )));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.createContext("/api/v1/trade/orders", exchange -> {
            byte[] body = mapper.writeValueAsBytes(Map.of("data", List.of(
                    Map.of("orderNo", "GM20261208001", "status", "PAID", "payAmount", 6999.0)
            )));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            var env = setupOrchestrator("http://127.0.0.1:" + server.getAddress().getPort(), "");
            var conv = env.orchestrator().createConversation(SHOPPER, "ORDER_LOGISTICS", Map.of());
            var result = env.orchestrator().postMessage(String.valueOf(conv.get("conversationNo")),
                    "帮我解释一下订单 GM20261208001 的当前状态和金额", null, SHOPPER, "Bearer user-jwt");
            String content = String.valueOf(result.get("content"));
            assertThat(content).contains("GM20261208001").contains("6999").contains("已支付");
            @SuppressWarnings("unchecked")
            var tools = (List<Map<String, Object>>) result.get("tools");
            var grounded = AnswerGrounding.ground("你的订单 GM20261208001 已支付，实付 ¥6999。", content, tools);
            assertThat(grounded.usedDraft()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void budgetEnforcementStopsRemoteModelCallsWhenConversationBudgetExhausted() throws Exception {
        var upstreamCalls = new AtomicInteger();
        var mapper = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            upstreamCalls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = mapper.writeValueAsBytes(Map.of(
                    "choices", List.of(Map.of("message", Map.of("content", "可以在订单页查看。"))),
                    "usage", Map.of("prompt_tokens", 120, "completion_tokens", 80)
            ));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            var ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:budget_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            var jdbc = new JdbcTemplate(ds);
            jdbc.execute("""
                    CREATE TABLE ai_model_call_log(
                      id BIGINT PRIMARY KEY, request_id VARCHAR(64), conversation_id BIGINT,
                      model_name VARCHAR(64), latency_ms INT, prompt_tokens INT,
                      completion_tokens INT, cost DECIMAL(18,6), usage_estimated BOOLEAN,
                      status VARCHAR(32), detail VARCHAR(500), created_at TIMESTAMP
                    )
                    """);
            var gateway = new ModelGateway(jdbc, mapper, "primary", "fallback", false, true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "test-key", "test-model", 5000,
                    12000, 150, 0.50);
            var first = gateway.complete("ANSWER", "sys", "hello", 88L);
            assertThat(first.degraded()).isFalse();
            assertThat(upstreamCalls.get()).isEqualTo(1);

            // Second call exceeds 150 cumulative tokens for conversation 88 -> must NOT hit upstream
            var second = gateway.complete("ANSWER", "sys", "hello again", 88L);
            assertThat(second.degraded()).isTrue();
            assertThat(upstreamCalls.get()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_model_call_log WHERE status='BUDGET_EXCEEDED'", Integer.class))
                    .isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fieldEvidenceGrounderDistinguishesModelMentionFromRequestedFieldSupport() {
        var ramChunk = new HybridRagService.Citation(1L, 1L, "极客本 Air 14 参数表", "PRODUCT_SPEC", "SPU-1001",
                "参数", "1", "CPU: 酷睿 Ultra 7；内存: 32GB LPDDR5x；存储: 1TB SSD。", 0.9, Map.of("scope", "PRODUCT"));
        var pro16Chunk = new HybridRagService.Citation(2L, 2L, "极客本 Pro 16 参数表", "PRODUCT_SPEC", "SPU-2001",
                "参数", "1", "极客本 Pro 16 配备 16 英寸 120Hz 屏幕，内存 32GB，独立显卡显存 8GB GDDR6。", 0.9, Map.of("scope", "PRODUCT"));

        // Model mentioned (Air 14), but VRAM/price/upgradability NOT supported
        assertThat(FieldEvidenceGrounder.supports("Air 14 显卡的显存有多少 GB？", "PRODUCT", ramChunk)).isFalse();
        assertThat(FieldEvidenceGrounder.supports("Air 14 售价精确到元是多少？", "PRODUCT", ramChunk)).isFalse();
        assertThat(FieldEvidenceGrounder.supports("Air 14 是否支持内存自行更换？", "PRODUCT", ramChunk)).isFalse();

        // Near-neighbor mismatch: Pro 16 chunk must NOT answer Air 14 VRAM query, and Air 14 must NOT answer Pro 16
        assertThat(FieldEvidenceGrounder.supports("Air 14 显卡的显存有多少 GB？", "PRODUCT", pro16Chunk)).isFalse();
        assertThat(FieldEvidenceGrounder.supports("极客本 Pro 16 的显存是多少？", "PRODUCT", pro16Chunk)).isTrue();

        // Positive RAM query on Air 14
        assertThat(FieldEvidenceGrounder.supports("极客本 Air 14 内存容量有多少？", "PRODUCT", ramChunk)).isTrue();
    }

    @Test
    void livePricingAbstainsWhenProductApiUnavailableInsteadOfFallingBackToDocPrice() {
        var env = setupOrchestrator("http://127.0.0.1:9", "");
        when(env.rag().retrieveWithAssessment(anyString(), anyInt(), anyString())).thenReturn(
                new HybridRagService.RetrievalAssessment(List.of(), "实时商品售价", List.of("PRICE_REQUIRES_LIVE_API"), false));
        when(env.rag().retrieve(anyString(), anyInt(), anyString())).thenReturn(List.of());
        var conv = env.orchestrator().createConversation(SHOPPER, "PRODUCT_KNOWLEDGE", Map.of());
        var result = env.orchestrator().postMessage(String.valueOf(conv.get("conversationNo")),
                "极客本 Air 14 售价是多少？", null, SHOPPER, "Bearer user-jwt");
        String content = String.valueOf(result.get("content"));
        assertThat(content).contains("未能从商品业务接口获取到该商品的实时 SKU 报价");
        assertThat(content).doesNotContain("4999");
    }

    @Test
    void repeatedConfirmationExecutesControlledActionOnlyOnce() {
        var env = setupOrchestrator("http://127.0.0.1:9", "");
        env.jdbc().update("INSERT INTO ai_conversation(id,conversation_no,user_id,scene,status,context_json,created_at,updated_at) VALUES(77,'AIC77',4,'ORDER_LOGISTICS','ACTIVE','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        env.jdbc().update("INSERT INTO ai_tool_call(id,conversation_id,message_id,tool_name,arguments_json,status,risk_level,created_at) VALUES(701,77,1,'cancel_paid_order_draft','{\"orderNo\":\"GM77\",\"reason\":\"不想要了\"}','PENDING','L3',CURRENT_TIMESTAMP)");
        String token = env.approvals().request(701L, 4L);
        var toolsMock = mock(ToolExecutor.class);
        var approvals = new ToolApprovalService(env.jdbc(), new ObjectMapper(), toolsMock,
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(java.util.Objects.requireNonNull(env.jdbc().getDataSource())));
        when(toolsMock.executeApprovedDraft(anyString(), any(), anyLong(), anyLong())).thenReturn("AICF701");

        // Repeated confirmations by owner
        assertThat(approvals.confirm(token, 4L, "Bearer owner")).containsEntry("status", "CONFIRMED");
        assertThat(approvals.confirm(token, 4L, "Bearer owner")).containsEntry("status", "CONFIRMED");
        approvals.advance();
        approvals.advance();
        assertThat(approvals.confirm(token, 4L, "Bearer owner")).containsEntry("status", "EXECUTED").containsEntry("draftNo", "AICF701");
        org.mockito.Mockito.verify(toolsMock, org.mockito.Mockito.times(1))
                .executeApprovedDraft(org.mockito.ArgumentMatchers.eq("cancel_paid_order_draft"), any(), org.mockito.ArgumentMatchers.eq(4L), anyLong());
    }

    static Env setupOrchestrator(String serviceBaseUrl, String llmUrl) {
        return setupOrchestrator(serviceBaseUrl, llmUrl, "");
    }

    static Env setupOrchestrator(String serviceBaseUrl, String llmUrl, String analyticsSecret) {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:guardrails_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE ai_conversation(id BIGINT PRIMARY KEY,conversation_no VARCHAR(64),user_id BIGINT,scene VARCHAR(64),
                  status VARCHAR(32),context_json VARCHAR(4000),summary VARCHAR(2000),created_at TIMESTAMP,updated_at TIMESTAMP);
                CREATE TABLE ai_message(id BIGINT PRIMARY KEY,conversation_id BIGINT,role VARCHAR(32),content VARCHAR(8000),
                  token_count INT,token_estimated BOOLEAN,model_name VARCHAR(64),agent_code VARCHAR(64),created_at TIMESTAMP);
                CREATE TABLE ai_tool_call(id BIGINT PRIMARY KEY,conversation_id BIGINT,message_id BIGINT,tool_name VARCHAR(64),
                  arguments_json VARCHAR(2000),result_summary VARCHAR(2000),status VARCHAR(32),risk_level VARCHAR(8),created_at TIMESTAMP);
                CREATE TABLE ai_confirmation(id BIGINT PRIMARY KEY,tool_call_id BIGINT,confirmation_token VARCHAR(64),user_id BIGINT,
                  expires_at TIMESTAMP,status VARCHAR(32),created_at TIMESTAMP,execution_enabled BOOLEAN,draft_no VARCHAR(64));
                CREATE TABLE ai_business_draft(id BIGINT PRIMARY KEY,draft_no VARCHAR(64) UNIQUE,user_id BIGINT,draft_type VARCHAR(64),
                  status VARCHAR(32),payload_json VARCHAR(2000),created_at TIMESTAMP,updated_at TIMESTAMP);
                CREATE TABLE ai_model_call_log(id BIGINT PRIMARY KEY,request_id VARCHAR(64),conversation_id BIGINT,model_name VARCHAR(64),
                  latency_ms INT,prompt_tokens INT,completion_tokens INT,cost DECIMAL(18,6),usage_estimated BOOLEAN,status VARCHAR(32),
                  detail VARCHAR(500),created_at TIMESTAMP);
                CREATE TABLE knowledge_citation(id BIGINT PRIMARY KEY,message_id BIGINT,document_id BIGINT,chunk_id BIGINT,score DOUBLE);
                CREATE TABLE ai_turn(id VARCHAR(36) PRIMARY KEY,conversation_id BIGINT,user_id BIGINT,request_id VARCHAR(100),
                  request_digest CHAR(64),status VARCHAR(20),user_message_id BIGINT,assistant_message_id BIGINT,context_json VARCHAR(8000),
                  plan_json VARCHAR(8000),result_json VARCHAR(8000),created_at TIMESTAMP,updated_at TIMESTAMP,
                  analytics_session_key CHAR(36),
                  UNIQUE(user_id,conversation_id,request_id));
                CREATE TABLE ai_turn_outbox(id BIGINT PRIMARY KEY,event_id VARCHAR(64) UNIQUE,aggregate_id VARCHAR(64),
                  event_type VARCHAR(128),payload_json VARCHAR(4000),UNIQUE(aggregate_id,event_type));
                CREATE TABLE ai_turn_step(turn_id VARCHAR(36),step_no INT,tool_call_id BIGINT,arguments_json VARCHAR(4000),
                  result_json VARCHAR(8000),PRIMARY KEY(turn_id,step_no));
                CREATE ALIAS IF NOT EXISTS GET_LOCK FOR "com.geekmall.ai.GuardrailsAndCapabilitiesTest.getLock";
                CREATE ALIAS IF NOT EXISTS RELEASE_LOCK FOR "com.geekmall.ai.GuardrailsAndCapabilitiesTest.releaseLock";
                CREATE ALIAS IF NOT EXISTS IS_USED_LOCK FOR "com.geekmall.ai.GuardrailsAndCapabilitiesTest.isUsedLock";
                CREATE ALIAS IF NOT EXISTS CONNECTION_ID FOR "com.geekmall.ai.GuardrailsAndCapabilitiesTest.connectionId";
                """);
        var mapper = new ObjectMapper();
        var telemetry = new AiTurnTelemetry(ObservationRegistry.NOOP, new SimpleMeterRegistry());
        var rag = mock(HybridRagService.class);
        var modelGateway = new ModelGateway(jdbc, mapper, "primary", "fallback", false,
                !llmUrl.isBlank(), llmUrl.isBlank() ? "https://example.invalid" : llmUrl, "", "test", 5000);
        var tools = new ToolExecutor(rag, mapper, jdbc, telemetry, serviceBaseUrl, serviceBaseUrl, serviceBaseUrl, serviceBaseUrl, serviceBaseUrl);
        var approvals = new ToolApprovalService(jdbc, mapper, tools, new DataSourceTransactionManager(ds));
        var planner = new PlannerGateway(modelGateway, mapper, new PlanCache(false, 60000),
                new PlannerConcurrencyGuard(2, 50), false, 2000);
        var attribution = new TurnAttribution(jdbc, mapper, mock(org.springframework.amqp.rabbit.core.RabbitTemplate.class), analyticsSecret);
        var turns = new TurnStore(jdbc, mapper, attribution);
        var orchestrator = new OrchestratorService(jdbc, mapper, modelGateway, rag, tools, approvals,
                planner, new PlanValidator(5), new ContextPacker(jdbc, mapper), telemetry, turns, true, 5, 2, 4);
        return new Env(jdbc, rag, orchestrator, approvals, turns, attribution);
    }

    public static int getLock(String k, int t) { return 1; }

    public static int releaseLock(String k) { return 1; }

    public static long isUsedLock(String k) { return 1; }

    public static long connectionId() { return 1; }

    record Env(JdbcTemplate jdbc, HybridRagService rag, OrchestratorService orchestrator,
               ToolApprovalService approvals, TurnStore turns, TurnAttribution attribution) {}
}
