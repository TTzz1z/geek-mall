package com.geekmall.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.security.AuthAccessKeys;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.JwtService;
import io.jsonwebtoken.JwtException;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Set;
import java.util.regex.Pattern;

@Component
class GatewayAuthenticationFilter implements GlobalFilter, Ordered {
    static final String ACCESS_COOKIE = "geek_access_token";
    static final String CSRF_COOKIE = "geek_csrf";
    static final String CSRF_HEADER = "X-CSRF-Token";
    private static final Pattern AB_ASSIGNMENT = Pattern.compile("/api/v1/marketing/ab/[^/;]+");
    private static final Pattern AB_EXPOSURE = Pattern.compile("/api/v1/marketing/ab/[^/;]+/exposures");

    private static final Set<HttpMethod> MUTATING_METHODS = Set.of(
            HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE
    );

    private final JwtService jwtService;
    private final ObjectMapper objectMapper;
    private final ReactiveStringRedisTemplate redis;

    GatewayAuthenticationFilter(JwtService jwtService, ObjectMapper objectMapper, ReactiveStringRedisTemplate redis) {
        this.jwtService = jwtService;
        this.objectMapper = objectMapper;
        this.redis = redis;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (isInternalPath(path)) {
            return writeError(exchange, HttpStatus.FORBIDDEN, "AU40304", "禁止通过网关访问内部服务接口");
        }
        if (ServiceChatWebSocket.isUpgrade(exchange.getRequest()) || isPublic(path)) {
            return chain.filter(exchange);
        }

        String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        HttpMethod method = exchange.getRequest().getMethod();
        if (isOptionalAbAuthentication(method, path) && authorization == null
                && !exchange.getRequest().getCookies().containsKey(ACCESS_COOKIE)) {
            return chain.filter(exchange);
        }
        final String token;
        final boolean cookieAuth;
        if (authorization != null && authorization.startsWith("Bearer ")) {
            token = authorization.substring(7).trim();
            cookieAuth = false;
        } else {
            String cookieToken = cookieValue(exchange, ACCESS_COOKIE);
            if (cookieToken == null) {
                return writeError(exchange, HttpStatus.UNAUTHORIZED, "AU40101", "缺少访问凭证");
            }
            token = cookieToken;
            cookieAuth = true;
        }

        if (token.isBlank()) {
            return writeError(exchange, HttpStatus.UNAUTHORIZED, "AU40101", "缺少访问凭证");
        }

        final AuthPrincipal principal;
        try {
            principal = jwtService.parseVerified(token).principal();
        } catch (JwtException | IllegalArgumentException exception) {
            return writeError(exchange, HttpStatus.UNAUTHORIZED, "AU40101", "访问凭证无效或已过期");
        }

        if (cookieAuth && isMutatingMethod(method) && !validCsrf(exchange)) {
            return writeError(exchange, HttpStatus.FORBIDDEN, "AU40302", "CSRF 校验失败，请刷新页面重试");
        }

        return redis.hasKey(AuthAccessKeys.disabledUserKey(principal.userId()))
                .defaultIfEmpty(false)
                .flatMap(disabled -> {
                    if (Boolean.TRUE.equals(disabled)) {
                        return writeError(exchange, HttpStatus.UNAUTHORIZED, "AU40101", "账号已停用，访问凭证已失效");
                    }
                    return redis.hasKey(AuthAccessKeys.revokedTokenKey(token))
                            .defaultIfEmpty(false)
                            .flatMap(revoked -> {
                                if (Boolean.TRUE.equals(revoked)) {
                                    return writeError(exchange, HttpStatus.UNAUTHORIZED, "AU40101", "会话已退出，请重新登录");
                                }
                                if (cookieAuth) {
                                    ServerWebExchange bridged = exchange.mutate()
                                            .request(builder -> builder.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                                            .build();
                                    return chain.filter(bridged);
                                }
                                return chain.filter(exchange);
                            });
                });
    }

    private boolean isInternalPath(String path) {
        return path.startsWith("/internal/")
                || path.startsWith("/api/v1/internal/")
                || path.contains("/internal/");
    }

    private boolean isPublic(String path) {
        return path.equals("/api/v1/auth/login/password") || path.equals("/api/v1/auth/register")
                || path.equals("/api/v1/auth/refresh")
                || path.startsWith("/api/v1/payments/callback/")
                || (path.startsWith("/api/v1/products/") && !path.startsWith("/api/v1/products/compare"))
                || path.equals("/api/v1/products/categories/tree") || path.equals("/api/v1/products/brands")
                || path.startsWith("/api/v1/search/") || path.startsWith("/api/v1/shops/")
                || path.startsWith("/api/v1/cms/pages/")
                || path.equals("/api/v1/marketing/seckill/sessions")
                || path.startsWith("/actuator/health") || path.startsWith("/actuator/prometheus")
                || path.startsWith("/actuator/info") || path.startsWith("/v3/api-docs")
                || path.startsWith("/swagger-ui");
    }

    private static boolean isOptionalAbAuthentication(HttpMethod method, String path) {
        return (HttpMethod.GET.equals(method) && AB_ASSIGNMENT.matcher(path).matches())
                || (HttpMethod.POST.equals(method) && AB_EXPOSURE.matcher(path).matches());
    }

    private static boolean isMutatingMethod(HttpMethod method) {
        return method != null && MUTATING_METHODS.contains(method);
    }

    private static String cookieValue(ServerWebExchange exchange, String name) {
        HttpCookie cookie = exchange.getRequest().getCookies().getFirst(name);
        if (cookie == null || cookie.getValue() == null || cookie.getValue().isBlank()) {
            return null;
        }
        return cookie.getValue().trim();
    }

    private static boolean validCsrf(ServerWebExchange exchange) {
        String cookieVal = cookieValue(exchange, CSRF_COOKIE);
        String headerVal = exchange.getRequest().getHeaders().getFirst(CSRF_HEADER);
        if (cookieVal == null || headerVal == null) {
            return false;
        }
        String trimmedHeader = headerVal.trim();
        if (cookieVal.length() < 16 || trimmedHeader.length() < 16) {
            return false;
        }
        return MessageDigest.isEqual(
                cookieVal.getBytes(StandardCharsets.UTF_8),
                trimmedHeader.getBytes(StandardCharsets.UTF_8));
    }

    private Mono<Void> writeError(ServerWebExchange exchange, HttpStatus status, String code, String message) {
        exchange.getResponse().setStatusCode(status);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        try {
            String requestId = exchange.getResponse().getHeaders().getFirst("X-Request-Id");
            byte[] body = objectMapper.writeValueAsBytes(
                    new ApiResponse<Void>(code, message, null, requestId, Instant.now()));
            DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(body);
            return exchange.getResponse().writeWith(Mono.just(buffer));
        } catch (Exception exception) {
            return exchange.getResponse().setComplete();
        }
    }

    @Override
    public int getOrder() {
        return -90;
    }
}
