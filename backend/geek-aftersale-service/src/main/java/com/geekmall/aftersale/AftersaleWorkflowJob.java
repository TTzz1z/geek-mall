package com.geekmall.aftersale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import static com.geekmall.aftersale.AftersaleInventoryClient.Operation;
import static com.geekmall.aftersale.AftersaleWorkflow.Stage;

@Component
class AftersaleWorkflowJob {
    private static final Logger log = LoggerFactory.getLogger(AftersaleWorkflowJob.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AftersaleWorkflow workflow;
    private final AftersaleInventoryClient inventory;

    AftersaleWorkflowJob(JdbcTemplate jdbc, PlatformTransactionManager manager, AftersaleWorkflow workflow,
                         AftersaleInventoryClient inventory) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.workflow = workflow;
        this.inventory = inventory;
    }

    @Scheduled(fixedDelayString = "${geek.aftersale.inventory-poll-ms:1000}")
    void runInventory() {
        var ids = jdbc.query("""
                SELECT aftersale_id, command_type FROM aftersale_inventory_command
                WHERE done=FALSE AND next_attempt_at<=? ORDER BY next_attempt_at,aftersale_id,command_type LIMIT 25
                """, (rs, i) -> new Command(rs.getLong("aftersale_id"), Operation.valueOf(rs.getString("command_type"))),
                Timestamp.from(Instant.now()));
        for (var id : ids) {
            try {
                process(id, Instant.now());
            } catch (RuntimeException e) {
                log.warn("Aftersale inventory command {} for case {} could not complete", id.operation(), id.caseId(), e);
            }
        }
    }

    void process(Command id, Instant now) {
        Attempt attempt = tx.execute(status -> claim(id, now));
        if (attempt == null) return;

        var result = inventory.execute(id.operation(), attempt.aftersaleNo(), attempt.scope());
        if (result == AftersaleInventoryClient.Result.APPLIED) {
            tx.executeWithoutResult(status -> finish(attempt));
        } else if (result == AftersaleInventoryClient.Result.UNAVAILABLE) {
            log.warn("Aftersale inventory dependency unavailable for {} on {}", id.operation(), attempt.aftersaleNo());
        }
    }

    private Attempt claim(Command id, Instant now) {
        var row = lockedCase(id.caseId());
        var command = commandRow(id);
        if (Boolean.TRUE.equals(command.get("done")) || timestamp(command, "next_attempt_at").isAfter(now)) return null;
        Stage stage = AftersaleWorkflow.stage(row);
        if ((id.operation() == Operation.RESERVE && stage != Stage.REPLACEMENT_PENDING)
                || (id.operation() == Operation.DEDUCT && stage != Stage.REPLACEMENT_READY)) {
            done(id);
            return null;
        }
        Instant deadline = timestamp(command, "deadline_at");
        if (deadline != null && !deadline.isAfter(now)) {
            workflow.replacementExpired(row, now);
            done(id);
            return null;
        }

        int attempt = ((Number) command.get("attempts")).intValue() + 1;
        Instant next = now.plus(1, ChronoUnit.MINUTES);
        if (deadline != null && next.isAfter(deadline)) next = deadline;
        jdbc.update("""
                UPDATE aftersale_inventory_command SET attempts=?,next_attempt_at=? WHERE aftersale_id=? AND command_type=?
                """, attempt, Timestamp.from(next), id.caseId(), id.operation().name());
        return new Attempt(id, (String) row.get("aftersale_no"), attempt, AftersaleInventoryClient.Scope.from(row));
    }

    private void finish(Attempt attempt) {
        Command id = attempt.command();
        var row = lockedCase(id.caseId());
        var current = commandRow(id);
        if (Boolean.TRUE.equals(current.get("done")) || ((Number) current.get("attempts")).intValue() != attempt.number()) return;

        switch (id.operation()) {
            case RESERVE -> {
                if (timestamp(current, "deadline_at").isAfter(Instant.now())) {
                    workflow.advance(row, Stage.REPLACEMENT_READY, "SYSTEM", 0, null);
                } else {
                    workflow.replacementExpired(row, Instant.now());
                }
            }
            case DEDUCT -> workflow.markShipped(row, "SYSTEM", 0);
            case RELEASE -> { }
        }
        done(id);
    }

    @Scheduled(fixedDelayString = "${geek.aftersale.auto-close-poll-ms:60000}")
    void autoClose() {
        autoClose(Instant.now());
    }

    void autoClose(Instant now) {
        Timestamp cutoff = Timestamp.from(now.minus(7, ChronoUnit.DAYS));
        var due = jdbc.queryForList("""
                SELECT id FROM aftersale_order WHERE workflow_stage='OUTBOUND_SHIPPED' AND outbound_delivered_at<=?
                ORDER BY outbound_delivered_at,id LIMIT 100
                """, Long.class, cutoff);
        for (long id : due) {
            tx.executeWithoutResult(status -> {
                var row = lockedCase(id);
                var delivered = (Timestamp) row.get("outbound_delivered_at");
                if (AftersaleWorkflow.stage(row) == Stage.OUTBOUND_SHIPPED && delivered != null && !delivered.after(cutoff)) {
                    workflow.complete(row, "SYSTEM", 0);
                }
            });
        }
    }

    private Map<String, Object> lockedCase(long id) {
        return jdbc.queryForMap("SELECT * FROM aftersale_order WHERE id=? FOR UPDATE", id);
    }

    private Map<String, Object> commandRow(Command id) {
        return jdbc.queryForMap("SELECT * FROM aftersale_inventory_command WHERE aftersale_id=? AND command_type=?",
                id.caseId(), id.operation().name());
    }

    private void done(Command id) {
        jdbc.update("UPDATE aftersale_inventory_command SET done=TRUE WHERE aftersale_id=? AND command_type=?",
                id.caseId(), id.operation().name());
    }

    private static Instant timestamp(Map<String, Object> row, String key) {
        return row.get(key) instanceof Timestamp value ? value.toInstant() : null;
    }

    record Command(long caseId, Operation operation) {}
    private record Attempt(Command command, String aftersaleNo, int number, AftersaleInventoryClient.Scope scope) {}
}
