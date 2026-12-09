package com.geekmall.settlement;

import com.geekmall.common.api.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class SettlementStatementProjection {
    static final int MAX_LINES = 10_000;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    SettlementStatementProjection(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    Snapshot read(String no, Long merchantId, String source, Long revision, boolean exporting) {
        Instant asOf = clock.instant();
        String sql = """
                SELECT s.*,i.id AS line_id,i.source_type,i.source_id,i.amount FROM settlement_statement s
                LEFT JOIN settlement_statement_item i ON i.statement_id=s.id
                WHERE s.settlement_no=?
                """ + (merchantId == null ? "" : " AND s.merchant_id=?")
                + " ORDER BY i.id" + (exporting ? " LIMIT " + (MAX_LINES + 1) : "");
        Object[] args = merchantId == null ? new Object[]{no} : new Object[]{no, merchantId};
        return jdbc.query(sql, rs -> {
            if (!rs.next()) throw missing();
            var statement = new Statement(rs.getString("settlement_no"), rs.getLong("merchant_id"),
                    rs.getObject("period_start", LocalDate.class), rs.getObject("period_end", LocalDate.class),
                    rs.getString("status"), rs.getString("data_source"), rs.getLong("revision"),
                    rs.getBigDecimal("income"), rs.getBigDecimal("commission"), rs.getBigDecimal("refund"),
                    rs.getBigDecimal("adjustment"), rs.getBigDecimal("payable"));
            if (source != null && (!source.equals(statement.source()) || "REVIEW_REQUIRED".equals(statement.status()))) {
                throw missing();
            }
            if (revision != null && revision != statement.revision()) {
                throw new BusinessException("ST40905", "结算单版本已更新");
            }
            List<Line> lines = new ArrayList<>();
            do {
                long id = rs.getLong("line_id");
                if (rs.wasNull()) break;
                lines.add(new Line(id, rs.getString("source_type"), rs.getString("source_id"), rs.getBigDecimal("amount")));
                if (exporting && lines.size() > MAX_LINES) throw tooLarge();
            } while (rs.next());
            return new Snapshot(statement, lines, asOf);
        }, args);
    }

    static String source(String value) {
        if (!"LIVE".equals(value) && !"SEED".equals(value)) {
            throw new BusinessException("ST40005", "结算数据来源必须为 LIVE 或 SEED");
        }
        return value;
    }

    static BusinessException missing() {
        return new BusinessException("ST40402", "结算单不存在");
    }

    static BusinessException tooLarge() {
        return new BusinessException("ST41301", "结算单超过导出大小限制");
    }

    record Statement(String settlementNo, long merchantId, LocalDate periodStart, LocalDate periodEnd,
                     String status, String source, long revision, BigDecimal income, BigDecimal commission,
                     BigDecimal refund, BigDecimal adjustment, BigDecimal payable) {}

    record Line(long lineId, String sourceType, String sourceId, BigDecimal amount) {
        Map<String, Object> detail() {
            return Map.of("lineId", lineId, "sourceType", sourceType, "sourceId", sourceId, "amount", amount);
        }
    }

    record Snapshot(Statement statement, List<Line> lines, Instant asOf) {
        Map<String, Object> detail() {
            var result = new LinkedHashMap<String, Object>();
            result.put("settlementNo", statement.settlementNo());
            result.put("merchantId", statement.merchantId());
            result.put("periodStart", statement.periodStart().toString());
            result.put("periodEnd", statement.periodEnd().toString());
            result.put("income", statement.income());
            result.put("commission", statement.commission());
            result.put("refund", statement.refund());
            result.put("adjustment", statement.adjustment());
            result.put("payable", statement.payable());
            result.put("status", statement.status());
            result.put("source", statement.source());
            result.put("asOf", asOf.toString());
            result.put("revision", statement.revision());
            result.put("items", lines.stream().map(Line::detail).toList());
            return result;
        }
    }
}
