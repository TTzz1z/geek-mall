package com.geekmall.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.web.ServiceErrorHandler;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.filter.CharacterEncodingFilter;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ServiceCenterConsistencyTest {
    private static final String INTERNAL_KEY = "test-internal-key";
    private static final AuthPrincipal BUYER_1 =
            new AuthPrincipal(101L, "buyer_1", "USER", null, null, Set.of("USER"), Set.of());
    private static final AuthPrincipal BUYER_2 =
            new AuthPrincipal(102L, "buyer_2", "USER", null, null, Set.of("USER"), Set.of());
    private static final AuthPrincipal CS_STAFF =
            new AuthPrincipal(900L, "cs_staff", "BACKOFFICE", null, null, Set.of("CS_AGENT", "SYSTEM_ADMIN"), Set.of());

    private static final AuthPrincipal AGENT_1 =
            new AuthPrincipal(1, "agent_1", "BACKOFFICE", null, null, Set.of("CS_AGENT"), Set.of());
    private static final AuthPrincipal AGENT_2 =
            new AuthPrincipal(2, "agent_2", "BACKOFFICE", null, null, Set.of("CS_AGENT"), Set.of());

    private JdbcTemplate jdbc;
    private ObjectMapper mapper;
    private MockMvc mockMvc;
    private ServiceSlaService slaService;
    private HttpServer mockUpstream;
    private final AtomicReference<AuthPrincipal> principalRef = new AtomicReference<>(BUYER_1);
    private final AtomicReference<String> tradeResponse = new AtomicReference<>(
            "{\"code\":\"0\",\"data\":{\"orderNo\":\"ORD-7001\",\"buyerId\":101,\"status\":\"PAID\",\"subOrders\":[]}}");
    private final AtomicReference<Integer> tradeHttpStatus = new AtomicReference<>(200);
    private final AtomicReference<String> lastTradeRequest = new AtomicReference<>();
    private final AtomicReference<String> lastAfterRequest = new AtomicReference<>();
    private final AtomicInteger tradeRequests = new AtomicInteger();
    private final AtomicReference<String> aftersaleResponse = new AtomicReference<>(
            "{\"code\":\"0\",\"data\":{\"orderNo\":\"ORD-7001\",\"buyerId\":101,\"cases\":[{\"aftersaleNo\":\"AS-7001\",\"status\":\"RETURNING\",\"type\":\"RETURN_REFUND\"}],\"truncated\":false}}");
    private final AtomicReference<Integer> aftersaleHttpStatus = new AtomicReference<>(200);

    @BeforeEach
    void setUp() throws Exception {
        String dbUrl = "jdbc:h2:mem:service_center_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        var ds = new DriverManagerDataSource(dbUrl, "sa", "");
        String migDir = Path.of("src", "main", "resources", "db", "migration").toAbsolutePath().normalize().toString();
        Flyway flyway = Flyway.configure()
                .dataSource(ds)
                .locations("filesystem:" + migDir)
                .repeatableSqlMigrationPrefix("DISABLED_")
                .load();
        flyway.migrate();

        jdbc = new JdbcTemplate(ds);
        jdbc.update("INSERT INTO service_skill_group(id,group_code,group_name,status) VALUES(91001,'GENERAL','综合客服','ENABLED')");
        jdbc.update("INSERT INTO service_agent(id,user_id,display_name,skill_group_id,status,max_sessions,active_sessions) VALUES(91101,1,'客服A',91001,'ONLINE',1,0)");

        mockUpstream = HttpServer.create(new InetSocketAddress(0), 0);
        mockUpstream.createContext("/api/v1/internal/trade/orders/", exchange -> {
            tradeRequests.incrementAndGet();
            lastTradeRequest.set(exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("X-Internal-Key"));
            byte[] body = tradeResponse.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(tradeHttpStatus.get(), body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        mockUpstream.createContext("/api/v1/internal/aftersales/lookup", exchange -> {
            lastAfterRequest.set(exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("X-Internal-Key"));
            byte[] body = aftersaleResponse.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(aftersaleHttpStatus.get(), body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        mockUpstream.start();

        String baseUrl = "http://127.0.0.1:" + mockUpstream.getAddress().getPort();
        mapper = new ObjectMapper();
        var txManager = new DataSourceTransactionManager(ds);
        slaService = new ServiceSlaService(jdbc, txManager);
        var lookupClient = new OrderAftersaleLookupClient(baseUrl, baseUrl, INTERNAL_KEY);
        var controller = new ServiceCenterController(jdbc, mapper, txManager, slaService, lookupClient, INTERNAL_KEY);

        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new CharacterEncodingFilter("UTF-8", true))
                .setControllerAdvice(new ServiceErrorHandler())
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    @Override
                    public boolean supportsParameter(MethodParameter parameter) {
                        return parameter.hasParameterAnnotation(AuthenticationPrincipal.class);
                    }

                    @Override
                    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
                        return principalRef.get();
                    }
                })
                .build();
    }

    @AfterEach
    void tearDown() {
        if (mockUpstream != null) {
            mockUpstream.stop(0);
        }
    }

    @Test
    void concurrentSessionAssignmentNeverExceedsAgentCapacityAndQueuesOverflow() throws Exception {
        // Agent 91101 has max_sessions = 1. Two concurrent users compete for the last 1 slot.
        var pool = Executors.newFixedThreadPool(2);
        var startGate = new CountDownLatch(1);
        try {
            Future<MvcResult> f1 = pool.submit(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                principalRef.set(BUYER_1);
                return mockMvc.perform(post("/api/v1/service/sessions")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"skillGroupId\":91001,\"source\":\"WEB\",\"orderNo\":\"ORD-1\"}"))
                        .andExpect(status().isOk())
                        .andReturn();
            });
            Future<MvcResult> f2 = pool.submit(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                principalRef.set(BUYER_2);
                return mockMvc.perform(post("/api/v1/service/sessions")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"skillGroupId\":91001,\"source\":\"APP\",\"orderNo\":\"ORD-2\"}"))
                        .andExpect(status().isOk())
                        .andReturn();
            });
            startGate.countDown();

            List<String> statuses = new ArrayList<>();
            List<JsonNode> dataNodes = new ArrayList<>();
            for (Future<MvcResult> f : List.of(f1, f2)) {
                JsonNode data = mapper.readTree(f.get(10, TimeUnit.SECONDS).getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
                dataNodes.add(data);
                statuses.add(data.path("status").asText());
            }

            Integer assignedCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM service_session WHERE agent_id=91101 AND status IN ('ASSIGNED','ACTIVE')",
                    Integer.class);
            Integer activeCounter = jdbc.queryForObject(
                    "SELECT active_sessions FROM service_agent WHERE id=91101", Integer.class);
            assertThat(assignedCount).isEqualTo(1);
            assertThat(activeCounter).isEqualTo(1);
            assertThat(statuses).containsExactlyInAnyOrder("ASSIGNED", "QUEUED");

            JsonNode queued = dataNodes.stream().filter(n -> "QUEUED".equals(n.path("status").asText())).findFirst().orElseThrow();
            assertThat(queued.path("queuePosition").asInt()).isEqualTo(1);
            assertThat(queued.path("queueFeedback").asText()).contains("排队");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentBurstAndIdempotentOpenKeepDistinctQueuePositions() throws Exception {
        jdbc.update("UPDATE service_agent SET max_sessions=2 WHERE id=91101");
        var pool = Executors.newFixedThreadPool(5);
        var startGate = new CountDownLatch(1);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    principalRef.set(BUYER_1);
                    return mockMvc.perform(post("/api/v1/service/sessions")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"skillGroupId\":91001,\"source\":\"WEB\"}"))
                            .andExpect(status().isOk())
                            .andReturn();
                }));
            }
            startGate.countDown();

            List<Integer> queuePositions = new ArrayList<>();
            int assigned = 0;
            for (Future<MvcResult> f : futures) {
                JsonNode data = mapper.readTree(f.get(10, TimeUnit.SECONDS).getResponse().getContentAsString()).path("data");
                if ("ASSIGNED".equals(data.path("status").asText())) {
                    assigned++;
                } else if ("QUEUED".equals(data.path("status").asText())) {
                    queuePositions.add(data.path("queuePosition").asInt());
                }
            }
            assertThat(assigned).isEqualTo(2);
            assertThat(queuePositions).containsExactlyInAnyOrder(1, 2, 3);
            assertThat(jdbc.queryForObject("SELECT active_sessions FROM service_agent WHERE id=91101", Integer.class))
                    .isEqualTo(2);

            // Idempotent openSession with same X-Idempotency-Key does not create extra queued row
            principalRef.set(BUYER_2);
            String firstNo = mapper.readTree(mockMvc.perform(post("/api/v1/service/sessions")
                            .header("X-Idempotency-Key", "open-idemp-1")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"skillGroupId\":91001,\"source\":\"APP\"}"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()).path("data").path("sessionNo").asText();
            String secondNo = mapper.readTree(mockMvc.perform(post("/api/v1/service/sessions")
                            .header("X-Idempotency-Key", "open-idemp-1")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"skillGroupId\":91001,\"source\":\"APP\"}"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()).path("data").path("sessionNo").asText();
            assertThat(secondNo).isEqualTo(firstNo);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sessionAndTicketStateMachineGuardedAgainstInvalidAndDuplicateTransitions() throws Exception {
        // Add second online agent for transfer tests
        jdbc.update("INSERT INTO service_agent(id,user_id,display_name,skill_group_id,status,max_sessions,active_sessions) VALUES(91102,2,'客服B',91001,'ONLINE',1,0)");

        // 1. Session lifecycle: open -> duplicate transfer idempotency -> transfer to agent 2 -> concurrent close -> reopen
        principalRef.set(BUYER_1);
        MvcResult openRes = mockMvc.perform(post("/api/v1/service/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"skillGroupId\":91001,\"source\":\"WEB\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String sessionNo = mapper.readTree(openRes.getResponse().getContentAsString())
                .path("data").path("sessionNo").asText();

        principalRef.set(CS_STAFF);
        // Transfer to same agent twice -> idempotent, no duplicate system message
        mockMvc.perform(post("/api/v1/service/sessions/{no}/transfer", sessionNo)
                        .param("targetAgentId", "91101"))
                .andExpect(status().isOk());
        Integer msgCountBefore = jdbc.queryForObject(
                "SELECT COUNT(*) FROM service_message m JOIN service_session s ON s.id=m.session_id WHERE s.session_no=?",
                Integer.class, sessionNo);
        assertThat(msgCountBefore).isEqualTo(1);

        // Transfer to agent 91102 -> releases 91101 (0) and reserves 91102 (1)
        mockMvc.perform(post("/api/v1/service/sessions/{no}/transfer", sessionNo)
                        .param("targetAgentId", "91102"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.agentId").value(91102));
        assertThat(jdbc.queryForObject("SELECT active_sessions FROM service_agent WHERE id=91101", Integer.class)).isEqualTo(0);
        assertThat(jdbc.queryForObject("SELECT active_sessions FROM service_agent WHERE id=91102", Integer.class)).isEqualTo(1);

        // Close twice -> active_sessions decremented ONCE, only 1 close message
        mockMvc.perform(post("/api/v1/service/sessions/{no}/close", sessionNo))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CLOSED"));
        mockMvc.perform(post("/api/v1/service/sessions/{no}/close", sessionNo))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CLOSED"));
        assertThat(jdbc.queryForObject("SELECT active_sessions FROM service_agent WHERE id=91102", Integer.class)).isEqualTo(0);

        // Closed session must NOT allow transfer or sending messages
        mockMvc.perform(post("/api/v1/service/sessions/{no}/transfer", sessionNo)
                        .param("targetAgentId", "91101"))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/api/v1/service/sessions/{no}/messages", sessionNo)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"hello after close\"}"))
                .andExpect(status().isConflict());

        // Concurrent reopen on CLOSED session without idempotencyKey -> 1 succeeds, 1 gets 409
        var pool = Executors.newFixedThreadPool(2);
        var gate = new CountDownLatch(1);
        try {
            AtomicInteger okCount = new AtomicInteger();
            AtomicInteger conflictCount = new AtomicInteger();
            List<Future<?>> jobs = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                jobs.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    int status = mockMvc.perform(post("/api/v1/service/sessions/{no}/reopen", sessionNo))
                            .andReturn().getResponse().getStatus();
                    if (status == 200) okCount.incrementAndGet();
                    else if (status == 409) conflictCount.incrementAndGet();
                    return null;
                }));
            }
            gate.countDown();
            for (Future<?> job : jobs) job.get(10, TimeUnit.SECONDS);
            assertThat(okCount.get()).isEqualTo(1);
            assertThat(conflictCount.get()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT reopen_count FROM service_session WHERE session_no=?", Integer.class, sessionNo))
                    .isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        // 2. Ticket lifecycle: create -> reject direct resolve/reopen on OPEN -> assign idempotently -> resolve -> reopen
        principalRef.set(BUYER_1);
        MvcResult tkRes = mockMvc.perform(post("/api/v1/service/tickets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"category\":\"AFTERSALE\",\"priority\":\"HIGH\",\"title\":\"售后进度\",\"content\":\"请核实\",\"orderNo\":\"ORD-55\",\"aftersaleNo\":\"AS-55\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String ticketNo = mapper.readTree(tkRes.getResponse().getContentAsString())
                .path("data").path("ticketNo").asText();

        principalRef.set(CS_STAFF);
        // Cannot resolve OPEN ticket directly without assign
        mockMvc.perform(post("/api/v1/admin/service/tickets/{no}/resolve", ticketNo)
                        .param("remark", "跳过分配"))
                .andExpect(status().isConflict());
        // Cannot reopen OPEN ticket
        mockMvc.perform(post("/api/v1/admin/service/tickets/{no}/reopen", ticketNo))
                .andExpect(status().isConflict());

        // Duplicate assign with same assigneeId must be idempotent (only 1 ASSIGN log)
        mockMvc.perform(post("/api/v1/admin/service/tickets/{no}/assign", ticketNo)
                        .param("assigneeId", "91101"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/admin/service/tickets/{no}/assign", ticketNo)
                        .param("assigneeId", "91101"))
                .andExpect(status().isOk());

        Integer assignLogs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM service_ticket_log l JOIN service_ticket t ON t.id=l.ticket_id WHERE t.ticket_no=? AND l.action='ASSIGN'",
                Integer.class, ticketNo);
        assertThat(assignLogs).isEqualTo(1);

        // Resolve ticket twice -> idempotent, only 1 RESOLVE log
        mockMvc.perform(post("/api/v1/admin/service/tickets/{no}/resolve", ticketNo)
                        .param("remark", "已处理"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RESOLVED"));
        mockMvc.perform(post("/api/v1/admin/service/tickets/{no}/resolve", ticketNo)
                        .param("remark", "重复完结"))
                .andExpect(status().isOk());
        Integer resolveLogs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM service_ticket_log l JOIN service_ticket t ON t.id=l.ticket_id WHERE t.ticket_no=? AND l.action='RESOLVE'",
                Integer.class, ticketNo);
        assertThat(resolveLogs).isEqualTo(1);

        // Cannot bypass reopen by directly calling assign on RESOLVED ticket
        mockMvc.perform(post("/api/v1/admin/service/tickets/{no}/assign", ticketNo)
                        .param("assigneeId", "91101"))
                .andExpect(status().isConflict());

        // Reopen with X-Idempotency-Key -> transitions RESOLVED -> OPEN once; replay returns 200 with 1 REOPEN log
        mockMvc.perform(post("/api/v1/admin/service/tickets/{no}/reopen", ticketNo)
                        .header("X-Idempotency-Key", "reopen-tk-1")
                        .param("remark", "用户补充问题"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("OPEN"))
                .andExpect(jsonPath("$.data.reopenCount").value(1));
        mockMvc.perform(post("/api/v1/admin/service/tickets/{no}/reopen", ticketNo)
                        .header("X-Idempotency-Key", "reopen-tk-1")
                        .param("remark", "用户补充问题"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("OPEN"))
                .andExpect(jsonPath("$.data.reopenCount").value(1));
        Integer reopenLogs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM service_ticket_log l JOIN service_ticket t ON t.id=l.ticket_id WHERE t.ticket_no=? AND l.action='REOPEN'",
                Integer.class, ticketNo);
        assertThat(reopenLogs).isEqualTo(1);
    }

    @Test
    void slaBreachTraceabilityAndOrderAftersaleLookupWork() throws Exception {
        Instant now = Instant.now();
        jdbc.update("""
                INSERT INTO service_ticket(id,ticket_no,user_id,merchant_id,order_no,aftersale_no,category,priority,status,reopen_count,title,content,sla_due_at,sla_breached,created_at,updated_at)
                VALUES(7001,'TK-SLA-7001',101,2001,'ORD-7001','AS-7001','AFTERSALE','URGENT','OPEN',0,'超时售后工单','订单ORD-7001售后咨询',?,0,?,?)
                """, Timestamp.from(now.minusSeconds(3600)), Timestamp.from(now.minusSeconds(10800)), Timestamp.from(now));

        principalRef.set(CS_STAFF);
        // Trigger scan & verify persisted breach record + SLA_BREACH log (idempotent across repeated scans)
        mockMvc.perform(post("/api/v1/admin/service/sla-breaches/scan"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.slaBreachCount").value(1))
                .andExpect(jsonPath("$.data.newlyPersisted").value(1));
        mockMvc.perform(post("/api/v1/admin/service/sla-breaches/scan"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.newlyPersisted").value(0));

        mockMvc.perform(get("/api/v1/admin/service/sla-breaches")
                        .param("orderNo", "ORD-7001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].ticketNo").value("TK-SLA-7001"))
                .andExpect(jsonPath("$.data[0].orderNo").value("ORD-7001"))
                .andExpect(jsonPath("$.data[0].aftersaleNo").value("AS-7001"))
                .andExpect(jsonPath("$.data[0].traceStatus").value("BREACHED"));

        // CS lookup by orderNo and aftersaleNo returns orderStatus, aftersaleStage, tickets, and slaBreaches
        mockMvc.perform(get("/api/v1/admin/service/case-lookup")
                        .param("orderNo", "ORD-7001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orderNo").value("ORD-7001"))
                .andExpect(jsonPath("$.data.aftersaleNo").value("AS-7001"))
                .andExpect(jsonPath("$.data.orderStatus").value("PAID"))
                .andExpect(jsonPath("$.data.aftersaleStage").value("RETURNING"))
                .andExpect(jsonPath("$.data.tickets[0].ticketNo").value("TK-SLA-7001"))
                .andExpect(jsonPath("$.data.slaBreaches[0].traceStatus").value("BREACHED"));

        // Lookup by aftersaleNo alone when remote aftersale service is down falls back to local stage sync + notification
        mockMvc.perform(post("/api/v1/internal/service/aftersale-stages")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderNo\":\"ORD-7001\",\"aftersaleNo\":\"AS-7001\",\"userId\":101,\"orderStatus\":\"PAID\",\"aftersaleStage\":\"REFUNDING\"}"))
                .andExpect(status().isOk());
        aftersaleHttpStatus.set(503);
        mockMvc.perform(get("/api/v1/admin/service/case-lookup")
                        .param("aftersaleNo", "AS-7001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orderNo").value("ORD-7001"))
                .andExpect(jsonPath("$.data.aftersaleStage").value("REFUNDING"))
                .andExpect(jsonPath("$.data.aftersaleStageSource").value("LOCAL_STAGE_CACHE"));

        // Resolving ticket transitions SLA breach trace_status to RESOLVED while retaining audit history
        mockMvc.perform(post("/api/v1/admin/service/tickets/TK-SLA-7001/assign")
                        .param("assigneeId", "91101"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/admin/service/tickets/TK-SLA-7001/resolve")
                        .param("remark", "已核实并推进退款"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/admin/service/sla-breaches")
                        .param("ticketNo", "TK-SLA-7001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].traceStatus").value("RESOLVED"));
    }
    @Test
    void chatUsesOwnerAndAssignedAgentPredicateWithReplayAndCursor() throws Exception {
        jdbc.update("INSERT INTO service_agent(id,user_id,display_name,skill_group_id,status,max_sessions,active_sessions) VALUES(91102,2,'B',91001,'ONLINE',1,0)");
        String session = mapper.readTree(mockMvc.perform(post("/api/v1/service/sessions")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("sessionNo").asText();
        String path = "/api/v1/service/sessions/" + session;
        String messages = path + "/messages";
        String firstId = mapper.readTree(mockMvc.perform(post(messages).header("X-Idempotency-Key", "same")
                .contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"first\"}")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("messageId").asText();
        mockMvc.perform(post(messages).header("X-Idempotency-Key", "same")
                .contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"first\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.messageId").value(firstId));
        mockMvc.perform(post(messages).header("X-Idempotency-Key", "same")
                .contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"changed\"}"))
                .andExpect(status().isConflict());

        for (var unauthorized : List.of(BUYER_2, AGENT_2,
                new AuthPrincipal(101, "wrong_audience", "BACKOFFICE", null, null, Set.of("USER"), Set.of()))) {
            principalRef.set(unauthorized);
            mockMvc.perform(get(path)).andExpect(status().isForbidden());
            mockMvc.perform(get(messages)).andExpect(status().isForbidden());
            mockMvc.perform(post(messages).contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"no\"}"))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post(path + "/close")).andExpect(status().isForbidden());
        }
        principalRef.set(AGENT_1);
        mockMvc.perform(post(messages).header("X-Idempotency-Key", "same")
                .contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"agent reply\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get(messages).param("afterMessageId", firstId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].senderId").value(1))
                .andExpect(jsonPath("$.data[0].content").value("agent reply"));

        mockMvc.perform(post(path + "/transfer").param("targetAgentId", "91102")).andExpect(status().isOk());
        mockMvc.perform(get(messages)).andExpect(status().isForbidden());
        mockMvc.perform(post(path + "/reopen")).andExpect(status().isForbidden());
        principalRef.set(AGENT_2);
        mockMvc.perform(get(messages)).andExpect(status().isOk());

        principalRef.set(CS_STAFF);
        mockMvc.perform(get(messages)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM service_access_audit WHERE action='CHAT_HISTORY' AND operator_id=900",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void twoAgentsCannotBothClaimTheSameQueuedSession() throws Exception {
        jdbc.update("UPDATE service_agent SET status='OFFLINE'");
        jdbc.update("INSERT INTO service_agent(id,user_id,display_name,skill_group_id,status,max_sessions,active_sessions) VALUES(91102,2,'B',91001,'OFFLINE',1,0)");
        String session = mapper.readTree(mockMvc.perform(post("/api/v1/service/sessions")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("sessionNo").asText();
        jdbc.update("UPDATE service_agent SET status='ONLINE'");
        var txManager = new DataSourceTransactionManager(jdbc.getDataSource());
        var controller = new ServiceCenterController(jdbc, mapper, txManager, slaService,
                new OrderAftersaleLookupClient("", "", INTERNAL_KEY), INTERNAL_KEY);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> claim(controller, session, AGENT_1, start));
            var second = executor.submit(() -> claim(controller, session, AGENT_2, start));
            start.countDown();
            assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("ASSIGNED", "SC40301");
        }
        assertThat(jdbc.queryForObject("SELECT SUM(active_sessions) FROM service_agent", Integer.class)).isEqualTo(1);
    }

    private static String claim(ServiceCenterController controller, String session, AuthPrincipal agent, CountDownLatch start)
            throws InterruptedException {
        start.await(3, TimeUnit.SECONDS);
        try {
            return String.valueOf(controller.assignSession(session, null, null, null, agent,
                    new org.springframework.mock.web.MockHttpServletRequest()).data().get("status"));
        } catch (com.geekmall.common.api.BusinessException e) {
            return e.code();
        }
    }

    @Test
    void concurrentIdempotentSendsAppendOnce() throws Exception {
        String session = mapper.readTree(mockMvc.perform(post("/api/v1/service/sessions")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("sessionNo").asText();
        var start = new CountDownLatch(1);
        java.util.concurrent.Callable<String> send = () -> {
            start.await(3, TimeUnit.SECONDS);
            return mapper.readTree(mockMvc.perform(post("/api/v1/service/sessions/{no}/messages", session)
                    .header("X-Idempotency-Key", "race").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"content\":\"once\"}")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()).path("data").path("messageId").asText();
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(send);
            var second = executor.submit(send);
            start.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(second.get(5, TimeUnit.SECONDS));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM service_message WHERE sender_id=101",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void supportLookupMapsReadTimeoutToDependencyError() {
        mockUpstream.createContext("/api/v1/internal/trade/orders/SLOW/support", exchange -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        String baseUrl = "http://127.0.0.1:" + mockUpstream.getAddress().getPort();
        var result = new OrderAftersaleLookupClient(baseUrl, "", INTERNAL_KEY).lookupOrder("SLOW", 101);
        assertThat(result.lookupStatus()).isEqualTo("DEPENDENCY_ERROR");
    }

    @Test
    void supportLookupScopesFallbackAndDistinguishesTypedErrors() throws Exception {
        principalRef.set(CS_STAFF);
        String path = "/api/v1/admin/service/case-lookup";
        for (long buyer : List.of(101L, 102L)) {
            mockMvc.perform(post("/api/v1/internal/service/aftersale-stages")
                    .header("X-Internal-Key", INTERNAL_KEY).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            {"orderNo":"ORD-7001","aftersaleNo":"AS-%d","userId":%d,
                             "orderStatus":"PAID","aftersaleStage":"RECEIVED"}
                            """.formatted(buyer, buyer))).andExpect(status().isOk());
        }
        mockMvc.perform(get(path).param("orderNo", "ORD-7001")).andExpect(status().isConflict());
        tradeHttpStatus.set(404);
        tradeResponse.set("{\"code\":\"TR40404\",\"message\":\"order missing\"}");
        aftersaleHttpStatus.set(404);
        aftersaleResponse.set("{\"status\":404,\"error\":\"Not Found\"}");
        mockMvc.perform(get(path).param("orderNo", "ORD-7001").param("userId", "101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tradeLookupStatus").value("NOT_FOUND"))
                .andExpect(jsonPath("$.data.aftersaleLookupStatus").value("DEPENDENCY_ERROR"))
                .andExpect(jsonPath("$.data.aftersaleStages.length()").value(1))
                .andExpect(jsonPath("$.data.aftersaleStages[0].userId").value(101));
        assertThat(lastTradeRequest.get()).isEqualTo("/api/v1/internal/trade/orders/ORD-7001/support?buyerId=101 " + INTERNAL_KEY);
        assertThat(lastAfterRequest.get()).isEqualTo("/api/v1/internal/aftersales/lookup?buyerId=101&orderNo=ORD-7001 " + INTERNAL_KEY);

        int calls = tradeRequests.get();
        aftersaleHttpStatus.set(409);
        mockMvc.perform(get(path).param("orderNo", "ORD-7001").param("aftersaleNo", "WRONG").param("userId", "101"))
                .andExpect(status().isConflict());
        assertThat(tradeRequests.get()).isEqualTo(calls);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM service_access_audit WHERE action='CASE_LOOKUP' AND buyer_id=101",
                Integer.class)).isEqualTo(2);
        assertThat(new OrderAftersaleLookupClient("", "", INTERNAL_KEY).lookupOrder("ORD", 101).lookupStatus())
                .isEqualTo("UNCONFIGURED");
    }
}
