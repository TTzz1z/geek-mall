package com.geekmall.settlement;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class SettlementMigrationIT {
    @Container
    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("settlement_mig_base")
            .withUsername("root")
            .withPassword("test");

    @Test
    void migratesCleanAndUpgradesHistoricalStatementProvenance() throws Exception {
        String loc = Path.of("src", "main", "resources", "db", "migration").toAbsolutePath().normalize().toString();

        // 1. Clean V1..V5 + R__phase5_settlement_seed
        createDb("settlement_clean");
        var clean = flyway("settlement_clean", loc);
        assertThat(clean.migrate().migrationsExecuted).isGreaterThanOrEqualTo(5);
        clean.validate();
        try (var conn = DriverManager.getConnection(url("settlement_clean"), "root", mysql.getPassword());
             var st = conn.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM analytics_metric_daily WHERE data_source='SEED'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(8);
        }

        // 2. Upgrade V2 -> V5 with existing settlement + seed rows
        String root = System.getenv().getOrDefault("ACCEPTANCE_TEMP_DIR", System.getProperty("java.io.tmpdir"));
        Path staging = Files.createTempDirectory(Path.of(root), "settlement-v2-");
        try {
            try (var files = Files.list(Path.of(loc))) {
                for (Path file : files.filter(p -> p.getFileName().toString().matches("V[1-2]__.*\\.sql")).toList()) {
                    Files.copy(file, staging.resolve(file.getFileName()));
                }
            }
            createDb("settlement_upgrade");
            var old = flyway("settlement_upgrade", staging.toString());
            assertThat(old.migrate().migrationsExecuted).isEqualTo(2);
            try (var conn = DriverManager.getConnection(url("settlement_upgrade"), "root", mysql.getPassword());
                 var st = conn.createStatement()) {
                st.executeUpdate("INSERT INTO settlement_pending_item(id,merchant_id,order_no,order_item_id,income,commission,refund_amount,status,created_at,updated_at) VALUES(93001,2001,'GM-SEED',9300101,100.00,5.00,0.00,'PENDING',NOW(),NOW())");
                st.executeUpdate("INSERT INTO settlement_pending_item(id,merchant_id,order_no,order_item_id,income,commission,refund_amount,status,created_at,updated_at) VALUES(1001,2001,'GM-LIVE',8001,100.00,5.00,0.00,'PENDING',NOW(),NOW())");
                st.executeUpdate("INSERT INTO settlement_refund_application(refund_no,order_item_id,amount,created_at) VALUES('RF-LEG-1',8001,25.00,NOW())");
                st.executeUpdate("""
                        INSERT INTO settlement_pending_item(id,merchant_id,order_no,order_item_id,income,commission,
                            refund_amount,status,created_at,updated_at) VALUES
                        (1002,2001,'GM-LIVE2',8002,100,5,0,'SETTLED',NOW(),NOW()),
                        (93002,2001,'GM-SEED2',9300102,100,5,0,'SETTLED',NOW(),NOW())
                        """);
                st.executeUpdate("""
                        INSERT INTO settlement_statement(id,settlement_no,merchant_id,period_start,period_end,income,
                            commission,refund,payable,status,created_at,updated_at) VALUES
                        (900,'ST-LIVE',2001,CURDATE(),CURDATE(),100,5,0,95,'CONFIRMED',NOW(),NOW()),
                        (901,'ST-SEED',2001,CURDATE(),CURDATE(),100,5,0,95,'CONFIRMED',NOW(),NOW()),
                        (902,'ST-MIXED',2001,CURDATE(),CURDATE(),200,10,0,190,'CONFIRMED',NOW(),NOW()),
                        (903,'ST-UNKNOWN',2001,CURDATE(),CURDATE(),100,5,0,95,'PENDING',NOW(),NOW()),
                        (904,'ST-EMPTY',2001,CURDATE(),CURDATE(),0,0,0,0,'PENDING',NOW(),NOW())
                        """);
                st.executeUpdate("""
                        INSERT INTO settlement_statement_item(id,statement_id,source_type,source_id,amount) VALUES
                        (1,900,'ORDER_ITEM','8001',100.00),(2,901,'ORDER_ITEM','9300101',100.00),
                        (3,902,'ORDER_ITEM','8002',100.00),(4,902,'ORDER_ITEM','9300102',100.00),
                        (5,903,'ORDER_ITEM','99999',100.00)
                        """);
            }
            var head = flyway("settlement_upgrade", loc);
            assertThat(head.migrate().migrationsExecuted).isGreaterThanOrEqualTo(3);
            head.validate();
            try (var conn = DriverManager.getConnection(url("settlement_upgrade"), "root", mysql.getPassword());
                 var st = conn.createStatement();
                 var rs = st.executeQuery("SELECT id, data_source, metric_date FROM settlement_pending_item WHERE id IN (93001, 1001) ORDER BY id")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong("id")).isEqualTo(1001L);
                assertThat(rs.getString("data_source")).isEqualTo("LIVE");
                assertThat(rs.getDate("metric_date")).isNotNull();
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong("id")).isEqualTo(93001L);
                assertThat(rs.getString("data_source")).isEqualTo("SEED");
            }
            try (var conn = DriverManager.getConnection(url("settlement_upgrade"), "root", mysql.getPassword());
                 var st = conn.createStatement();
                 var rs = st.executeQuery("SELECT settlement_no,data_source,status,revision FROM settlement_statement ORDER BY id")) {
                String[] expectedSource = {"LIVE", "SEED", "REVIEW_REQUIRED", "REVIEW_REQUIRED", "REVIEW_REQUIRED"};
                for (String source : expectedSource) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("data_source")).isEqualTo(source);
                    assertThat(rs.getString("status")).isEqualTo("REVIEW_REQUIRED".equals(source) ? source : "CONFIRMED");
                    assertThat(rs.getLong("revision")).isEqualTo(1);
                }
                assertThat(rs.next()).isFalse();
            }
        } finally {
            try (var files = Files.list(staging)) {
                for (Path p : files.toList()) Files.delete(p);
            }
            Files.delete(staging);
        }
    }

    private static void createDb(String db) throws Exception {
        try (var conn = DriverManager.getConnection(mysql.getJdbcUrl(), "root", mysql.getPassword());
             var st = conn.createStatement()) {
            st.execute("CREATE DATABASE " + db + " CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
    }

    private static String url(String db) {
        return mysql.getJdbcUrl().replace("/settlement_mig_base", "/" + db);
    }

    private static Flyway flyway(String db, String location) {
        return Flyway.configure().locations("filesystem:" + location).dataSource(url(db), "root", mysql.getPassword()).load();
    }
}
