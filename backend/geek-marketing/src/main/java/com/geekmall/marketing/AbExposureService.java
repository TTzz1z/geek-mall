package com.geekmall.marketing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AnalyticsActorKeys;
import com.geekmall.common.security.AuthPrincipal;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
class AbExposureService {
    static final String VISITOR_COOKIE = "geek_ab_visitor";
    private static final String COOKIE_PATH = "/api/v1/marketing/ab";
    private static final String EVENT_TYPE = "marketing.ab.exposed.v1";
    private static final Pattern UUID_V4 = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}-[89aAbB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}");
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final MarketingEventStore events;
    private final byte[] analyticsKey;
    private final byte[] signingKey;
    private final Clock clock;

    @Autowired
    AbExposureService(JdbcTemplate jdbc, ObjectMapper mapper, MarketingEventStore events,
                      @Value("${geek.analytics.actor-key}") String analyticsKey,
                      @Value("${geek.analytics.ab-signing-key}") String signingKey) {
        this(jdbc, mapper, events, analyticsKey, signingKey, Clock.systemUTC());
    }

    AbExposureService(JdbcTemplate jdbc, ObjectMapper mapper, MarketingEventStore events,
                      String analyticsKey, String signingKey, Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.events = events;
        this.analyticsKey = analyticsKey.getBytes(StandardCharsets.UTF_8);
        this.signingKey = signingKey.getBytes(StandardCharsets.UTF_8);
        this.clock = clock;
    }

    Actor actor(AuthPrincipal principal, HttpServletRequest request, HttpServletResponse response) {
        if (principal != null) {
            return new Actor(AnalyticsActorKeys.user(analyticsKey, principal.userId()), "USER");
        }
        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                if (!VISITOR_COOKIE.equals(cookie.getName())) continue;
                String id = verify("visitor", cookie.getValue(), 256);
                if (id != null && UUID_V4.matcher(id).matches()) {
                    return new Actor(AnalyticsActorKeys.visitor(analyticsKey, id), "VISITOR");
                }
            }
        }
        if (response == null) throw conflict();
        String id = UUID.randomUUID().toString();
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(VISITOR_COOKIE, sign("visitor", id))
                .path(COOKIE_PATH).httpOnly(true).sameSite("Lax").secure(request.isSecure())
                .maxAge(Duration.ofDays(365)).build().toString());
        return new Actor(AnalyticsActorKeys.visitor(analyticsKey, id), "VISITOR");
    }

    static String session(HttpServletRequest request) {
        String value = request.getHeader("X-Analytics-Session-Id");
        if (value == null) return null;
        if (!UUID_V4.matcher(value).matches()) throw new BusinessException("MK40016", "无效的分析会话编号");
        return UUID.fromString(value).toString();
    }

    void addProof(Map<String, Object> data, long assignmentId, Actor actor, String session,
                  String experiment, String variant, String page, String version) {
        Instant expiry = clock.instant().plus(Duration.ofMinutes(10));
        var claims = new Claims(Long.toString(assignmentId), actor.key(), session, experiment, variant,
                page, version, expiry.toEpochMilli());
        try {
            data.put("assignmentId", claims.assignmentId());
            data.put("pageCode", page);
            data.put("pageVersion", version);
            data.put("exposureToken", sign("exposure", mapper.writeValueAsString(claims)));
            data.put("expiresAt", expiry.toString());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode exposure proof", e);
        }
    }

    @Transactional
    public Map<String, Object> record(String experiment, String token, AuthPrincipal principal, HttpServletRequest request) {
        Claims proof = decode(token);
        Actor actor = actor(principal, request, null);
        if (!proof.actorKey().equals(actor.key()) || !Objects.equals(proof.sessionKey(), session(request))) {
            throw conflict();
        }
        long assignmentId = Long.parseLong(proof.assignmentId());
        var assignments = jdbc.queryForList("""
                SELECT id FROM ab_assignment WHERE id=? AND user_key=? AND variant_code=?
                AND experiment_id=(SELECT id FROM ab_experiment WHERE experiment_code=? AND experiment_code=?)
                FOR UPDATE
                """, assignmentId, actor.key(), proof.variantCode(), experiment, proof.experimentCode());
        if (assignments.isEmpty()) throw conflict();
        var existing = find("assignment_id", assignmentId, true);
        if (existing != null) {
            if (!Objects.equals(existing.payload().get("sessionKey"), proof.sessionKey())
                    || !Objects.equals(existing.payload().get("pageCode"), proof.pageCode())
                    || !Objects.equals(existing.payload().get("pageVersion"), proof.pageVersion())) throw conflict();
            return existing.receipt();
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        if (now.toEpochMilli() >= proof.expiresAt()) throw conflict();
        String exposureId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO ab_rendered_exposure(exposure_id,assignment_id,experiment_code,variant_code,page_code,
                    page_version,actor_key,actor_kind,session_key,recorded_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, exposureId, assignmentId, proof.experimentCode(), proof.variantCode(),
                proof.pageCode(), proof.pageVersion(), actor.key(), actor.kind(), proof.sessionKey(), Timestamp.from(now));
        Map<String, Object> payload = payload(exposureId, proof.assignmentId(), proof.experimentCode(), proof.variantCode(),
                proof.pageCode(), proof.pageVersion(), actor.key(), actor.kind(), proof.sessionKey());
        events.append("ab_exposure", exposureId, EVENT_TYPE, payload, now);
        return new Exposure(payload, now).receipt();
    }

    Map<String, Object> attribution(String id, String actor, String session) {
        Exposure exposure = find("exposure_id", id, false);
        if (exposure == null) throw new BusinessException("MK40413", "曝光记录不存在");
        if (!actor.equals(exposure.payload().get("actorKey")) || !session.equals(exposure.payload().get("sessionKey"))) {
            throw conflict();
        }
        var result = new LinkedHashMap<>(exposure.payload());
        result.put("occurredAt", exposure.recordedAt().toString());
        return result;
    }

    private Exposure find(String column, Object id, boolean forUpdate) {
        String sql = "SELECT * FROM ab_rendered_exposure WHERE " + column + "=?"
                + (forUpdate ? " FOR UPDATE" : "");
        return jdbc.query(sql,
                rs -> rs.next() ? new Exposure(payload(rs.getString("exposure_id"), rs.getString("assignment_id"),
                        rs.getString("experiment_code"), rs.getString("variant_code"), rs.getString("page_code"),
                        rs.getString("page_version"), rs.getString("actor_key"), rs.getString("actor_kind"),
                        rs.getString("session_key")), rs.getTimestamp("recorded_at").toInstant()) : null, id);
    }

    private static Map<String, Object> payload(String id, String assignment, String experiment, String variant,
                                               String page, String version, String actor, String kind, String session) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("exposureId", id);
        payload.put("assignmentId", assignment);
        payload.put("experimentCode", experiment);
        payload.put("variantCode", variant);
        payload.put("pageCode", page);
        payload.put("pageVersion", version);
        payload.put("actorKey", actor);
        payload.put("actorKind", kind);
        payload.put("sessionKey", session);
        payload.put("source", "LIVE");
        return payload;
    }

    private Claims decode(String token) {
        String json = verify("exposure", token, 4096);
        if (json == null) throw conflict();
        try {
            Claims claims = mapper.readValue(json, Claims.class);
            if (clock.millis() >= claims.expiresAt()) throw conflict();
            return claims;
        } catch (IOException e) {
            throw conflict();
        }
    }

    private String sign(String purpose, String value) {
        String encoded = ENCODER.encodeToString(value.getBytes(StandardCharsets.UTF_8));
        return encoded + "." + ENCODER.encodeToString(digest(purpose, encoded));
    }

    private String verify(String purpose, String signed, int maxLength) {
        if (signed == null || signed.length() > maxLength) return null;
        int split = signed.indexOf('.');
        if (split < 1 || signed.length() - split != 44) return null;
        String encoded = signed.substring(0, split);
        try {
            byte[] expected = ENCODER.encode(digest(purpose, encoded));
            byte[] signature = signed.substring(split + 1).getBytes(StandardCharsets.US_ASCII);
            return MessageDigest.isEqual(expected, signature)
                    ? new String(DECODER.decode(encoded), StandardCharsets.UTF_8) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private byte[] digest(String purpose, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            return mac.doFinal(("marketing-ab:v1:" + purpose + ":" + value).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static BusinessException conflict() {
        return new BusinessException("MK40921", "曝光凭证无效、已过期或与当前身份和会话不符");
    }

    record Actor(String key, String kind) {}
    record Claims(String assignmentId, String actorKey, String sessionKey, String experimentCode,
                  String variantCode, String pageCode, String pageVersion, long expiresAt) {}
    private record Exposure(Map<String, Object> payload, Instant recordedAt) {
        Map<String, Object> receipt() {
            return Map.of("exposureId", payload.get("exposureId"), "recordedAt", recordedAt.toString());
        }
    }
}
