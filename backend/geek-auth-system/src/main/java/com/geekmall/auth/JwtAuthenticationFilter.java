package com.geekmall.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.security.AuthAccessKeys;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.JwtService;
import com.geekmall.common.security.TenantContext;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

@Component
class JwtAuthenticationFilter extends OncePerRequestFilter {
    private static final Set<String> PUBLIC_AUTH_PATHS = Set.of(
            "/api/v1/auth/login/password",
            "/api/v1/auth/register",
            "/api/v1/auth/refresh"
    );

    private final JwtService jwtService;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    JwtAuthenticationFilter(JwtService jwtService, StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.jwtService = jwtService;
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (PUBLIC_AUTH_PATHS.contains(request.getRequestURI())) {
            chain.doFilter(request, response);
            return;
        }

        String authorization = request.getHeader("Authorization");
        String rawToken = null;
        boolean cookieAuth = false;
        if (authorization != null && authorization.startsWith("Bearer ")) {
            rawToken = authorization.substring(7).trim();
        } else {
            String cookieToken = AuthCookieSupport.extractCookie(request, AuthCookieSupport.ACCESS_COOKIE);
            if (cookieToken != null) {
                rawToken = cookieToken;
                cookieAuth = true;
            }
        }

        try {
            if (rawToken != null && !rawToken.isBlank()) {
                AuthPrincipal principal = jwtService.parseVerified(rawToken).principal();
                if (Boolean.TRUE.equals(redis.hasKey(AuthAccessKeys.disabledUserKey(principal.userId())))) {
                    SecurityContextHolder.clearContext();
                    writeError(request, response, HttpServletResponse.SC_UNAUTHORIZED, "AU40101", "账号已停用，访问凭证已失效");
                    return;
                }
                if (Boolean.TRUE.equals(redis.hasKey(AuthAccessKeys.revokedTokenKey(rawToken)))) {
                    SecurityContextHolder.clearContext();
                    writeError(request, response, HttpServletResponse.SC_UNAUTHORIZED, "AU40101", "会话已退出，请重新登录");
                    return;
                }
                if (cookieAuth && AuthCookieSupport.isMutatingMethod(request.getMethod())
                        && !AuthCookieSupport.validCsrf(request)) {
                    SecurityContextHolder.clearContext();
                    writeError(request, response, HttpServletResponse.SC_FORBIDDEN, "AU40302", "CSRF 校验失败，请刷新页面重试");
                    return;
                }
                var authorities = principal.roles().stream()
                        .map(role -> new SimpleGrantedAuthority("ROLE_" + role)).toList();
                request.setAttribute(AuthCookieSupport.AUTH_ACCESS_TOKEN_ATTR, rawToken);
                SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(principal, cookieAuth ? "COOKIE" : "BEARER", authorities));
                TenantContext.setMerchantId(principal.merchantId());
            }
            chain.doFilter(request, response);
        } catch (JwtException | IllegalArgumentException exception) {
            SecurityContextHolder.clearContext();
            writeError(request, response, HttpServletResponse.SC_UNAUTHORIZED, "AU40101", "访问凭证无效或已过期");
        } finally {
            TenantContext.clear();
        }
    }

    private void writeError(HttpServletRequest request, HttpServletResponse response,
                            int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(),
                ApiResponse.failure(code, message, String.valueOf(request.getAttribute("requestId"))));
    }
}
