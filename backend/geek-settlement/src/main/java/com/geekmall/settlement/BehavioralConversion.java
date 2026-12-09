package com.geekmall.settlement;

import com.geekmall.common.api.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

@Service
class BehavioralConversion {
    private static final long DAY_SECONDS = 86_400;
    static final long AI_WINDOW_SECONDS = DAY_SECONDS;
    static final long AB_WINDOW_SECONDS = 7 * DAY_SECONDS;
    private static final long LATENESS_SECONDS = 3 * DAY_SECONDS;

    private static final String AI_QUERY = """
            SELECT t.cohort_date, t.closes_ms, COUNT(DISTINCT t.actor_key) AS denominator,
                   COUNT(DISTINCT CASE WHEN p.order_no IS NOT NULL THEN t.actor_key END) AS numerator
            FROM behavioral_ai_turn t
            LEFT JOIN behavioral_checkout_preview v ON v.ai_turn_id=t.turn_id
              AND v.actor_key=t.actor_key AND v.session_key=t.session_key
              AND v.occurred_sec>=t.occurred_sec AND v.occurred_sec<t.occurred_sec+?
              AND v.received_ms<t.closes_ms
            LEFT JOIN behavioral_payment p ON p.preview_id=v.preview_id AND p.ai_turn_id=t.turn_id
              AND p.actor_key=t.actor_key AND p.session_key=t.session_key
              AND p.occurred_sec>=v.occurred_sec AND p.occurred_sec<t.occurred_sec+?
              AND p.received_ms<t.closes_ms
            WHERE t.cohort_date BETWEEN ? AND ? AND t.session_key IS NOT NULL AND t.received_ms<t.closes_ms
            GROUP BY t.cohort_date, t.closes_ms
            ORDER BY t.cohort_date
            """;
    private static final String AB_QUERY = """
            SELECT e.cohort_date, e.experiment_code, e.variant_code, e.closes_ms,
                   COUNT(DISTINCT e.actor_key) AS denominator,
                   COUNT(DISTINCT CASE WHEN p.order_no IS NOT NULL THEN e.actor_key END) AS numerator
            FROM behavioral_ab_exposure e
            LEFT JOIN behavioral_checkout_preview v ON v.exposure_id=e.exposure_id
              AND v.actor_key=e.actor_key AND v.session_key=e.session_key
              AND v.occurred_sec>=e.occurred_sec AND v.occurred_sec<e.occurred_sec+?
              AND v.received_ms<e.closes_ms
            LEFT JOIN behavioral_payment p ON p.preview_id=v.preview_id AND p.exposure_id=e.exposure_id
              AND p.actor_key=e.actor_key AND p.session_key=e.session_key
              AND p.occurred_sec>=v.occurred_sec AND p.occurred_sec<e.occurred_sec+?
              AND p.received_ms<e.closes_ms
            WHERE e.cohort_date BETWEEN ? AND ? AND e.actor_kind='USER' AND e.received_ms<e.closes_ms
            %s
            AND NOT EXISTS (
                SELECT 1 FROM behavioral_ab_exposure older
                WHERE older.experiment_code=e.experiment_code AND older.actor_key=e.actor_key
                  AND older.actor_kind='USER' AND older.received_ms<older.closes_ms
                  AND (older.occurred_sec<e.occurred_sec
                       OR (older.occurred_sec=e.occurred_sec AND older.exposure_id<e.exposure_id))
            )
            GROUP BY e.cohort_date, e.experiment_code, e.variant_code, e.closes_ms
            ORDER BY e.cohort_date, e.experiment_code, e.variant_code
            """;
    private static final String DIAGNOSTIC_QUERY = """
            SELECT e.cohort_date, e.experiment_code, e.variant_code,
                   SUM(CASE WHEN e.actor_kind='VISITOR' THEN 1 ELSE 0 END) AS guest_exposures,
                   COUNT(DISTINCT e.assignment_id) AS rendered_assignments
            FROM behavioral_ab_exposure e
            WHERE e.cohort_date BETWEEN ? AND ? AND e.received_ms<e.closes_ms
            %s
            GROUP BY e.cohort_date, e.experiment_code, e.variant_code
            ORDER BY e.cohort_date, e.experiment_code, e.variant_code
            """;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Autowired
    BehavioralConversion(JdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    BehavioralConversion(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report report(LocalDate from, LocalDate to, String experimentCode) {
        if (to.isBefore(from) || to.toEpochDay() - from.toEpochDay() >= 31
                || from.getYear() < 1000 || to.getYear() > 9999
                || (experimentCode != null && (experimentCode.isBlank() || experimentCode.length() > 64))) {
            throw new BusinessException("ST40008", "转化查询日期范围或实验编号无效，最多支持 31 天");
        }
        Instant asOf = clock.instant();
        List<Row> rows = new ArrayList<>();
        Date start = Date.valueOf(from);
        Date end = Date.valueOf(to);
        if (experimentCode == null) {
            rows.addAll(jdbc.query(AI_QUERY, (rs, n) -> new Row(rs.getObject("cohort_date", LocalDate.class).toString(),
                    "AI_CONVERT_RATE", null, null, rs.getLong("numerator"), rs.getLong("denominator"),
                    rate(rs.getLong("numerator"), rs.getLong("denominator")), asOf.toEpochMilli() < rs.getLong("closes_ms")),
                    AI_WINDOW_SECONDS, AI_WINDOW_SECONDS, start, end));
        }
        String filter = experimentCode == null ? "" : "AND e.experiment_code=?";
        Object[] abArgs = experimentCode == null ? new Object[]{AB_WINDOW_SECONDS, AB_WINDOW_SECONDS, start, end}
                : new Object[]{AB_WINDOW_SECONDS, AB_WINDOW_SECONDS, start, end, experimentCode};
        rows.addAll(jdbc.query(AB_QUERY.formatted(filter), (rs, n) -> new Row(
                rs.getObject("cohort_date", LocalDate.class).toString(), "AB_PAID_CONVERT_RATE",
                rs.getString("experiment_code"), rs.getString("variant_code"), rs.getLong("numerator"),
                rs.getLong("denominator"), rate(rs.getLong("numerator"), rs.getLong("denominator")),
                asOf.toEpochMilli() < rs.getLong("closes_ms")), abArgs));
        Object[] diagnosticArgs = experimentCode == null ? new Object[]{start, end} : new Object[]{start, end, experimentCode};
        var diagnostics = jdbc.query(DIAGNOSTIC_QUERY.formatted(filter), (rs, n) -> new Diagnostic(
                rs.getObject("cohort_date", LocalDate.class).toString(), rs.getString("experiment_code"),
                rs.getString("variant_code"), rs.getLong("guest_exposures"), rs.getLong("rendered_assignments")),
                diagnosticArgs);
        return new Report(asOf.toString(), rows.isEmpty() ? "EMPTY" : "LIVE", rows, diagnostics);
    }

    static long closesAt(LocalDate cohortDate, long windowSeconds) {
        return cohortDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
                .plusSeconds(windowSeconds + LATENESS_SECONDS).toEpochMilli();
    }

    static BigDecimal rate(long numerator, long denominator) {
        return denominator == 0 ? null
                : BigDecimal.valueOf(numerator).divide(BigDecimal.valueOf(denominator), 6, RoundingMode.HALF_UP);
    }

    record Report(String asOf, String dataSource, List<Row> rows, List<Diagnostic> diagnostics) {}
    record Row(String date, String metricCode, String experimentCode, String variantCode, long numerator,
               long denominator, BigDecimal rate, boolean provisional) {}
    record Diagnostic(String date, String experimentCode, String variantCode, long guestExposureCount,
                      long renderedAssignmentCount) {}
}
