package com.geekmall.settlement;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks calendar rollover at 00:05 Asia/Shanghai and resolves the latest prior
 * dated reference without copying yesterday's figures into today's actual facts.
 */
@Component
class AnalyticsDailyCarryJob {
    static final ZoneId BIZ_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Logger log = LoggerFactory.getLogger(AnalyticsDailyCarryJob.class);
    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Autowired
    AnalyticsDailyCarryJob(JdbcTemplate jdbc) {
        this(jdbc, Clock.system(BIZ_ZONE));
    }

    AnalyticsDailyCarryJob(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Scheduled(cron = "0 5 0 * * *", zone = "Asia/Shanghai")
    void carryForwardIfNeeded() {
        runOnce();
    }

    /** Never copies yesterday's values into today's facts; returns 0 inserted rows. */
    int runOnce() {
        LocalDate today = LocalDate.now(clock.withZone(BIZ_ZONE));
        ReferenceSnapshot ref = inspectReference(today);
        log.info("analytics daily rollover targetDate={} todayHasActuals={} referenceDate={} referenceOverview={} inserted=0",
                today, ref.todayHasActuals(), ref.referenceDate(), ref.referenceOverview());
        return 0;
    }

    ReferenceSnapshot inspectReference(LocalDate targetDate) {
        Integer todayCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM analytics_metric_daily WHERE metric_date=? AND data_source='LIVE'",
                Integer.class, Date.valueOf(targetDate));
        boolean hasActuals = todayCount != null && todayCount > 0;

        List<Date> latest = jdbc.query(
                "SELECT MAX(metric_date) FROM analytics_metric_daily WHERE metric_date < ? AND data_source='LIVE'",
                (rs, i) -> rs.getDate(1), Date.valueOf(targetDate));
        if (latest.isEmpty() || latest.getFirst() == null) {
            return new ReferenceSnapshot(targetDate, hasActuals, null, Map.of());
        }
        LocalDate refDate = latest.getFirst().toLocalDate();
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT metric_code, metric_value
                FROM analytics_metric_daily
                WHERE metric_date=? AND dimension='ALL' AND data_source='LIVE'
                ORDER BY metric_code
                """, Date.valueOf(refDate));
        Map<String, BigDecimal> refOverview = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object val = row.get("metric_value");
            if (val instanceof BigDecimal bd) {
                refOverview.put(String.valueOf(row.get("metric_code")), bd);
            } else if (val instanceof Number n) {
                refOverview.put(String.valueOf(row.get("metric_code")), BigDecimal.valueOf(n.doubleValue()));
            }
        }
        return new ReferenceSnapshot(targetDate, hasActuals, refDate, refOverview);
    }

    record ReferenceSnapshot(LocalDate targetDate, boolean todayHasActuals,
                             LocalDate referenceDate, Map<String, BigDecimal> referenceOverview) {}
}
