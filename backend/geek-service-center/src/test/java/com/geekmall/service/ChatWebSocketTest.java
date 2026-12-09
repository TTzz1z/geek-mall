package com.geekmall.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.security.AuthAccessKeys;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.JwtService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.tomcat.websocket.server.WsSci;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.web.socket.server.support.WebSocketHttpRequestHandler;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ChatWebSocketTest {
    private static final String ORIGIN = "http://127.0.0.1:8088";
    private static final String OTHER_ORIGIN = "http://127.0.0.1:8089";
    private static final AuthPrincipal OWNER = new AuthPrincipal(101, "", "USER", null, null, Set.of("USER"), Set.of());
    private static final AuthPrincipal ADMIN = new AuthPrincipal(10, "", "BACKOFFICE", null, null, Set.of("SYSTEM_ADMIN"), Set.of());
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final JwtService jwt = new JwtService("test-secret-0123456789-0123456789-0123456789", "service-test");
    private final ChatAccess access = mock(ChatAccess.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final Map<String, String> store = new ConcurrentHashMap<>();
    private final Set<String> blockedKeys = ConcurrentHashMap.newKeySet();
    private ChatTickets tickets;
    private long ttl;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setup() {
        var connection = mock(RedisConnection.class);
        var strings = mock(RedisStringCommands.class);
        when(connection.stringCommands()).thenReturn(strings);
        when(strings.set(any(), any(), any(), eq(RedisStringCommands.SetOption.ifAbsent()))).thenAnswer(call -> {
            Expiration expiration = call.getArgument(2);
            ttl = expiration.getExpirationTimeInMilliseconds();
            return store.putIfAbsent(utf8(call.getArgument(0)), utf8(call.getArgument(1))) == null;
        });
        when(redis.execute(any(RedisCallback.class))).thenAnswer(call -> {
            RedisCallback callback = call.getArgument(0);
            return callback.doInRedis(connection);
        });
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(call -> {
            RedisScript<?> script = call.getArgument(0);
            var keys = call.<java.util.List<String>>getArgument(1);
            if (Long.class.equals(script.getResultType())) {
                return keys.stream().filter(blockedKeys::contains).count();
            }
            var args = (Object[]) call.getRawArguments()[2];
            synchronized (store) {
                var value = store.get(keys.getFirst());
                if (value == null) return null;
                var ticket = mapper.readTree(value);
                if (!args[0].equals(ticket.path("path").asText()) || !args[1].equals(ticket.path("origin").asText())) {
                    return "FORBIDDEN";
                }
                return store.remove(keys.getFirst());
            }
        });
        when(access.session("SS1", false)).thenReturn(Map.of("status", "ACTIVE", "id", 1L, "user_id", 101L));
        tickets = new ChatTickets(jwt, access, redis, mapper, "https://support.example");
    }

    @Test
    void cookieRequiresCsrfAndTicketHasShortExpiryAndNoRawToken() throws Exception {
        String token = jwt.issue(OWNER, Duration.ofSeconds(15));
        var mvc = MockMvcBuilders.standaloneSetup(new ChatTicketController(tickets)).build();
        var issue = post(ChatTicketController.PATH).header("Origin", ORIGIN)
                .cookie(new Cookie("geek_access_token", token), new Cookie("geek_csrf", "proof"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"sessionNo\":\"SS1\"}");
        mvc.perform(issue).andExpect(status().isForbidden());
        var result = mvc.perform(issue.header("X-CSRF-Token", "proof"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.wsPath").value(ChatTickets.PATH)).andReturn();
        String secret = mapper.readTree(result.getResponse().getContentAsString()).path("data").path("ticket").asText();
        assertThat(secret).matches("[A-Za-z0-9_-]{43}");
        assertThat(ttl).isBetween(1L, 15_000L);
        assertThat(store.keySet()).hasSize(1).allMatch(key -> key.matches("service:ws-ticket:v1:[a-f0-9]{64}"));
        assertThat(store.values()).singleElement().asString().contains(AuthAccessKeys.revokedTokenKey(token))
                .doesNotContain(token, secret);
    }

    @Test
    void validatesBeforeRedisAndRedemptionIsSingleUseAcrossConcurrentUpgrades() throws Exception {
        assertStatus(401, () -> tickets.redeem(ChatTickets.PATH, ORIGIN, "ticket=short"));
        assertStatus(401, () -> tickets.redeem("/ws/service/chat/", ORIGIN, "ticket=" + "A".repeat(43)));
        assertStatus(403, () -> tickets.redeem(ChatTickets.PATH, "http://127.0.0.1:8088/", "ticket=" + "A".repeat(43)));
        verifyNoInteractions(redis);

        var issued = tickets.issue(jwt.issue(ADMIN, Duration.ofMinutes(2)), ORIGIN, "SS1", "request-id");
        verify(access).audit("WS_TICKET", ADMIN, "SS1", null, "request-id");
        assertStatus(403, () -> tickets.redeem(ChatTickets.PATH, OTHER_ORIGIN, "ticket=" + issued.ticket()));
        assertStatus(401, () -> tickets.redeem(ChatTickets.PATH, ORIGIN, "ticket=" + issued.ticket() + "&ticket=x"));
        try (var executor = Executors.newFixedThreadPool(2)) {
            var attempt = (java.util.concurrent.Callable<Integer>) () -> {
                try {
                    tickets.redeem(ChatTickets.PATH, ORIGIN, "ticket=" + issued.ticket());
                    return 101;
                } catch (ChatTickets.Failure e) {
                    return e.status;
                }
            };
            var first = executor.submit(attempt);
            var second = executor.submit(attempt);
            assertThat(java.util.List.of(first.get(2, TimeUnit.SECONDS), second.get(2, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(101, 401);
        }
    }

    @Test
    void upgradeFilterRejectsNonUpgradesAndRemovesQueryBeforeHandshake() throws Exception {
        var filter = new ChatUpgradeFilter(tickets);
        var request = new MockHttpServletRequest("GET", ChatTickets.PATH);
        request.setQueryString("ticket=" + "A".repeat(43));
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("expected a rejection"));
        assertThat(response.getStatus()).isEqualTo(401);
        verifyNoInteractions(redis);

        var issued = tickets.issue(jwt.issue(OWNER, Duration.ofMinutes(2)), ORIGIN, "SS1", "req");
        request.addHeader("Origin", ORIGIN);
        request.addHeader("Connection", "keep-alive, Upgrade");
        request.addHeader("Upgrade", "websocket");
        request.addHeader("Sec-WebSocket-Version", "13");
        request.addHeader("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==");
        request.setQueryString("ticket=" + issued.ticket());
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertThat(((jakarta.servlet.http.HttpServletRequest) req).getQueryString()).isNull();
            assertThat(req.getAttribute(ChatUpgradeFilter.TICKET_ATTRIBUTE)).isInstanceOf(ChatTickets.Ticket.class);
        });
    }

    @Test
    void directWebSocketUpgradeConsumesTicketAndRejectsInboundChat(@TempDir Path baseDir) throws Exception {
        var handler = new ChatWebSocketHandler(mapper, tickets);
        var handshake = new WebSocketHttpRequestHandler(handler);
        handshake.setHandshakeInterceptors(java.util.List.of(ServiceWebSocketConfig.ticketHandshake()));
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByName("127.0.0.1"));
        factory.setBaseDirectory(baseDir.toFile());
        factory.addContextCustomizers(context -> context.addServletContainerInitializer(new WsSci(), null));
        var server = factory.getWebServer(context -> {
            var servlet = context.addServlet("chat", new HttpServlet() {
                @Override
                protected void service(HttpServletRequest request, HttpServletResponse response)
                        throws jakarta.servlet.ServletException, java.io.IOException {
                    handshake.handleRequest(request, response);
                }
            });
            servlet.addMapping(ChatTickets.PATH);
            context.addFilter("ticket", new ChatUpgradeFilter(tickets))
                    .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), false, ChatTickets.PATH);
        });
        try (var client = HttpClient.newHttpClient()) {
            server.start();
            var issued = tickets.issue(jwt.issue(OWNER, Duration.ofMinutes(2)), ORIGIN, "SS1", "direct");
            URI url = URI.create("ws://127.0.0.1:" + server.getPort() + ChatTickets.PATH + "?ticket=" + issued.ticket());
            var closed = new CompletableFuture<Integer>();
            var socket = client.newWebSocketBuilder().header("Origin", ORIGIN).connectTimeout(Duration.ofSeconds(3))
                    .buildAsync(url, new WebSocket.Listener() {
                        @Override
                        public java.util.concurrent.CompletionStage<?> onClose(WebSocket websocket, int code, String reason) {
                            closed.complete(code);
                            return CompletableFuture.completedFuture(null);
                        }
                    }).get(5, TimeUnit.SECONDS);
            assertThatThrownBy(() -> client.newWebSocketBuilder().header("Origin", ORIGIN)
                    .buildAsync(url, new WebSocket.Listener() {}).join())
                    .isInstanceOfSatisfying(CompletionException.class, failure ->
                            assertThat(failure.getCause()).isInstanceOfSatisfying(WebSocketHandshakeException.class,
                                    error -> assertThat(error.getResponse().statusCode()).isEqualTo(401)));
            socket.sendText("{\"type\":\"CHAT\",\"content\":\"blocked\"}", true).get(3, TimeUnit.SECONDS);
            assertThat(closed.get(5, TimeUnit.SECONDS)).isEqualTo(1008);
        } finally {
            handler.shutdown();
            server.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsRevokedAndDisabledTicketsAndSurfacesRedisFailure() {
        String token = jwt.issue(OWNER, Duration.ofMinutes(2));
        var issued = tickets.issue(token, ORIGIN, "SS1", "req");
        String revoked = AuthAccessKeys.revokedTokenKey(token);
        blockedKeys.add(revoked);
        assertStatus(403, () -> tickets.redeem(ChatTickets.PATH, ORIGIN, "ticket=" + issued.ticket()));
        assertStatus(401, () -> tickets.redeem(ChatTickets.PATH, ORIGIN, "ticket=" + issued.ticket()));
        blockedKeys.clear();
        blockedKeys.add(AuthAccessKeys.disabledUserKey(OWNER.userId()));
        assertStatus(403, () -> tickets.issue(token, ORIGIN, "SS1", "req"));
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("Redis down"));
        assertStatus(503, () -> tickets.redeem(ChatTickets.PATH, ORIGIN, "ticket=" + issued.ticket()));
    }

    @Test
    void expiryStopsDeliveryBeforeRedisOrDatabaseAccess() throws Exception {
        var expired = new ChatTickets.Ticket(ChatTickets.PATH, ORIGIN, "SS1", 101, "USER", Set.of("USER"),
                Instant.now().minusSeconds(1), "revoked");
        assertStatus(401, () -> tickets.check(expired));
        var handler = new ChatWebSocketHandler(mapper, tickets);
        var session = socket(expired);
        try {
            handler.afterConnectionEstablished(session);
            enqueue(handler, "1", "expired");
            verify(session, timeout(2000)).close(CloseStatus.POLICY_VIOLATION);
            verify(session, never()).sendMessage(any());
            verifyNoInteractions(redis, access);
        } finally {
            handler.shutdown();
        }
    }

    @Test
    void deliveryDeduplicatesAndIdleRevocationClosesSocket() throws Exception {
        String token = jwt.issue(OWNER, Duration.ofMinutes(2));
        var issued = tickets.issue(token, ORIGIN, "SS1", "req");
        var redeemed = tickets.redeem(ChatTickets.PATH, ORIGIN, "ticket=" + issued.ticket());
        var handler = new ChatWebSocketHandler(mapper, tickets);
        var session = socket(redeemed);
        try {
            handler.afterConnectionEstablished(session);
            var event = new ChatEvent("SS1", new ChatEvent.Message("1", "USER", 101, "TEXT", "hello", Instant.now()));
            var message = new DefaultMessage(ChatFanout.CHANNEL.getBytes(StandardCharsets.UTF_8), mapper.writeValueAsBytes(event));
            handler.onMessage(message, null);
            handler.onMessage(message, null);
            verify(session, timeout(2000).times(1)).sendMessage(any(TextMessage.class));
            blockedKeys.add(AuthAccessKeys.revokedTokenKey(token));
            handler.revalidateSockets();
            verify(session, timeout(2000)).close(CloseStatus.POLICY_VIOLATION);
            handler.onMessage(message, null);
            verify(session, times(1)).sendMessage(any(TextMessage.class));
        } finally {
            handler.shutdown();
        }
    }

    @Test
    void deniesApplicationFramesAndRechecksAssignmentBeforeDelivery() throws Exception {
        var ticket = new ChatTickets.Ticket(ChatTickets.PATH, ORIGIN, "SS1", 1, "BACKOFFICE",
                Set.of("CS_AGENT"), Instant.now().plusSeconds(120), "revoked");
        var handler = new ChatWebSocketHandler(mapper, tickets);
        var inbound = socket(ticket);
        var reassigned = socket(ticket);
        when(reassigned.getId()).thenReturn("reassigned");
        try {
            handler.afterConnectionEstablished(inbound);
            handler.handleMessage(inbound, new TextMessage("{\"type\":\"JOIN\",\"sessionNo\":\"SS2\"}"));
            verify(inbound).close(CloseStatus.POLICY_VIOLATION);
            handler.afterConnectionEstablished(reassigned);
            doThrow(new com.geekmall.common.api.BusinessException("SC40301", "reassigned"))
                    .when(access).require(anyMap(), any(AuthPrincipal.class));
            var event = new ChatEvent("SS1", new ChatEvent.Message("2", "USER", 101, "TEXT", "hello", Instant.now()));
            handler.onMessage(new DefaultMessage(new byte[0], mapper.writeValueAsBytes(event)), null);
            verify(reassigned, timeout(2000)).close(CloseStatus.POLICY_VIOLATION);
            verify(reassigned, never()).sendMessage(any());
        } finally {
            handler.shutdown();
        }
    }

    @Test
    void queuesEnforceBothLimitsEvenWithAnInFlightMessage() throws Exception {
        var ticket = new ChatTickets.Ticket(ChatTickets.PATH, ORIGIN, "SS1", 101, "USER", Set.of("USER"),
                Instant.now().plusSeconds(120), "revoked");
        for (String payload : java.util.List.of("small", "界".repeat(2000))) {
            var handler = new ChatWebSocketHandler(mapper, tickets);
            var session = socket(ticket);
            var sendStarted = new java.util.concurrent.CountDownLatch(1);
            var finishSend = new java.util.concurrent.CountDownLatch(1);
            doAnswer(call -> {
                sendStarted.countDown();
                finishSend.await(5, TimeUnit.SECONDS);
                return null;
            }).when(session).sendMessage(any());
            try {
                handler.afterConnectionEstablished(session);
                enqueue(handler, "1", payload);
                assertThat(sendStarted.await(2, TimeUnit.SECONDS)).isTrue();
                int overLimit = payload.length() == 5 ? 65 : 45;
                for (int i = 2; i <= overLimit; i++) enqueue(handler, Integer.toString(i), payload);
                verify(session, timeout(2000)).close(CloseStatus.SESSION_NOT_RELIABLE);
                verify(session, times(1)).sendMessage(any());
            } finally {
                finishSend.countDown();
                handler.shutdown();
            }
        }
    }

    @Test
    void fanoutRunsOnlyAfterCommit() {
        var ds = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:fanout-" + java.util.UUID.randomUUID(), "sa", "");
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        var subscriptions = mock(org.springframework.data.redis.listener.RedisMessageListenerContainer.class);
        var fanout = new ChatFanout(redis, mapper, subscriptions);
        var event = new ChatEvent("SS1", new ChatEvent.Message("1", "USER", 101, "TEXT", "hello", Instant.now()));
        tx.executeWithoutResult(status -> {
            fanout.afterCommit(event);
            status.setRollbackOnly();
        });
        verify(redis, never()).convertAndSend(anyString(), any());
        tx.executeWithoutResult(status -> {
            fanout.afterCommit(event);
            verify(redis, never()).convertAndSend(anyString(), any());
        });
        verify(redis).convertAndSend(eq(ChatFanout.CHANNEL), contains("\"messageId\":\"1\""));
    }

    private void enqueue(ChatWebSocketHandler handler, String id, String payload) throws Exception {
        var event = new ChatEvent("SS1", new ChatEvent.Message(id, "USER", 101, "TEXT", payload, Instant.now()));
        handler.onMessage(new DefaultMessage(new byte[0], mapper.writeValueAsBytes(event)), null);
    }

    private static WebSocketSession socket(ChatTickets.Ticket ticket) {
        var session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("socket");
        when(session.getAttributes()).thenReturn(Map.of(ChatUpgradeFilter.TICKET_ATTRIBUTE, ticket));
        when(session.isOpen()).thenReturn(true);
        return session;
    }

    private static void assertStatus(int status, ThrowingCallable callable) {
        assertThatThrownBy(callable).isInstanceOfSatisfying(ChatTickets.Failure.class, e -> assertThat(e.status).isEqualTo(status));
    }

    private static String utf8(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
