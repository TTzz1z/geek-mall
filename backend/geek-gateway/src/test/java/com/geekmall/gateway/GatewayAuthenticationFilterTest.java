package com.geekmall.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.geekmall.common.security.AuthAccessKeys;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GatewayAuthenticationFilterTest {
    private static final String SECRET = "unit-test-secret-must-have-at-least-thirty-two-bytes";
    private static final String ISSUER = "geek-mall-test";
    private static final String CSRF_TOKEN = "csrf-token-value-1234567890abcdef";

    private JwtService jwtService;
    private ReactiveStringRedisTemplate redis;
    private GatewayAuthenticationFilter filter;
    private AuthPrincipal merchantPrincipal;
    private String validToken;

    @BeforeEach
    void setUp() {
        jwtService = new JwtService(SECRET, ISSUER);
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        redis = mock(ReactiveStringRedisTemplate.class);
        when(redis.hasKey(anyString())).thenReturn(Mono.just(false));
        filter = new GatewayAuthenticationFilter(jwtService, mapper, redis);

        merchantPrincipal = new AuthPrincipal(
                2L, "merchant_a", "BACKOFFICE", 2001L, 3001L,
                Set.of("MERCHANT"), Set.of("merchant:order:view"));
        validToken = jwtService.issue(merchantPrincipal, Duration.ofMinutes(15));
    }

    @Test
    void bearerTokenPassesWithoutCsrf() {
        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        GatewayFilterChain chain = exchange -> {
            forwarded.set(exchange);
            return Mono.empty();
        };

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/merchant/fulfillments/FF1/ship")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken)
                        .build());

        filter.filter(exchange, chain).block();

        assertThat(forwarded.get()).isNotNull();
        assertThat(forwarded.get().getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION))
                .isEqualTo("Bearer " + validToken);
    }

    @Test
    void revokedAccessTokenRejectedWith401() {
        when(redis.hasKey(AuthAccessKeys.revokedTokenKey(validToken))).thenReturn(Mono.just(true));

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/merchant/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken)
                        .build());

        filter.filter(exchange, ex -> Mono.error(new AssertionError("Should not reach downstream"))).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("AU40101");
    }

    @Test
    void disabledUserAccessTokenRejectedWith401() {
        when(redis.hasKey(AuthAccessKeys.disabledUserKey(merchantPrincipal.userId()))).thenReturn(Mono.just(true));

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/merchant/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken)
                        .build());

        filter.filter(exchange, ex -> Mono.error(new AssertionError("Should not reach downstream"))).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("AU40101");
    }

    @Test
    void cookieAuthGetPassesAndBridgesAuthorizationHeaderForDownstreamServices() {
        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        GatewayFilterChain chain = exchange -> {
            forwarded.set(exchange);
            return Mono.empty();
        };

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/merchant/orders")
                        .cookie(new HttpCookie(GatewayAuthenticationFilter.ACCESS_COOKIE, validToken))
                        .build());

        filter.filter(exchange, chain).block();

        assertThat(forwarded.get()).isNotNull();
        assertThat(forwarded.get().getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION))
                .isEqualTo("Bearer " + validToken);
    }

    @Test
    void cookieAuthMutationWithoutOrMismatchedCsrfRejectedWith403() {
        MockServerWebExchange missingCsrf = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/merchant/settlements/ST1/confirm")
                        .cookie(new HttpCookie(GatewayAuthenticationFilter.ACCESS_COOKIE, validToken),
                                new HttpCookie(GatewayAuthenticationFilter.CSRF_COOKIE, CSRF_TOKEN))
                        .build());

        filter.filter(missingCsrf, ex -> Mono.error(new AssertionError("Should not reach downstream"))).block();
        assertThat(missingCsrf.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(missingCsrf.getResponse().getBodyAsString().block()).contains("AU40302");

        MockServerWebExchange mismatchedCsrf = MockServerWebExchange.from(
                MockServerHttpRequest.put("/api/v1/admin/roles/20/menus")
                        .header(GatewayAuthenticationFilter.CSRF_HEADER, "different-csrf-token-value-12345")
                        .cookie(new HttpCookie(GatewayAuthenticationFilter.ACCESS_COOKIE, validToken),
                                new HttpCookie(GatewayAuthenticationFilter.CSRF_COOKIE, CSRF_TOKEN))
                        .build());

        filter.filter(mismatchedCsrf, ex -> Mono.error(new AssertionError("Should not reach downstream"))).block();
        assertThat(mismatchedCsrf.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(mismatchedCsrf.getResponse().getBodyAsString().block()).contains("AU40302");
    }

    @Test
    void cookieAuthMutationWithValidCsrfPassesAndBridgesBearer() {
        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        GatewayFilterChain chain = exchange -> {
            forwarded.set(exchange);
            return Mono.empty();
        };

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/merchant/settlements/ST1/confirm")
                        .header(GatewayAuthenticationFilter.CSRF_HEADER, CSRF_TOKEN)
                        .cookie(new HttpCookie(GatewayAuthenticationFilter.ACCESS_COOKIE, validToken),
                                new HttpCookie(GatewayAuthenticationFilter.CSRF_COOKIE, CSRF_TOKEN))
                        .build());

        filter.filter(exchange, chain).block();

        assertThat(forwarded.get()).isNotNull();
        assertThat(forwarded.get().getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION))
                .isEqualTo("Bearer " + validToken);
    }

    @Test
    void gatewayBlocksInternalEndpointsWith403EvenUnderPublicPrefixes() {
        for (String path : new String[]{
                "/api/v1/internal/trade/orders/GM1001",
                "/api/v1/products/internal/search-documents",
                "/api/v1/internal/member/addresses/1",
                "/internal/health"
        }) {
            MockServerWebExchange exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.get(path)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken)
                            .header("X-Internal-Key", "any-key")
                            .build());

            filter.filter(exchange, ex -> Mono.error(new AssertionError("Internal path leaked: " + path))).block();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange.getResponse().getBodyAsString().block()).contains("AU40304");
        }
    }

    @Test
    void forgedJwtAndMissingCredentialsRejectedWith401() {
        MockServerWebExchange missing = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/user/addresses").build());
        filter.filter(missing, ex -> Mono.error(new AssertionError("Should not pass"))).block();
        assertThat(missing.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        MockServerWebExchange forged = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/user/addresses")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer invalid.forged.token")
                        .build());
        filter.filter(forged, ex -> Mono.error(new AssertionError("Should not pass"))).block();
        assertThat(forged.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void publicStorefrontAndAuthEntrypointsPassWithoutToken() {
        for (String path : new String[]{
                "/api/v1/products/showcase",
                "/api/v1/auth/login/password",
                "/api/v1/auth/refresh",
                "/api/v1/search/products"
        }) {
            AtomicReference<Boolean> reached = new AtomicReference<>(false);
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path).build());
            filter.filter(exchange, ex -> {
                reached.set(true);
                return Mono.empty();
            }).block();
            assertThat(reached.get()).as("public path %s", path).isTrue();
        }
    }

    @Test
    void onlyTheExactChatHandshakeBypassesJwt() {
        var chat = MockServerWebExchange.from(ServiceChatWebSocketTest.upgrade("/ws/service/chat?ticket=opaque-ticket").build());
        filter.filter(chat, exchange -> exchange.getResponse().setComplete()).block();
        assertThat(chat.getResponse().getStatusCode()).isNull();

        for (var request : new MockServerHttpRequest[]{
                ServiceChatWebSocketTest.upgrade("/ws/service/chat/").build(),
                ServiceChatWebSocketTest.upgrade("/ws/service/chat-extra").build(),
                ServiceChatWebSocketTest.upgrade("/api/v1/service/ws-ticket").build(),
                MockServerHttpRequest.get("/ws/service/chat").header(HttpHeaders.UPGRADE, "websocket").build()
        }) {
            var exchange = MockServerWebExchange.from(request);
            filter.filter(exchange, ex -> Mono.error(new AssertionError("Unexpected JWT bypass"))).block();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        verifyNoInteractions(redis);
    }

    @Test
    void guestAbReadAndExposureAcceptVisitorCookieWithoutCsrf() {
        for (var request : new MockServerHttpRequest.BaseBuilder<?>[]{
                MockServerHttpRequest.get("/api/v1/marketing/ab/home"),
                MockServerHttpRequest.post("/api/v1/marketing/ab/home/exposures")
        }) {
            var exchange = MockServerWebExchange.from(request.cookie(new HttpCookie("geek_visitor", "signed-value")).build());
            filter.filter(exchange, downstream -> {
                assertThat(downstream.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isNull();
                downstream.getResponse().setStatusCode(HttpStatus.OK);
                return downstream.getResponse().setComplete();
            }).block();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        verifyNoInteractions(redis);
    }

    @Test
    void abAssignmentAndExposureValidateCredentialsAndCookieWriteCsrf() {
        var access = new HttpCookie(GatewayAuthenticationFilter.ACCESS_COOKIE, validToken);
        var csrf = new HttpCookie(GatewayAuthenticationFilter.CSRF_COOKIE, CSRF_TOKEN);
        String assignment = "/api/v1/marketing/ab/home";
        String exposure = assignment + "/exposures";
        GatewayFilterChain authenticated = downstream -> {
            assertThat(downstream.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION))
                    .isEqualTo("Bearer " + validToken);
            downstream.getResponse().setStatusCode(HttpStatus.OK);
            return downstream.getResponse().setComplete();
        };
        for (var request : new MockServerHttpRequest[]{
                MockServerHttpRequest.get(assignment).cookie(access).build(),
                MockServerHttpRequest.post(exposure).cookie(access, csrf)
                        .header(GatewayAuthenticationFilter.CSRF_HEADER, CSRF_TOKEN).build(),
                MockServerHttpRequest.post(exposure).header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken).build()
        }) {
            var exchange = MockServerWebExchange.from(request);
            filter.filter(exchange, authenticated).block();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        verify(redis, org.mockito.Mockito.times(3)).hasKey(AuthAccessKeys.revokedTokenKey(validToken));
        var noCsrf = MockServerWebExchange.from(MockServerHttpRequest.post(exposure).cookie(access, csrf).build());
        filter.filter(noCsrf, ex -> Mono.error(new AssertionError("Cookie write bypassed CSRF"))).block();
        assertThat(noCsrf.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        when(redis.hasKey(AuthAccessKeys.revokedTokenKey(validToken))).thenReturn(Mono.just(true));
        for (var request : new MockServerHttpRequest[]{
                MockServerHttpRequest.get(assignment).cookie(access).build(),
                MockServerHttpRequest.post(exposure).header(HttpHeaders.AUTHORIZATION, "Bearer invalid").build(),
                MockServerHttpRequest.post(assignment).build(),
                MockServerHttpRequest.get(exposure).build(),
                MockServerHttpRequest.post(exposure + "/other").build()
        }) {
            var exchange = MockServerWebExchange.from(request);
            filter.filter(exchange, ex -> Mono.error(new AssertionError("Unexpected anonymous access"))).block();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }
}
