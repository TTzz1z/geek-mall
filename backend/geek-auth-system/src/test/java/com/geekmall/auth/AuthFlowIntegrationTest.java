package com.geekmall.auth;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.security.AuthAccessKeys;
import com.geekmall.common.security.JwtService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class AuthFlowIntegrationTest {
    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwtService;
    @Autowired StringRedisTemplate redis;

    @Test
    void loginRefreshRotationAndLogoutRevocationRoundTrip() throws Exception {
        MvcResult loginResult = loginResult("admin", "bearer-roundtrip");
        JsonNode tokens = objectMapper.readTree(loginResult.getResponse().getContentAsString());
        String accessToken1 = tokens.path("data").path("accessToken").asText();
        String refreshToken1 = tokens.path("data").path("refreshToken").asText();

        mockMvc.perform(get("/api/v1/admin/menus").header("Authorization", "Bearer " + accessToken1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.path == '/system/users')]").exists());

        MvcResult refreshResult = mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + refreshToken1 + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.refreshToken").isNotEmpty())
                .andReturn();
        JsonNode rotated = objectMapper.readTree(refreshResult.getResponse().getContentAsString());
        String accessToken2 = rotated.path("data").path("accessToken").asText();
        String refreshToken2 = rotated.path("data").path("refreshToken").asText();
        assertThat(refreshToken2).isNotEqualTo(refreshToken1);

        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Authorization", "Bearer " + accessToken2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + refreshToken2 + "\"}"))
                .andExpect(status().isOk());

        String revocationKey = AuthAccessKeys.revokedTokenKey(accessToken2);
        assertThat(redis.opsForValue().get(revocationKey)).isEqualTo("1");
        assertThat(redis.getExpire(revocationKey)).isBetween(1L, 900L);
        mockMvc.perform(get("/api/v1/auth/session").header("Authorization", "Bearer " + accessToken2))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AU40101"));

        // Revoked refresh token cannot mint a new pair.
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + refreshToken2 + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AU40103"));
    }

    @Test
    void round2PermissionsAreIssuedForTheIntendedRoles() throws Exception {
        assertThat(permissions("merchant_a")).contains("settlement:export", "aftersale:workflow:inspect",
                        "aftersale:workflow:repair", "aftersale:workflow:ship")
                .doesNotContain("settlement:export:any", "invoice:read:any", "aftersale:arbitration:decide");
        assertThat(permissions("admin")).contains("settlement:export:any", "invoice:read:any",
                "aftersale:arbitration:read", "aftersale:arbitration:decide");
        assertThat(permissions("operator")).contains("settlement:export:any", "invoice:read:any", "aftersale:arbitration:read")
                .doesNotContain("settlement:export", "aftersale:workflow:ship", "aftersale:arbitration:decide");
        assertThat(permissions("shopper")).doesNotContain("settlement:export", "settlement:export:any",
                "invoice:read:any", "aftersale:workflow:ship", "aftersale:arbitration:read");
    }

    @Test
    void reusingRotatedRefreshTokenIsRejectedAndRevokesTokenFamily() throws Exception {
        String deviceId = "reuse-detect-" + System.nanoTime();
        JsonNode initial = objectMapper.readTree(loginResult("merchant_a", deviceId).getResponse().getContentAsString());
        String r1 = initial.path("data").path("refreshToken").asText();

        String rotatedBody = mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + r1 + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String r2 = objectMapper.readTree(rotatedBody).path("data").path("refreshToken").asText();
        assertThat(r2).isNotEqualTo(r1);

        // Replaying old r1 must fail with 401 and revoke the entire device token family (including r2).
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + r1 + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AU40103"));

        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + r2 + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AU40103"));

        Integer reuseAudits = jdbc.queryForObject(
                "SELECT COUNT(1) FROM sys_operation_log WHERE module='AUTH' AND action='REFRESH_REUSE' AND target_id=?",
                Integer.class, deviceId);
        assertThat(reuseAudits).isNotNull().isGreaterThanOrEqualTo(1);
    }

    @Test
    void deactivatingUserImmediatelyRevokesAccessAndRefreshTokens() throws Exception {
        String adminAccess = objectMapper.readTree(loginResult("admin", "admin-disable-op").getResponse().getContentAsString())
                .path("data").path("accessToken").asText();
        JsonNode shopperTokens = objectMapper.readTree(loginResult("shopper", "shopper-disable-target").getResponse().getContentAsString());
        String shopperAccess = shopperTokens.path("data").path("accessToken").asText();
        String shopperRefresh = shopperTokens.path("data").path("refreshToken").asText();

        mockMvc.perform(get("/api/v1/auth/session").header("Authorization", "Bearer " + shopperAccess))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("shopper"));

        try {
            mockMvc.perform(post("/api/v1/admin/users/4/status?status=DISABLED")
                            .header("Authorization", "Bearer " + adminAccess))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("DISABLED"));

            mockMvc.perform(get("/api/v1/auth/session").header("Authorization", "Bearer " + shopperAccess))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("AU40101"));

            mockMvc.perform(post("/api/v1/auth/refresh")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"refreshToken\":\"" + shopperRefresh + "\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("AU40103"));
        } finally {
            mockMvc.perform(post("/api/v1/admin/users/4/status?status=ENABLED")
                            .header("Authorization", "Bearer " + adminAccess))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void cookieAuthSupportsSameOriginSessionAndEnforcesDoubleSubmitCsrf() throws Exception {
        MvcResult loginRes = loginResult("admin", "cookie-session-test");
        List<String> setCookies = loginRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        Map<String, String> cookieValues = parseCookieValues(setCookies);

        assertThat(setCookies).anyMatch(h -> h.startsWith("geek_access_token=") && h.contains("HttpOnly") && h.contains("SameSite=Lax") && h.contains("Path=/api"));
        assertThat(setCookies).anyMatch(h -> h.startsWith("geek_refresh_token=") && h.contains("HttpOnly") && h.contains("SameSite=Lax") && h.contains("Path=/api/v1/auth"));
        assertThat(setCookies).anyMatch(h -> h.startsWith("geek_csrf=") && !h.contains("HttpOnly") && h.contains("SameSite=Lax") && h.contains("Path=/"));

        String accessCookie = cookieValues.get(AuthCookieSupport.ACCESS_COOKIE);
        String refreshCookie = cookieValues.get(AuthCookieSupport.REFRESH_COOKIE);
        String csrfCookie = cookieValues.get(AuthCookieSupport.CSRF_COOKIE);
        assertThat(accessCookie).isNotBlank();
        assertThat(refreshCookie).isNotBlank();
        assertThat(csrfCookie).hasSizeGreaterThanOrEqualTo(16);

        // Safe GET works with HttpOnly cookie and no Authorization header.
        mockMvc.perform(get("/api/v1/auth/session")
                        .cookie(new Cookie(AuthCookieSupport.ACCESS_COOKIE, accessCookie)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("admin"));

        // Mutating cookie request WITHOUT CSRF header -> 403 AU40302.
        mockMvc.perform(post("/api/v1/auth/logout")
                        .cookie(new Cookie(AuthCookieSupport.ACCESS_COOKIE, accessCookie),
                                new Cookie(AuthCookieSupport.REFRESH_COOKIE, refreshCookie),
                                new Cookie(AuthCookieSupport.CSRF_COOKIE, csrfCookie)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AU40302"));

        // Mutating cookie request WITH mismatched CSRF header -> 403 AU40302.
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header(AuthCookieSupport.CSRF_HEADER, "wrong-csrf-token-value-12345")
                        .cookie(new Cookie(AuthCookieSupport.ACCESS_COOKIE, accessCookie),
                                new Cookie(AuthCookieSupport.REFRESH_COOKIE, refreshCookie),
                                new Cookie(AuthCookieSupport.CSRF_COOKIE, csrfCookie)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AU40302"));

        // Cookie-driven refresh WITHOUT CSRF header -> 403 AU40302.
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .cookie(new Cookie(AuthCookieSupport.REFRESH_COOKIE, refreshCookie),
                                new Cookie(AuthCookieSupport.CSRF_COOKIE, csrfCookie)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AU40302"));

        // Cookie-driven refresh WITH matching CSRF header -> 200 and rotated cookies.
        MvcResult refreshedRes = mockMvc.perform(post("/api/v1/auth/refresh")
                        .header(AuthCookieSupport.CSRF_HEADER, csrfCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .cookie(new Cookie(AuthCookieSupport.REFRESH_COOKIE, refreshCookie),
                                new Cookie(AuthCookieSupport.CSRF_COOKIE, csrfCookie)))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, String> rotatedCookies = parseCookieValues(refreshedRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE));
        String rotatedAccess = rotatedCookies.get(AuthCookieSupport.ACCESS_COOKIE);
        String rotatedRefresh = rotatedCookies.get(AuthCookieSupport.REFRESH_COOKIE);
        String rotatedCsrf = rotatedCookies.get(AuthCookieSupport.CSRF_COOKIE);
        assertThat(rotatedRefresh).isNotBlank().isNotEqualTo(refreshCookie);

        // Cookie-driven logout WITH matching rotated CSRF header -> 200 and clears cookies.
        MvcResult logoutRes = mockMvc.perform(post("/api/v1/auth/logout")
                        .header(AuthCookieSupport.CSRF_HEADER, rotatedCsrf)
                        .cookie(new Cookie(AuthCookieSupport.ACCESS_COOKIE, rotatedAccess),
                                new Cookie(AuthCookieSupport.REFRESH_COOKIE, rotatedRefresh),
                                new Cookie(AuthCookieSupport.CSRF_COOKIE, rotatedCsrf)))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(logoutRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .anyMatch(h -> h.startsWith("geek_access_token=") && h.contains("Max-Age=0"));

        // Revoked cookie access token is immediately rejected.
        mockMvc.perform(get("/api/v1/auth/session")
                        .cookie(new Cookie(AuthCookieSupport.ACCESS_COOKIE, rotatedAccess)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AU40101"));
    }

    @Test
    void syntheticUnauthorizedAndMismatchedRoleRequestsAreRejected() throws Exception {
        mockMvc.perform(get("/api/v1/admin/users"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AU40101"));

        mockMvc.perform(get("/api/v1/auth/session").header("Authorization", "Bearer forged.jwt.signature"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AU40101"));

        String buyerToken = objectMapper.readTree(loginResult("shopper", "rbac-buyer").getResponse().getContentAsString())
                .path("data").path("accessToken").asText();
        mockMvc.perform(get("/api/v1/admin/users").header("Authorization", "Bearer " + buyerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AU40301"));
        mockMvc.perform(post("/api/v1/admin/users/2/status?status=DISABLED").header("Authorization", "Bearer " + buyerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AU40301"));
        mockMvc.perform(get("/api/v1/admin/audit-logs").header("Authorization", "Bearer " + buyerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AU40301"));

        String merchantToken = objectMapper.readTree(loginResult("merchant_a", "rbac-merchant").getResponse().getContentAsString())
                .path("data").path("accessToken").asText();
        mockMvc.perform(get("/api/v1/admin/users").header("Authorization", "Bearer " + merchantToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AU40301"));
        mockMvc.perform(put("/api/v1/admin/roles/20/menus")
                        .header("Authorization", "Bearer " + merchantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[100]"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AU40301"));
    }

    @Test
    void authAndRequestLogsDoNotLeakSecretsOrPii() throws Exception {
        Logger pkgLogger = (Logger) LoggerFactory.getLogger("com.geekmall.auth");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        pkgLogger.addAppender(appender);
        try {
            MvcResult loginRes = loginResult("merchant_b", "pii-log-check");
            JsonNode tokens = objectMapper.readTree(loginRes.getResponse().getContentAsString());
            String access = tokens.path("data").path("accessToken").asText();
            String refresh = tokens.path("data").path("refreshToken").asText();

            MvcResult refreshRes = mockMvc.perform(post("/api/v1/auth/refresh")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"refreshToken\":\"" + refresh + "\"}"))
                    .andExpect(status().isOk())
                    .andReturn();
            String rotatedRefresh = objectMapper.readTree(refreshRes.getResponse().getContentAsString())
                    .path("data").path("refreshToken").asText();

            // Trigger reuse warning log too.
            mockMvc.perform(post("/api/v1/auth/refresh")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"refreshToken\":\"" + refresh + "\"}"))
                    .andExpect(status().isUnauthorized());

            mockMvc.perform(post("/api/v1/auth/logout")
                            .header("Authorization", "Bearer " + access)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"refreshToken\":\"" + rotatedRefresh + "\"}"))
                    .andExpect(status().isOk());

            List<String> rendered = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(rendered).isNotEmpty();
            for (String line : rendered) {
                assertThat(line).doesNotContain("Geek@123");
                assertThat(line).doesNotContain(access);
                assertThat(line).doesNotContain(refresh);
                assertThat(line).doesNotContain(rotatedRefresh);
                assertThat(line).doesNotContain("Bearer ");
                assertThat(line).doesNotContain("geek_access_token");
            }
        } finally {
            pkgLogger.detachAppender(appender);
            appender.stop();
        }
    }

    private MvcResult loginResult(String username, String deviceId) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login/password")
                        .header("X-Device-Id", deviceId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"Geek@123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andReturn();
    }

    private Set<String> permissions(String username) throws Exception {
        var login = loginResult(username, "round2-rbac");
        String token = objectMapper.readTree(login.getResponse().getContentAsString()).path("data").path("accessToken").asText();
        return jwtService.parseVerified(token).principal().permissions();
    }

    private static Map<String, String> parseCookieValues(List<String> setCookies) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String header : setCookies) {
            int semi = header.indexOf(';');
            String pair = semi >= 0 ? header.substring(0, semi) : header;
            int eq = pair.indexOf('=');
            if (eq > 0) {
                map.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
            }
        }
        return map;
    }
}
