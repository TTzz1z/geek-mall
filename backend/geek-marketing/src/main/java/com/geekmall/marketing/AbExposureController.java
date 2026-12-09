package com.geekmall.marketing;

import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.InternalServiceAccess;
import com.geekmall.common.web.ServiceJwtFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
class AbExposureController {
    static final String RECEIPT_PATH = "/api/v1/marketing/ab/*/exposures";
    private final AbExposureService exposures;
    private final InternalServiceAccess.Verifier verifier;
    private final JdbcTemplate jdbc;

    AbExposureController(AbExposureService exposures, JdbcTemplate jdbc,
                         @Value("${geek.internal-key}") String internalKey) {
        this.exposures = exposures;
        this.jdbc = jdbc;
        this.verifier = InternalServiceAccess.verifier(internalKey);
    }

    @PostMapping("/marketing/ab/{experimentCode}/exposures")
    ApiResponse<Map<String, Object>> record(@PathVariable String experimentCode, @Valid @RequestBody Receipt body,
                                           @AuthenticationPrincipal AuthPrincipal principal, HttpServletRequest request) {
        return ApiResponse.success(exposures.record(experimentCode, body.exposureToken(), principal, request),
                String.valueOf(request.getAttribute("requestId")));
    }

    @GetMapping("/internal/marketing/exposures/{exposureId}/attribution")
    ApiResponse<Map<String, Object>> attribution(@PathVariable String exposureId,
                                                 @RequestParam String actorKey, @RequestParam String sessionKey,
                                                 @RequestHeader(value = "X-Internal-Key", required = false) String key,
                                                 HttpServletRequest request) {
        verifier.require(key);
        return ApiResponse.success(exposures.attribution(exposureId, actorKey, sessionKey),
                String.valueOf(request.getAttribute("requestId")));
    }

    @GetMapping("/internal/marketing/assignments/counts")
    ApiResponse<List<AssignmentCount>> assignmentCounts(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String experimentCode,
            @RequestHeader(value = "X-Internal-Key", required = false) String key, HttpServletRequest request) {
        verifier.require(key);
        if (to.isBefore(from) || to.toEpochDay() - from.toEpochDay() >= 31
                || from.getYear() < 1000 || to.getYear() > 9999
                || (experimentCode != null && (experimentCode.isBlank() || experimentCode.length() > 64))) {
            throw new BusinessException("MK40015", "分组查询日期范围或实验编号无效");
        }
        String filter = experimentCode == null ? "" : "AND e.experiment_code=?";
        Object[] args = experimentCode == null ? new Object[]{from, to} : new Object[]{from, to, experimentCode};
        var counts = jdbc.query("""
                SELECT a.assigned_utc_date,e.experiment_code,a.variant_code,COUNT(*) AS assignment_count
                FROM ab_assignment a JOIN ab_experiment e ON e.id=a.experiment_id
                WHERE a.assigned_utc_date BETWEEN ? AND ? %s
                GROUP BY a.assigned_utc_date,e.experiment_code,a.variant_code
                ORDER BY a.assigned_utc_date,e.experiment_code,a.variant_code
                """.formatted(filter), (rs, n) -> new AssignmentCount(rs.getObject("assigned_utc_date", LocalDate.class).toString(),
                rs.getString("experiment_code"), rs.getString("variant_code"), rs.getLong("assignment_count")), args);
        return ApiResponse.success(counts, String.valueOf(request.getAttribute("requestId")));
    }

    record AssignmentCount(String date, String experimentCode, String variantCode, long assignmentCount) {}
    record Receipt(@NotBlank @Size(max = 4096) String exposureToken) {}
}

@Configuration(proxyBeanMethods = false)
class AbExposureSecurity {
    @Bean
    @Order(1)
    SecurityFilterChain abExposureFilterChain(HttpSecurity http, ServiceJwtFilter filter) throws Exception {
        return http.securityMatcher(new AntPathRequestMatcher(AbExposureController.RECEIPT_PATH, HttpMethod.POST.name()))
                .csrf(csrf -> csrf.disable()).cors(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterBefore(filter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
