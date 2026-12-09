package com.geekmall.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthAccessKeys;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.JwtService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Component
class ChatTickets {
    static final String PATH = "/ws/service/chat";
    private static final String KEY_PREFIX = "service:ws-ticket:v1:";
    private static final Duration MAX_TTL = Duration.ofSeconds(30);
    private static final Pattern QUERY = Pattern.compile("ticket=([A-Za-z0-9_-]{42}[AEIMQUYcgkosw048])");
    private static final DefaultRedisScript<String> CONSUME = new DefaultRedisScript<>("""
            local value = redis.call('GET', KEYS[1])
            if not value then return nil end
            local ticket = cjson.decode(value)
            if ticket.path ~= ARGV[1] or ticket.origin ~= ARGV[2] then return 'FORBIDDEN' end
            redis.call('DEL', KEYS[1])
            return value
            """, String.class);
    private static final DefaultRedisScript<Long> ACCESS_BLOCKED = new DefaultRedisScript<>("""
            return redis.call('EXISTS', KEYS[1]) + redis.call('EXISTS', KEYS[2])
            """, Long.class);

    private final JwtService jwt;
    private final ChatAccess access;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final Set<String> origins;
    private final SecureRandom random = new SecureRandom();

    ChatTickets(JwtService jwt, ChatAccess access, StringRedisTemplate redis, ObjectMapper mapper,
                @Value("${SERVICE_WS_ALLOWED_ORIGINS:}") String extraOrigins) {
        this.jwt = jwt;
        this.access = access;
        this.redis = redis;
        this.mapper = mapper;
        var allowed = new HashSet<>(Set.of("http://127.0.0.1:8088", "http://127.0.0.1:8089", "http://127.0.0.1:8090"));
        for (String value : extraOrigins.split(",")) {
            String origin = value.strip();
            if (origin.isEmpty()) continue;
            var uri = URI.create(origin);
            String authority = uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                    || !authority.equals(uri.getRawAuthority()) || !uri.getRawPath().isEmpty() || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) {
                throw new IllegalArgumentException("Invalid SERVICE_WS_ALLOWED_ORIGINS entry");
            }
            allowed.add(origin);
        }
        origins = Set.copyOf(allowed);
    }

    Set<String> origins() {
        return origins;
    }

    void requireOrigin(String origin) {
        if (origin == null || !origins.contains(origin)) throw new Failure(403);
    }

    Issued issue(String token, String origin, String sessionNo, Object requestId) {
        requireOrigin(origin);
        var verified = jwt.parseVerified(token);
        AuthPrincipal principal = verified.principal();
        var ticket = new Ticket(PATH, origin, sessionNo, principal.userId(), principal.audience(),
                principal.roles().stream().filter(Set.of("USER", "CS_AGENT", "SYSTEM_ADMIN")::contains)
                        .collect(java.util.stream.Collectors.toUnmodifiableSet()),
                verified.expiresAt(), AuthAccessKeys.revokedTokenKey(token));
        check(ticket);
        String value;
        try {
            value = mapper.writeValueAsString(ticket);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode WebSocket ticket", e);
        }
        if (ChatAccess.admin(principal)) access.audit("WS_TICKET", principal, sessionNo, null, requestId);

        for (int attempt = 0; attempt < 3; attempt++) {
            var bytes = new byte[32];
            random.nextBytes(bytes);
            String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            Instant now = Instant.now();
            long ttlMillis = Math.min(MAX_TTL.toMillis(), Duration.between(now, ticket.jwtExpiry()).toMillis());
            if (ttlMillis <= 0) throw new Failure(401);
            try {
                if (Boolean.TRUE.equals(redis.execute((RedisCallback<Boolean>) connection -> connection.stringCommands()
                        .set(key(secret).getBytes(StandardCharsets.US_ASCII), value.getBytes(StandardCharsets.UTF_8),
                                Expiration.milliseconds(ttlMillis), RedisStringCommands.SetOption.ifAbsent())))) {
                    return new Issued(secret, now.plusMillis(ttlMillis), PATH);
                }
            } catch (DataAccessException e) {
                throw new Failure(503);
            }
        }
        throw new Failure(503);
    }

    Ticket redeem(String path, String origin, String rawQuery) {
        if (!PATH.equals(path) || rawQuery == null) throw new Failure(401);
        var match = QUERY.matcher(rawQuery);
        if (!match.matches()) throw new Failure(401);
        requireOrigin(origin);
        String value;
        try {
            value = redis.execute(CONSUME, List.of(key(match.group(1))), path, origin);
        } catch (DataAccessException e) {
            throw new Failure(503);
        }
        if (value == null) throw new Failure(401);
        if ("FORBIDDEN".equals(value)) throw new Failure(403);
        Ticket ticket;
        try {
            ticket = mapper.readValue(value, Ticket.class);
        } catch (JsonProcessingException e) {
            throw new Failure(401);
        }
        check(ticket);
        return ticket;
    }

    void check(Ticket ticket) {
        if (!ticket.jwtExpiry().isAfter(Instant.now())) throw new Failure(401);
        try {
            Long blocked = redis.execute(ACCESS_BLOCKED,
                    List.of(AuthAccessKeys.disabledUserKey(ticket.callerId()), ticket.revokedTokenKey()));
            if (blocked == null) throw new Failure(503);
            if (blocked > 0) throw new Failure(403);
        } catch (DataAccessException e) {
            throw new Failure(503);
        }
        try {
            Map<String, Object> session = access.session(ticket.sessionNo(), false);
            access.require(session, ticket.principal());
            ServiceStateMachine.requireSessionOpenForChat(String.valueOf(session.get("status")));
        } catch (BusinessException e) {
            throw new Failure(403);
        }
        if (!ticket.jwtExpiry().isAfter(Instant.now())) throw new Failure(401);
    }

    private static String key(String ticket) {
        try {
            var hash = MessageDigest.getInstance("SHA-256").digest(ticket.getBytes(StandardCharsets.US_ASCII));
            return KEY_PREFIX + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    record Ticket(String path, String origin, String sessionNo, long callerId, String audience, Set<String> roles,
                  Instant jwtExpiry, String revokedTokenKey) {
        AuthPrincipal principal() {
            return new AuthPrincipal(callerId, "", audience, null, null, roles, Set.of());
        }
    }

    record Issued(String ticket, Instant expiresAt, String wsPath) {}

    static final class Failure extends RuntimeException {
        final int status;

        Failure(int status) {
            this.status = status;
        }
    }
}
