package com.geekmall.settlement;

import org.h2.jdbcx.JdbcDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class SettlementTestDatabase {
    private SettlementTestDatabase() {}

    static JdbcTemplate create() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:settlement_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        return new JdbcTemplate(ds);
    }

    static void behavioral(JdbcTemplate jdbc) throws IOException {
        String sql = migration("V5__round2_telemetry_export_invoice.sql");
        sql = sql.substring(sql.indexOf("CREATE TABLE behavioral_event_receipt"), sql.indexOf("ALTER TABLE invoice_application"));
        execute(jdbc, sql.replaceAll(" CHARACTER SET (ascii|utf8mb4) COLLATE (ascii_bin|utf8mb4_bin)", ""));
    }

    static void invoices(JdbcTemplate jdbc) throws IOException {
        String base = migration("V1__settlement.sql");
        execute(jdbc, base.substring(base.indexOf("CREATE TABLE invoice_title"), base.indexOf("CREATE TABLE analytics_metric_daily")));
        String version = migration("V5__round2_telemetry_export_invoice.sql");
        String alter = version.substring(version.indexOf("ALTER TABLE invoice_application"), version.indexOf("CREATE TABLE invoice_adjustment"));
        for (String line : alter.lines().map(String::strip).filter(line -> line.startsWith("ADD ")).toList()) {
            String clause = line.replaceFirst("[,;]$", "");
            if (clause.startsWith("ADD KEY")) continue;
            jdbc.execute("ALTER TABLE invoice_application " + clause.replace("ADD UNIQUE KEY", "ADD CONSTRAINT")
                    .replaceFirst("(ADD CONSTRAINT \\w+) \\(", "$1 UNIQUE ("));
        }
        execute(jdbc, version.substring(version.indexOf("CREATE TABLE invoice_adjustment")));
    }

    private static String migration(String name) throws IOException {
        return new ClassPathResource("db/migration/" + name).getContentAsString(StandardCharsets.UTF_8);
    }

    private static void execute(JdbcTemplate jdbc, String sql) {
        for (String statement : sql.split(";")) {
            if (!statement.isBlank()) jdbc.execute(statement);
        }
    }
}
