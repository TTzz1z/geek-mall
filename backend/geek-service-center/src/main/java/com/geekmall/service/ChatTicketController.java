package com.geekmall.service;

import com.geekmall.common.api.ApiResponse;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;

@RestController
class ChatTicketController {
    static final String PATH = "/api/v1/service/ws-ticket";
    private final ChatTickets tickets;

    ChatTicketController(ChatTickets tickets) {
        this.tickets = tickets;
    }

    @PostMapping(PATH)
    ResponseEntity<ApiResponse<ChatTickets.Issued>> issue(@Valid @RequestBody Request body, HttpServletRequest request) {
        String requestId = String.valueOf(request.getAttribute("requestId"));
        try {
            String origin = origin(request);
            tickets.requireOrigin(origin);
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(ApiResponse.success(tickets.issue(token(request), origin, body.sessionNo(), requestId), requestId));
        } catch (ChatTickets.Failure e) {
            return failure(e.status, requestId);
        } catch (JwtException | IllegalArgumentException e) {
            return failure(401, requestId);
        }
    }

    static String origin(HttpServletRequest request) {
        var origins = Collections.list(request.getHeaders(HttpHeaders.ORIGIN));
        return origins.size() == 1 ? origins.getFirst() : null;
    }

    private static String token(HttpServletRequest request) {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authorization != null) {
            if (!authorization.startsWith("Bearer ") || authorization.length() == 7) throw new ChatTickets.Failure(401);
            return authorization.substring(7);
        }
        String token = cookie(request, "geek_access_token");
        if (token == null || token.isBlank()) throw new ChatTickets.Failure(401);
        String csrf = cookie(request, "geek_csrf");
        String supplied = request.getHeader("X-CSRF-Token");
        if (csrf == null || supplied == null || csrf.isBlank() || !MessageDigest.isEqual(
                csrf.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ChatTickets.Failure(403);
        }
        return token;
    }

    private static String cookie(HttpServletRequest request, String name) {
        if (request.getCookies() == null) return null;
        String value = null;
        for (var cookie : request.getCookies()) {
            if (!name.equals(cookie.getName())) continue;
            if (value != null) throw new ChatTickets.Failure(403);
            value = cookie.getValue();
        }
        return value;
    }

    private static ResponseEntity<ApiResponse<ChatTickets.Issued>> failure(int status, String requestId) {
        String message = switch (status) {
            case 401 -> "请先登录或刷新会话";
            case 403 -> "无权访问该会话";
            default -> "聊天服务暂不可用";
        };
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(new ApiResponse<>("SC" + status + "10", message, null, requestId, java.time.Instant.now()));
    }

    record Request(@NotBlank @Size(max = 64) String sessionNo) {}
}
