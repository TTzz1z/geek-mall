package com.geekmall.service;

import com.geekmall.common.domain.DistributedId;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persists and queries SLA timeout / breach records with full ticket and order traceability.
 */
@Service
class ServiceSlaService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    ServiceSlaService(JdbcTemplate jdbc, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
    }

    @Scheduled(fixedDelayString = "${geek.sla.scan-interval-ms:60000}")
    void scheduledScan() {
        scanAndPersistBreaches(Instant.now());
    }

    int scanAndPersistBreaches(Instant now) {
        Timestamp nowTs = Timestamp.from(now);
        return tx.execute(status -> {
            List<Map<String, Object>> overdue = jdbc.queryForList("""
                    SELECT id, ticket_no, order_no, aftersale_no, priority, status, sla_due_at
                    FROM service_ticket
                    WHERE status NOT IN ('RESOLVED', 'CLOSED') AND sla_due_at < ?
                    FOR UPDATE
                    """, nowTs);
            int inserted = 0;
            for (Map<String, Object> ticket : overdue) {
                long ticketId = ((Number) ticket.get("id")).longValue();
                String ticketNo = String.valueOf(ticket.get("ticket_no"));
                String orderNo = ticket.get("order_no") == null ? null : String.valueOf(ticket.get("order_no"));
                String aftersaleNo = ticket.get("aftersale_no") == null ? null : String.valueOf(ticket.get("aftersale_no"));
                String priority = String.valueOf(ticket.get("priority"));
                String ticketStatus = String.valueOf(ticket.get("status"));
                Timestamp dueTs = (Timestamp) ticket.get("sla_due_at");
                Instant dueAt = dueTs.toInstant();
                long overdueSeconds = Math.max(1L, Duration.between(dueAt, now).getSeconds());

                var existing = jdbc.queryForList("""
                        SELECT id, trace_status FROM service_sla_breach
                        WHERE ticket_id=? AND sla_due_at=?
                        FOR UPDATE
                        """, ticketId, dueTs);

                if (existing.isEmpty()) {
                    String detail = "工单超过 SLA 截止时间，超时 " + overdueSeconds + " 秒";
                    try {
                        jdbc.update("""
                                INSERT INTO service_sla_breach
                                  (id, ticket_id, ticket_no, order_no, aftersale_no, priority, ticket_status,
                                   sla_due_at, breached_at, overdue_seconds, trace_status, detail, created_at, updated_at)
                                VALUES(?,?,?,?,?,?,?,?,?,?,'BREACHED',?,?,?)
                                """, DistributedId.next(), ticketId, ticketNo, orderNo, aftersaleNo, priority,
                                ticketStatus, dueTs, nowTs, overdueSeconds, detail, nowTs, nowTs);
                        jdbc.update("""
                                UPDATE service_ticket
                                SET sla_breached=1, sla_breached_at=COALESCE(sla_breached_at, ?), updated_at=?
                                WHERE id=?
                                """, nowTs, nowTs, ticketId);
                        jdbc.update("""
                                INSERT INTO service_ticket_log(id,ticket_id,action,operator_id,content,created_at)
                                VALUES(?,?,'SLA_BREACH',0,?,?)
                                """, DistributedId.next(), ticketId, detail, nowTs);
                        inserted++;
                    } catch (DuplicateKeyException ignored) {
                        // Concurrent scan already inserted this exact (ticket_id, sla_due_at) breach record.
                    }
                } else {
                    jdbc.update("""
                            UPDATE service_sla_breach
                            SET overdue_seconds=?, ticket_status=?, order_no=COALESCE(order_no, ?),
                                aftersale_no=COALESCE(aftersale_no, ?), updated_at=?
                            WHERE id=?
                            """, overdueSeconds, ticketStatus, orderNo, aftersaleNo, nowTs, existing.getFirst().get("id"));
                    jdbc.update("""
                            UPDATE service_ticket
                            SET sla_breached=1, sla_breached_at=COALESCE(sla_breached_at, ?)
                            WHERE id=? AND sla_breached=0
                            """, nowTs, ticketId);
                }
            }
            return inserted;
        });
    }

    void markResolvedIfBreached(long ticketId, String ticketStatus, Instant now) {
        Timestamp nowTs = Timestamp.from(now);
        jdbc.update("""
                UPDATE service_sla_breach
                SET trace_status='RESOLVED', ticket_status=?, resolved_at=COALESCE(resolved_at, ?), updated_at=?
                WHERE ticket_id=? AND trace_status <> 'RESOLVED'
                """, ticketStatus, nowTs, nowTs, ticketId);
    }

    void syncTicketStatus(long ticketId, String ticketStatus, Instant now) {
        jdbc.update("""
                UPDATE service_sla_breach
                SET ticket_status=?, updated_at=?
                WHERE ticket_id=? AND trace_status <> 'RESOLVED'
                """, ticketStatus, Timestamp.from(now), ticketId);
    }

    Map<String, Object> summary(Instant now) {
        scanAndPersistBreaches(now);
        Timestamp nowTs = Timestamp.from(now);
        Integer breached = jdbc.queryForObject("""
                SELECT COUNT(*) FROM service_ticket
                WHERE status NOT IN ('RESOLVED','CLOSED') AND sla_due_at < ?
                """, Integer.class, nowTs);
        Integer openCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM service_ticket
                WHERE status NOT IN ('RESOLVED','CLOSED')
                """, Integer.class);
        Integer totalBreaches = jdbc.queryForObject("SELECT COUNT(*) FROM service_sla_breach", Integer.class);
        List<Map<String, Object>> samples = jdbc.query("""
                SELECT t.ticket_no, t.order_no, t.aftersale_no,
                       t.priority, t.status, t.title, t.sla_due_at,
                       b.breached_at, b.overdue_seconds, b.trace_status
                FROM service_ticket t
                LEFT JOIN service_sla_breach b ON b.ticket_id = t.id AND b.sla_due_at = t.sla_due_at
                WHERE t.status NOT IN ('RESOLVED','CLOSED') AND t.sla_due_at < ?
                ORDER BY t.sla_due_at ASC
                LIMIT 10
                """, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ticketNo", rs.getString("ticket_no"));
            m.put("orderNo", rs.getString("order_no"));
            m.put("aftersaleNo", rs.getString("aftersale_no"));
            m.put("priority", rs.getString("priority"));
            m.put("status", rs.getString("status"));
            m.put("title", rs.getString("title"));
            m.put("slaDueAt", rs.getTimestamp("sla_due_at"));
            m.put("breachedAt", rs.getTimestamp("breached_at"));
            m.put("overdueSeconds", rs.getObject("overdue_seconds"));
            m.put("traceStatus", rs.getString("trace_status"));
            return m;
        }, nowTs);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slaBreachCount", breached == null ? 0 : breached);
        out.put("openTicketCount", openCount == null ? 0 : openCount);
        out.put("totalBreachRecords", totalBreaches == null ? 0 : totalBreaches);
        out.put("source", "service_ticket");
        out.put("breachTable", "service_sla_breach");
        out.put("samples", samples);
        return out;
    }

    List<Map<String, Object>> listBreaches(String ticketNo, String orderNo, String aftersaleNo, String traceStatus, Instant now) {
        scanAndPersistBreaches(now);
        StringBuilder sql = new StringBuilder("""
                SELECT id, ticket_id, ticket_no, order_no, aftersale_no, priority, ticket_status,
                       sla_due_at, breached_at, overdue_seconds, resolved_at, trace_status, detail, updated_at
                FROM service_sla_breach
                WHERE 1=1
                """);
        List<Object> params = new ArrayList<>();
        if (ticketNo != null && !ticketNo.isBlank()) {
            sql.append(" AND ticket_no=?");
            params.add(ticketNo.trim());
        }
        if (orderNo != null && !orderNo.isBlank()) {
            sql.append(" AND order_no=?");
            params.add(orderNo.trim());
        }
        if (aftersaleNo != null && !aftersaleNo.isBlank()) {
            sql.append(" AND aftersale_no=?");
            params.add(aftersaleNo.trim());
        }
        if (traceStatus != null && !traceStatus.isBlank()) {
            sql.append(" AND trace_status=?");
            params.add(traceStatus.trim().toUpperCase());
        }
        sql.append(" ORDER BY breached_at DESC, id DESC LIMIT 100");
        return jdbc.query(sql.toString(), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("ticketId", rs.getLong("ticket_id"));
            m.put("ticketNo", rs.getString("ticket_no"));
            m.put("orderNo", rs.getString("order_no"));
            m.put("aftersaleNo", rs.getString("aftersale_no"));
            m.put("priority", rs.getString("priority"));
            m.put("ticketStatus", rs.getString("ticket_status"));
            m.put("slaDueAt", rs.getTimestamp("sla_due_at"));
            m.put("breachedAt", rs.getTimestamp("breached_at"));
            m.put("overdueSeconds", rs.getLong("overdue_seconds"));
            m.put("resolvedAt", rs.getTimestamp("resolved_at"));
            m.put("traceStatus", rs.getString("trace_status"));
            m.put("detail", rs.getString("detail"));
            m.put("updatedAt", rs.getTimestamp("updated_at"));
            return m;
        }, params.toArray());
    }
}
