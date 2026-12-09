package com.geekmall.auth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;

final class AuthCookieSupport {
    static final String ACCESS_COOKIE = "geek_access_token";
    static final String REFRESH_COOKIE = "geek_refresh_token";
    static final String CSRF_COOKIE = "geek_csrf";
    static final String CSRF_HEADER = "X-CSRF-Token";
    static final String REVOKED_TOKEN_PREFIX = "auth:token:revoked:";
    static final String AUTH_ACCESS_TOKEN_ATTR = "authAccessToken";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Set<String> MUTATING_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    private AuthCookieSupport() {
    }

    static String secureRandomToken() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    static String revokedTokenKey(String accessToken) {
        return REVOKED_TOKEN_PREFIX + sha256(accessToken);
    }

    static String extractCookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return cookie.getValue().trim();
            }
        }
        return null;
    }

    static boolean isMutatingMethod(String method) {
        return method != null && MUTATING_METHODS.contains(method.toUpperCase());
    }

    static boolean validCsrf(HttpServletRequest request) {
        String cookieVal = extractCookie(request, CSRF_COOKIE);
        String headerVal = request.getHeader(CSRF_HEADER);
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

    static void setAuthCookies(HttpServletRequest request, HttpServletResponse response,
                               AuthService.TokenPair tokens, AuthProperties properties) {
        boolean secure = isSecureRequest(request, properties);
        String sameSite = properties.cookieSameSite();
        long accessMaxAge = Math.max(1L, properties.accessTtl().toSeconds());
        long refreshMaxAge = Math.max(1L, properties.refreshTtl().toSeconds());

        ResponseCookie accessCookie = ResponseCookie.from(ACCESS_COOKIE, tokens.accessToken())
                .httpOnly(true)
                .secure(secure)
                .sameSite(sameSite)
                .path("/api")
                .maxAge(accessMaxAge)
                .build();
        ResponseCookie refreshCookie = ResponseCookie.from(REFRESH_COOKIE, tokens.refreshToken())
                .httpOnly(true)
                .secure(secure)
                .sameSite(sameSite)
                .path("/api/v1/auth")
                .maxAge(refreshMaxAge)
                .build();
        ResponseCookie csrfCookie = ResponseCookie.from(CSRF_COOKIE, secureRandomToken())
                .httpOnly(false)
                .secure(secure)
                .sameSite(sameSite)
                .path("/")
                .maxAge(refreshMaxAge)
                .build();

        response.addHeader(HttpHeaders.SET_COOKIE, accessCookie.toString());
        response.addHeader(HttpHeaders.SET_COOKIE, refreshCookie.toString());
        response.addHeader(HttpHeaders.SET_COOKIE, csrfCookie.toString());
    }

    static void clearAuthCookies(HttpServletRequest request, HttpServletResponse response, AuthProperties properties) {
        boolean secure = isSecureRequest(request, properties);
        String sameSite = properties.cookieSameSite();

        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(ACCESS_COOKIE, "")
                .httpOnly(true).secure(secure).sameSite(sameSite).path("/api").maxAge(0).build().toString());
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(REFRESH_COOKIE, "")
                .httpOnly(true).secure(secure).sameSite(sameSite).path("/api/v1/auth").maxAge(0).build().toString());
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(CSRF_COOKIE, "")
                .httpOnly(false).secure(secure).sameSite(sameSite).path("/").maxAge(0).build().toString());
    }

    private static boolean isSecureRequest(HttpServletRequest request, AuthProperties properties) {
        if (Boolean.TRUE.equals(properties.cookieSecure())) {
            return true;
        }
        String forwardedProto = request.getHeader("X-Forwarded-Proto");
        return request.isSecure() || "https".equalsIgnoreCase(forwardedProto);
    }
}
