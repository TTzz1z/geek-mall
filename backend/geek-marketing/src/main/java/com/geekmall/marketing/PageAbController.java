package com.geekmall.marketing;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import com.geekmall.common.security.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
class PageAbController {
    static final String DEFAULT_DENOMINATOR = "ASSIGNED_ELIGIBLE_USERS";
    static final int DEFAULT_ATTRIBUTION_WINDOW_HOURS = 24;
    static final String DEFAULT_PAGE_CODE = "HOME";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    private final AbExposureService exposures;

    PageAbController(JdbcTemplate jdbc, ObjectMapper mapper, AbExposureService exposures) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.exposures = exposures;
    }

    ApiResponse<Map<String, Object>> publishedPage(String pageCode, HttpServletRequest r) {
        return publishedPage(pageCode, null, r);
    }

    @GetMapping("/cms/pages/{pageCode}")
    ApiResponse<Map<String, Object>> publishedPage(@PathVariable String pageCode,
                                                   @RequestParam(required = false) String client,
                                                   HttpServletRequest r) {
        var rows = jdbc.query("""
                SELECT page_code, version_no, title, blocks_json, status, published_at
                FROM cms_page_version
                WHERE page_code=? AND status='PUBLISHED'
                ORDER BY version_no DESC LIMIT 1
                """, (rs, n) -> mapPublishedPage(rs), pageCode);
        if (rows.isEmpty()) throw new BusinessException("MK40410", "页面未发布");
        Map<String, Object> page = new LinkedHashMap<>(rows.getFirst());
        page.put("client", normalizeClient(client));
        return ok(page, r);
    }

    @GetMapping("/admin/cms/pages/{pageCode}/versions")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    ApiResponse<List<Map<String, Object>>> versions(@PathVariable String pageCode, HttpServletRequest r) {
        return ok(jdbc.query("""
                SELECT version_no, title, status, published_at, created_at
                FROM cms_page_version WHERE page_code=? ORDER BY version_no DESC
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("versionNo", rs.getInt("version_no"));
            row.put("title", rs.getString("title"));
            row.put("status", rs.getString("status"));
            row.put("publishedAt", rs.getTimestamp("published_at"));
            row.put("createdAt", rs.getTimestamp("created_at"));
            return row;
        }, pageCode), r);
    }

    @GetMapping("/admin/cms/pages/{pageCode}/versions/{versionNo}")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    ApiResponse<Map<String, Object>> versionDetail(@PathVariable String pageCode,
                                                   @PathVariable int versionNo,
                                                   HttpServletRequest r) {
        var rows = jdbc.query("""
                SELECT page_code, version_no, title, blocks_json, status, published_at, created_at
                FROM cms_page_version WHERE page_code=? AND version_no=?
                """, (rs, n) -> {
            Map<String, Object> row = mapPublishedPage(rs);
            row.put("createdAt", rs.getTimestamp("created_at"));
            return row;
        }, pageCode, versionNo);
        if (rows.isEmpty()) throw new BusinessException("MK40411", "版本不存在");
        return ok(rows.getFirst(), r);
    }

    @PostMapping("/admin/cms/pages/{pageCode}/versions")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    @Transactional
    ApiResponse<Map<String, Object>> createVersion(@PathVariable String pageCode,
                                                   @Valid @RequestBody PageBody body,
                                                   @AuthenticationPrincipal AuthPrincipal p,
                                                   HttpServletRequest r) {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version_no),0) FROM cms_page_version WHERE page_code=?", Integer.class, pageCode);
        int next = max == null ? 1 : max + 1;
        long id = DistributedId.next();
        jdbc.update("""
                INSERT INTO cms_page_version(id,page_code,version_no,title,blocks_json,status,created_by,created_at)
                VALUES(?,?,?,?,?,'DRAFT',?,?)
                """, id, pageCode, next, body.title(), json(body.blocks()), p.userId(), Timestamp.from(Instant.now()));
        return ok(Map.of("pageCode", pageCode, "versionNo", next, "status", "DRAFT"), r);
    }

    @PutMapping("/admin/cms/pages/{pageCode}/versions/{versionNo}")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    @Transactional
    ApiResponse<Map<String, Object>> updateVersion(@PathVariable String pageCode,
                                                   @PathVariable int versionNo,
                                                   @Valid @RequestBody PageBody body,
                                                   HttpServletRequest r) {
        String status = jdbc.query("SELECT status FROM cms_page_version WHERE page_code=? AND version_no=?",
                rs -> rs.next() ? rs.getString(1) : null, pageCode, versionNo);
        if (status == null) throw new BusinessException("MK40411", "版本不存在");
        if (!"DRAFT".equals(status)) throw new BusinessException("MK40920", "已发布或已归档版本不可直接修改，请新建草稿");
        jdbc.update("""
                UPDATE cms_page_version SET title=?, blocks_json=? WHERE page_code=? AND version_no=? AND status='DRAFT'
                """, body.title(), json(body.blocks()), pageCode, versionNo);
        return ok(Map.of("pageCode", pageCode, "versionNo", versionNo, "status", "DRAFT"), r);
    }

    @PostMapping("/admin/cms/pages/{pageCode}/publish")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    @Transactional
    ApiResponse<Map<String, Object>> publish(@PathVariable String pageCode,
                                             @RequestParam int versionNo,
                                             HttpServletRequest r) {
        String status = jdbc.query("SELECT status FROM cms_page_version WHERE page_code=? AND version_no=?",
                rs -> rs.next() ? rs.getString(1) : null, pageCode, versionNo);
        if (status == null) throw new BusinessException("MK40411", "可发布版本不存在");
        if (!"PUBLISHED".equals(status)) {
            jdbc.update("""
                    UPDATE cms_page_version SET status='PUBLISHED', published_at=CURRENT_TIMESTAMP
                    WHERE page_code=? AND version_no=? AND status IN ('DRAFT','ARCHIVED')
                    """, pageCode, versionNo);
        }
        jdbc.update("""
                UPDATE cms_page_version SET status='ARCHIVED'
                WHERE page_code=? AND version_no<>? AND status='PUBLISHED'
                """, pageCode, versionNo);
        return ok(Map.of("pageCode", pageCode, "versionNo", versionNo, "status", "PUBLISHED"), r);
    }

    @PostMapping("/admin/cms/pages/{pageCode}/rollback")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    @Transactional
    ApiResponse<Map<String, Object>> rollback(@PathVariable String pageCode,
                                              @RequestParam int versionNo,
                                              HttpServletRequest r) {
        var rows = jdbc.queryForList(
                "SELECT id FROM cms_page_version WHERE page_code=? AND version_no=?", pageCode, versionNo);
        if (rows.isEmpty()) throw new BusinessException("MK40411", "版本不存在");
        jdbc.update("UPDATE cms_page_version SET status='ARCHIVED' WHERE page_code=? AND status='PUBLISHED' AND version_no<>?",
                pageCode, versionNo);
        jdbc.update("""
                UPDATE cms_page_version SET status='PUBLISHED', published_at=CURRENT_TIMESTAMP
                WHERE page_code=? AND version_no=?
                """, pageCode, versionNo);
        return ok(Map.of("pageCode", pageCode, "versionNo", versionNo, "status", "PUBLISHED", "action", "ROLLBACK"), r);
    }

    @GetMapping("/marketing/ab/{experimentCode}")
    ApiResponse<Map<String, Object>> assign(@PathVariable String experimentCode,
                                            @AuthenticationPrincipal AuthPrincipal p,
                                            HttpServletRequest r, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return assign(experimentCode, r, exposures.actor(p, r, response));
    }

    private ApiResponse<Map<String, Object>> assign(String experimentCode, HttpServletRequest r,
                                                     AbExposureService.Actor actor) {
        var exps = jdbc.query("""
                SELECT id, experiment_code, status, traffic_percent, attribution_window_hours, exposure_denominator, conversion_denominator
                FROM ab_experiment WHERE experiment_code=?
                """, (rs, n) -> new ExperimentMeta(
                rs.getLong("id"),
                rs.getString("experiment_code"),
                rs.getString("status"),
                rs.getInt("traffic_percent"),
                rs.getInt("attribution_window_hours"),
                rs.getString("exposure_denominator"),
                rs.getString("conversion_denominator")
        ), experimentCode);
        if (exps.isEmpty() || !"RUNNING".equals(exps.getFirst().status())) {
            throw new BusinessException("MK40412", "实验未运行");
        }
        ExperimentMeta exp = exps.getFirst();
        experimentCode = exp.code();
        String key = actor.key();

        if (!isEligibleForTraffic(exp.id(), key, exp.trafficPercent())) {
            return ok(unassignedPayload(experimentCode, exp), r);
        }

        String session = AbExposureService.session(r);
        Assignment assignment = findAssignment(exp.id(), key);
        String variant = assignment == null ? pickVariant(exp.id(), key) : assignment.variant();
        Map<String, Object> config = variantConfig(exp, variant);
        String page = config.get("pageCode") instanceof String pageCode && !pageCode.isBlank()
                ? pageCode : DEFAULT_PAGE_CODE;
        Integer version = jdbc.query("""
                SELECT version_no FROM cms_page_version WHERE page_code=? AND status='PUBLISHED'
                ORDER BY version_no DESC LIMIT 1
                """, rs -> rs.next() ? rs.getInt(1) : null, page);
        if (version == null) return ok(unassignedPayload(experimentCode, exp), r);

        if (assignment == null) {
            assignment = new Assignment(DistributedId.next(), variant);
            Instant now = Instant.now();
            try {
                jdbc.update("""
                        INSERT INTO ab_assignment(id,experiment_id,user_key,variant_code,assigned_at,assigned_utc_date)
                        VALUES(?,?,?,?,?,?)
                        """, assignment.id(), exp.id(), key, variant, Timestamp.from(now), now.atOffset(ZoneOffset.UTC).toLocalDate());
            } catch (DuplicateKeyException duplicate) {
                // A concurrent assignment owns the variant, even if weights changed in between.
                Assignment winner = findAssignment(exp.id(), key);
                if (winner == null) throw duplicate;
                return assign(experimentCode, r, actor);
            }
        }
        Map<String, Object> data = variantPayload(experimentCode, variant, exp, config);
        exposures.addProof(data, assignment.id(), actor, session,
                experimentCode, variant, page, version.toString());
        return ok(data, r);
    }

    @PostMapping("/admin/marketing/ab")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    @Transactional
    ApiResponse<Map<String, Object>> createExperiment(@Valid @RequestBody ExperimentBody body, HttpServletRequest r) {
        int trafficPercent = body.trafficPercent() == null ? 100 : body.trafficPercent();
        if (trafficPercent < 0 || trafficPercent > 100) {
            throw new BusinessException("MK40012", "实验总流量比例必须在 0 到 100 之间");
        }
        int attributionWindowHours = body.attributionWindowHours() == null
                ? DEFAULT_ATTRIBUTION_WINDOW_HOURS : body.attributionWindowHours();
        if (attributionWindowHours < 1 || attributionWindowHours > 720) {
            throw new BusinessException("MK40013", "归因窗口小时数必须在 1 到 720 之间");
        }
        if (body.variants().isEmpty() || body.variants().stream().mapToInt(VariantBody::weight).sum() <= 0) {
            throw new BusinessException("MK40014", "实验变体权重之和必须大于 0");
        }
        String exposureDenom = normalizeDenominator(body.exposureDenominator());
        String conversionDenom = normalizeDenominator(body.conversionDenominator());

        long id = DistributedId.next();
        jdbc.update("""
                INSERT INTO ab_experiment(id,experiment_code,name,status,traffic_percent,attribution_window_hours,exposure_denominator,conversion_denominator,created_at)
                VALUES(?,?,?,'RUNNING',?,?,?,?,?)
                """, id, body.experimentCode(), body.name(), trafficPercent, attributionWindowHours,
                exposureDenom, conversionDenom, Timestamp.from(Instant.now()));
        for (var v : body.variants()) {
            jdbc.update("INSERT INTO ab_variant(id,experiment_id,variant_code,weight,config_json) VALUES(?,?,?,?,?)",
                    DistributedId.next(), id, v.code(), v.weight(), json(v.config() == null ? Map.of() : v.config()));
        }
        return ok(Map.of(
                "experimentId", id,
                "experimentCode", body.experimentCode(),
                "status", "RUNNING",
                "trafficPercent", trafficPercent,
                "attributionWindowHours", attributionWindowHours,
                "exposureDenominator", exposureDenom,
                "conversionDenominator", conversionDenom), r);
    }

    @GetMapping("/admin/marketing/ab")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    ApiResponse<List<Map<String, Object>>> listExperiments(HttpServletRequest r) {
        List<Map<String, Object>> exps = jdbc.query("""
                SELECT e.id, e.experiment_code, e.name, e.status, e.traffic_percent,
                       e.attribution_window_hours, e.exposure_denominator, e.conversion_denominator,
                       e.created_at,
                       (SELECT COUNT(1) FROM ab_variant v WHERE v.experiment_id=e.id) AS variant_count,
                       (SELECT COUNT(1) FROM ab_assignment a WHERE a.experiment_id=e.id) AS assignment_count,
                       COALESCE((SELECT weight FROM ab_variant v WHERE v.experiment_id=e.id AND v.variant_code='A' LIMIT 1), 50) AS baseline_weight,
                       COALESCE((SELECT weight FROM ab_variant v WHERE v.experiment_id=e.id AND v.variant_code='B' LIMIT 1), 50) AS variant_weight
                FROM ab_experiment e ORDER BY e.created_at DESC LIMIT 100
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("experimentCode", rs.getString("experiment_code"));
            row.put("name", rs.getString("name"));
            row.put("status", rs.getString("status"));
            row.put("trafficPercent", rs.getInt("traffic_percent"));
            int windowHours = rs.getInt("attribution_window_hours");
            String expDenom = rs.getString("exposure_denominator");
            String convDenom = rs.getString("conversion_denominator");
            row.put("attributionWindowHours", windowHours);
            row.put("exposureDenominator", expDenom);
            row.put("conversionDenominator", convDenom);
            row.put("exposureDefinition", "仅统计命中总流量并进入分组的合格访客");
            row.put("conversionDefinition", "以已分组合格访客为分母，统计 " + windowHours + " 小时归因窗口内转化");
            row.put("createdAt", rs.getTimestamp("created_at"));
            row.put("variantCount", rs.getLong("variant_count"));
            row.put("assignmentCount", rs.getLong("assignment_count"));
            row.put("baselineWeight", rs.getInt("baseline_weight"));
            row.put("variantWeight", rs.getInt("variant_weight"));
            return row;
        });
        return ok(exps, r);
    }

    @PostMapping("/admin/marketing/ab/{experimentCode}/pause")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    @Transactional
    ApiResponse<Map<String, Object>> pauseExperiment(@PathVariable String experimentCode, HttpServletRequest r) {
        int changed = jdbc.update("UPDATE ab_experiment SET status='PAUSED' WHERE experiment_code=? AND status='RUNNING'",
                experimentCode);
        if (changed == 0) throw new BusinessException("MK40412", "实验不存在或未在运行");
        return ok(Map.of("experimentCode", experimentCode, "status", "PAUSED"), r);
    }

    private Map<String, Object> mapPublishedPage(ResultSet rs) throws SQLException {
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("pageCode", rs.getString("page_code"));
        page.put("versionNo", rs.getInt("version_no"));
        page.put("title", rs.getString("title"));
        page.put("blocks", parseBlocks(rs.getString("blocks_json")));
        page.put("status", rs.getString("status"));
        page.put("publishedAt", rs.getTimestamp("published_at"));
        return page;
    }

    private Assignment findAssignment(long experimentId, String actor) {
        return jdbc.query("SELECT id,variant_code FROM ab_assignment WHERE experiment_id=? AND user_key=?",
                rs -> rs.next() ? new Assignment(rs.getLong("id"), rs.getString("variant_code")) : null,
                experimentId, actor);
    }

    private Map<String, Object> variantConfig(ExperimentMeta exp, String variant) {
        var rows = jdbc.query(
                "SELECT config_json FROM ab_variant WHERE experiment_id=? AND variant_code=?",
                (rs, n) -> rs.getString("config_json"), exp.id(), variant);
        if (!rows.isEmpty()) {
            try {
                Map<String, Object> config = mapper.readValue(rows.getFirst(), new TypeReference<>() {});
                if (config != null) return config;
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            }
        }
        return Map.of();
    }

    private Map<String, Object> variantPayload(String code, String variant, ExperimentMeta exp,
                                               Map<String, Object> config) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("experimentCode", code);
        data.put("assigned", true);
        data.put("eligible", true);
        data.put("variantCode", variant);
        data.put("config", config);
        data.put("trafficPercent", exp.trafficPercent());
        data.put("attributionWindowHours", exp.attributionWindowHours());
        data.put("exposureDenominator", exp.exposureDenominator());
        data.put("conversionDenominator", exp.conversionDenominator());
        return data;
    }

    private Map<String, Object> unassignedPayload(String code, ExperimentMeta exp) {
        Map<String, Object> defaultConfig = new LinkedHashMap<>();
        defaultConfig.put("pageCode", DEFAULT_PAGE_CODE);
        defaultConfig.put("isDefault", true);
        defaultConfig.put("label", "默认页");
        try {
            var published = jdbc.query("""
                    SELECT version_no, title FROM cms_page_version
                    WHERE page_code=? AND status='PUBLISHED' ORDER BY version_no DESC LIMIT 1
                    """, (rs, n) -> Map.<String, Object>of(
                    "versionNo", rs.getInt("version_no"),
                    "title", rs.getString("title")
            ), DEFAULT_PAGE_CODE);
            if (!published.isEmpty()) {
                defaultConfig.putAll(published.getFirst());
            }
        } catch (DataAccessException ignored) {
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("experimentCode", code);
        data.put("assigned", false);
        data.put("eligible", false);
        data.put("variantCode", "DEFAULT");
        data.put("defaultPageCode", DEFAULT_PAGE_CODE);
        data.put("fallbackToDefault", true);
        data.put("config", defaultConfig);
        data.put("trafficPercent", exp.trafficPercent());
        data.put("attributionWindowHours", exp.attributionWindowHours());
        data.put("exposureDenominator", exp.exposureDenominator());
        data.put("conversionDenominator", exp.conversionDenominator());
        return data;
    }

    static boolean isEligibleForTraffic(long expId, String visitorKey, int trafficPercent) {
        if (trafficPercent <= 0) return false;
        if (trafficPercent >= 100) return true;
        int bucket = hashBucket(expId + ":" + visitorKey + ":traffic", 100);
        return bucket < trafficPercent;
    }

    private String pickVariant(long expId, String key) {
        var variants = jdbc.query(
                "SELECT variant_code, weight FROM ab_variant WHERE experiment_id=? ORDER BY variant_code",
                (rs, n) -> new VariantWeight(rs.getString("variant_code"), rs.getInt("weight")), expId);
        if (variants.isEmpty()) return "A";
        int total = variants.stream().mapToInt(VariantWeight::weight).sum();
        if (total <= 0) return variants.getFirst().code();
        int bucket = hashBucket(expId + ":" + key + ":variant", total);
        int acc = 0;
        for (var v : variants) {
            acc += v.weight();
            if (bucket < acc) return v.code();
        }
        return variants.getFirst().code();
    }

    private static int hashBucket(String input, int modulus) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            long unsigned = Integer.toUnsignedLong(ByteBuffer.wrap(digest).getInt());
            return (int) (unsigned % modulus);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }


    private static String normalizeClient(String client) {
        if (client == null || client.isBlank()) return "PC";
        return client.trim().toUpperCase(Locale.ROOT);
    }

    private static String normalizeDenominator(String denom) {
        return (denom == null || denom.isBlank()) ? DEFAULT_DENOMINATOR : denom.trim();
    }

    private List<Map<String, Object>> parseBlocks(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<Map<String, Object>> parsed = mapper.readValue(json, new TypeReference<>() {});
            return parsed == null ? List.of() : parsed;
        } catch (Exception e) {
            return List.of();
        }
    }

    private String json(Object v) {
        try {
            return mapper.writeValueAsString(v);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> ApiResponse<T> ok(T d, HttpServletRequest r) {
        return ApiResponse.success(d, String.valueOf(r.getAttribute("requestId")));
    }

    private record ExperimentMeta(long id, String code, String status, int trafficPercent, int attributionWindowHours,
                                  String exposureDenominator, String conversionDenominator) {}
    private record VariantWeight(String code, int weight) {}
    private record Assignment(long id, String variant) {}

    record PageBody(@NotBlank String title, @NotNull List<Map<String, Object>> blocks) {}
    record ExperimentBody(@NotBlank String experimentCode, @NotBlank String name, Integer trafficPercent,
                          Integer attributionWindowHours, String exposureDenominator, String conversionDenominator,
                          @NotNull List<VariantBody> variants) {
        ExperimentBody(String experimentCode, String name, Integer trafficPercent, List<VariantBody> variants) {
            this(experimentCode, name, trafficPercent, DEFAULT_ATTRIBUTION_WINDOW_HOURS,
                    DEFAULT_DENOMINATOR, DEFAULT_DENOMINATOR, variants);
        }
    }
    record VariantBody(@NotBlank String code, int weight, Map<String, Object> config) {}
}
