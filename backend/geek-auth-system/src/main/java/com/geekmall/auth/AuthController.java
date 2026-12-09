package com.geekmall.auth;

import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
class AuthController {
    private final AuthService authService;
    private final AuthProperties properties;

    AuthController(AuthService authService, AuthProperties properties) {
        this.authService = authService;
        this.properties = properties;
    }

    @PostMapping("/auth/login/password")
    ApiResponse<AuthService.TokenPair> login(@Valid @RequestBody LoginRequest body,
                                             HttpServletRequest request, HttpServletResponse response) {
        String deviceId = request.getHeader("X-Device-Id");
        String reqId = requestId(request);
        AuthService.TokenPair tokens = authService.login(body.username(), body.password().toCharArray(), deviceId, reqId);
        AuthCookieSupport.setAuthCookies(request, response, tokens, properties);
        return ApiResponse.success(tokens, reqId);
    }

    @PostMapping("/auth/register")
    ApiResponse<AuthService.TokenPair> register(@Valid @RequestBody RegisterRequest body,
                                                HttpServletRequest request, HttpServletResponse response) {
        String deviceId = request.getHeader("X-Device-Id");
        String reqId = requestId(request);
        AuthService.TokenPair tokens = authService.register(body.username(), body.password().toCharArray(), deviceId, reqId);
        AuthCookieSupport.setAuthCookies(request, response, tokens, properties);
        return ApiResponse.success(tokens, reqId);
    }

    @PostMapping("/auth/refresh")
    ApiResponse<AuthService.TokenPair> refresh(@Valid @RequestBody(required = false) RefreshRequest body,
                                               HttpServletRequest request, HttpServletResponse response) {
        String reqId = requestId(request);
        String refreshToken = body == null ? null : body.refreshToken();
        if (refreshToken == null || refreshToken.isBlank()) {
            refreshToken = AuthCookieSupport.extractCookie(request, AuthCookieSupport.REFRESH_COOKIE);
            if (refreshToken == null || refreshToken.isBlank()) {
                throw new BusinessException("AU40103", "缺少刷新凭证");
            }
            if (!AuthCookieSupport.validCsrf(request)) {
                throw new BusinessException("AU40302", "CSRF 校验失败，请刷新页面重试");
            }
        }
        AuthService.TokenPair rotated = authService.refresh(refreshToken, reqId);
        AuthCookieSupport.setAuthCookies(request, response, rotated, properties);
        return ApiResponse.success(rotated, reqId);
    }

    @PostMapping("/auth/logout")
    ApiResponse<Void> logout(@Valid @RequestBody(required = false) RefreshRequest body,
                             @AuthenticationPrincipal AuthPrincipal principal,
                             HttpServletRequest request, HttpServletResponse response) {
        String reqId = requestId(request);
        String refreshToken = body == null ? null : body.refreshToken();
        if (refreshToken == null || refreshToken.isBlank()) {
            refreshToken = AuthCookieSupport.extractCookie(request, AuthCookieSupport.REFRESH_COOKIE);
        }
        String accessToken = resolveAccessToken(request);
        authService.logout(refreshToken, accessToken, principal.userId(), reqId);
        AuthCookieSupport.clearAuthCookies(request, response, properties);
        return ApiResponse.success(null, reqId);
    }

    @GetMapping("/auth/session")
    ApiResponse<AuthPrincipal> session(@AuthenticationPrincipal AuthPrincipal principal, HttpServletRequest request) {
        return ApiResponse.success(principal, requestId(request));
    }

    @GetMapping("/admin/menus")
    ApiResponse<List<AuthService.MenuItem>> menus(@AuthenticationPrincipal AuthPrincipal principal,
                                                   HttpServletRequest request) {
        return ApiResponse.success(authService.menus(principal.userId()), requestId(request));
    }

    @GetMapping("/admin/menus/catalog")
    @PreAuthorize("@rbac.has('system:user:view')")
    ApiResponse<List<AuthService.MenuItem>> menuCatalog(HttpServletRequest request) {
        return ApiResponse.success(authService.allMenus(), requestId(request));
    }

    @GetMapping("/admin/users")
    @PreAuthorize("@rbac.has('system:user:view')")
    ApiResponse<List<AuthService.UserSummary>> users(HttpServletRequest request) {
        return ApiResponse.success(authService.adminUsers(), requestId(request));
    }

    @PostMapping("/admin/users/{id}/status")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    ApiResponse<AuthService.UserSummary> setUserStatus(@PathVariable long id,
                                                       @RequestParam String status,
                                                       @AuthenticationPrincipal AuthPrincipal principal,
                                                       HttpServletRequest request) {
        String reqId = requestId(request);
        return ApiResponse.success(authService.setUserStatus(id, status, principal.userId(), reqId), reqId);
    }

    @GetMapping("/admin/roles")
    @PreAuthorize("@rbac.has('system:user:view')")
    ApiResponse<List<AuthService.RoleSummary>> roles(HttpServletRequest request) {
        return ApiResponse.success(authService.adminRoles(), requestId(request));
    }

    @GetMapping("/admin/roles/{id}/menus")
    @PreAuthorize("@rbac.has('system:user:view')")
    ApiResponse<List<Long>> roleMenus(@PathVariable long id, HttpServletRequest request) {
        return ApiResponse.success(authService.roleMenuIds(id), requestId(request));
    }

    @PutMapping("/admin/roles/{id}/menus")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    ApiResponse<Map<String, Object>> replaceRoleMenus(@PathVariable long id,
                                                      @RequestBody List<Long> menuIds,
                                                      HttpServletRequest request) {
        return ApiResponse.success(authService.replaceRoleMenus(id, menuIds == null ? List.of() : menuIds),
                requestId(request));
    }

    @GetMapping("/admin/audit-logs")
    @PreAuthorize("@rbac.has('system:user:view')")
    ApiResponse<List<AuthService.AuditLog>> auditLogs(@RequestParam(required = false) Integer limit,
                                                      HttpServletRequest request) {
        return ApiResponse.success(authService.adminAuditLogs(limit == null ? 100 : limit), requestId(request));
    }

    private static String resolveAccessToken(HttpServletRequest request) {
        Object attr = request.getAttribute(AuthCookieSupport.AUTH_ACCESS_TOKEN_ATTR);
        if (attr instanceof String token && !token.isBlank()) {
            return token;
        }
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")) {
            return authorization.substring(7).trim();
        }
        return AuthCookieSupport.extractCookie(request, AuthCookieSupport.ACCESS_COOKIE);
    }

    private static String requestId(HttpServletRequest request) {
        return String.valueOf(request.getAttribute("requestId"));
    }

    record LoginRequest(@NotBlank @Size(max = 64) String username,
                        @NotBlank @Size(min = 8, max = 128) String password) {
    }

    record RegisterRequest(@NotBlank @Size(min = 4, max = 32) String username,
                           @NotBlank @Size(min = 8, max = 64) String password) {
    }

    record RefreshRequest(@Size(max = 256) String refreshToken) {
    }
}
