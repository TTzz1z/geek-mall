package com.geekmall.aftersale;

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
class AftersaleMigrationIT {
    @Container
    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("aftersale_mig_base")
            .withUsername("root")
            .withPassword("test");

    @Test
    void migratesCleanAndUpgradesFromV2ToV4() throws Exception {
        String loc = Path.of("src", "main", "resources", "db", "migration").toAbsolutePath().normalize().toString();

        // 1. Clean V1..V4
        createDb("aftersale_clean");
        var clean = flyway("aftersale_clean", loc);
        assertThat(clean.migrate().migrationsExecuted).isEqualTo(4);
        clean.validate();

        // 2. Upgrade V2 -> V4 with existing aftersale_order row
        String root = System.getenv().getOrDefault("ACCEPTANCE_TEMP_DIR", System.getProperty("java.io.tmpdir"));
        Path staging = Files.createTempDirectory(Path.of(root), "aftersale-v2-");
        try {
            try (var files = Files.list(Path.of(loc))) {
                for (Path file : files.filter(p -> p.getFileName().toString().matches("V[1-2]__.*\\.sql")).toList()) {
                    Files.copy(file, staging.resolve(file.getFileName()));
                }
            }
            createDb("aftersale_upgrade");
            var old = flyway("aftersale_upgrade", staging.toString());
            assertThat(old.migrate().migrationsExecuted).isEqualTo(2);
            try (var conn = DriverManager.getConnection(url("aftersale_upgrade"), "root", mysql.getPassword());
                 var st = conn.createStatement()) {
                st.executeUpdate("""
                        INSERT INTO aftersale_order(id,aftersale_no,order_no,order_item_id,user_id,merchant_id,type,quantity,reason,status,requested_amount,approved_amount,snapshot_json,created_at,updated_at)
                        VALUES(101,'AS-LEGACY','ORD-1',5001,10,2001,'REFUND_ONLY',1,'test','APPLIED',50.00,0.00,'{}',NOW(),NOW()),
                        (102,'AS-EXCHANGE','ORD-1',5002,10,2001,'EXCHANGE',1,'test','EXCHANGING',0,0,'{}',NOW(),NOW()),
                        (103,'AS-REPAIR','ORD-1',5003,10,2001,'REPAIR',1,'test','COMPLETED',0,0,'{}',NOW(),NOW())
                        """);
            }
            var head = flyway("aftersale_upgrade", loc);
            assertThat(head.migrate().migrationsExecuted).isEqualTo(2);
            head.validate();
            try (var conn = DriverManager.getConnection(url("aftersale_upgrade"), "root", mysql.getPassword());
                 var st = conn.createStatement();
                 var rs = st.executeQuery("SELECT estimated_amount, approve_reason, actual_refund_amount FROM aftersale_order WHERE aftersale_no='AS-LEGACY'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getObject(1)).isNull();
                assertThat(rs.getObject(2)).isNull();
                assertThat(rs.getObject(3)).isNull();
                try (var stages = st.executeQuery("SELECT workflow_stage FROM aftersale_order ORDER BY id")) {
                    assertThat(stages.next()).isTrue();
                    assertThat(stages.getString(1)).isNull();
                    assertThat(stages.next()).isTrue();
                    assertThat(stages.getString(1)).isEqualTo("LEGACY_PENDING");
                    assertThat(stages.next()).isTrue();
                    assertThat(stages.getString(1)).isEqualTo("COMPLETED");
                }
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
        return mysql.getJdbcUrl().replace("/aftersale_mig_base", "/" + db);
    }

    private static Flyway flyway(String db, String location) {
        return Flyway.configure().locations("filesystem:" + location).dataSource(url(db), "root", mysql.getPassword()).load();
    }
}
