package com.geekmall.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.web.ServiceErrorHandler;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.geekmall.inventory.ReplacementReservationService.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReplacementReservationTest {
    private static final Scope SCOPE = new Scope("FF1", 44, 21, 31, 51, 2);
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ReplacementReservationService replacements;

    @BeforeEach
    void setUp() {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        var schemas = new ResourceDatabasePopulator();
        for (String migration : new String[]{"V1__inventory.sql", "V2__stock_reservation_outbox.sql",
                "V3__fulfillment_logistics.sql", "V8__aftersale_replacement_reservation.sql"}) {
            schemas.addScript(new ClassPathResource("db/migration/" + migration));
        }
        schemas.execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        replacements = new ReplacementReservationService(jdbc, new InventoryService(jdbc, new ObjectMapper()));
        jdbc.update("""
                INSERT INTO inventory_warehouse VALUES
                    (31,'WAREHOUSE1','First warehouse','31','address',0,'ENABLED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
                    (32,'WAREHOUSE2','Second warehouse','31','address',0,'ENABLED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        jdbc.update("""
                INSERT INTO inventory_sku_stock(id,merchant_id,warehouse_id,sku_id,physical_qty,locked_qty,created_at,updated_at)
                VALUES (1,21,31,51,9,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
                       (2,21,32,51,40,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
                       (3,22,31,51,40,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        jdbc.update("""
                INSERT INTO inventory_fulfillment VALUES
                    (101,'FF1','AS1',11,21,31,'SHIPPED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        jdbc.update("INSERT INTO inventory_fulfillment_item VALUES (102,101,44,51,5,3)");
        jdbc.update("""
                INSERT INTO inventory_stock_reservation
                    (id,reservation_no,order_id,order_no,merchant_id,warehouse_id,sku_id,quantity,status,expires_at,created_at,updated_at)
                VALUES (103,'RS1',1,'AS1',21,31,51,1,'RESERVED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
    }

    @AfterEach
    void shutdown() {
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    @Test
    void deductsExactlyOnceAndLeavesOriginalOrderReservationIntact() {
        assertThat(inTransaction(() -> replacements.reserve("AS1", SCOPE))).isEqualTo(new Result("AS1", Status.RESERVED, 2, false));
        assertThat(inTransaction(() -> replacements.reserve("AS1", SCOPE)).idempotentReplay()).isTrue();
        assertStock(9, 3);

        assertThat(inTransaction(() -> replacements.deduct("AS1", SCOPE))).isEqualTo(new Result("AS1", Status.DEDUCTED, 2, false));
        assertThat(inTransaction(() -> replacements.deduct("AS1", SCOPE)).idempotentReplay()).isTrue();
        assertThat(inTransaction(() -> replacements.reserve("AS1", SCOPE)).status()).isEqualTo(Status.DEDUCTED);
        assertThatThrownBy(() -> inTransaction(() -> replacements.release("AS1", SCOPE))).isInstanceOf(BusinessException.class);
        assertStock(7, 1);
        assertThat(jdbc.queryForObject("SELECT status FROM inventory_stock_reservation WHERE order_no='AS1'", String.class))
                .isEqualTo("RESERVED");
        assertThat(jdbc.queryForList("SELECT business_type FROM inventory_stock_log WHERE business_no='AS1'", String.class))
                .containsExactlyInAnyOrder("AFTERSALE_REPLACEMENT_RESERVE", "AFTERSALE_REPLACEMENT_DEDUCT");
    }

    @Test
    void releasesHoldAndFencesADelayedReserveAfterCancellation() {
        inTransaction(() -> replacements.reserve("AS1", SCOPE));
        assertThat(inTransaction(() -> replacements.release("AS1", SCOPE)).status()).isEqualTo(Status.RELEASED);
        assertThat(inTransaction(() -> replacements.release("AS1", SCOPE)).idempotentReplay()).isTrue();
        assertStock(9, 1);
        assertThatThrownBy(() -> inTransaction(() -> replacements.deduct("AS1", SCOPE))).isInstanceOf(BusinessException.class);

        inTransaction(() -> replacements.release("AS2", SCOPE));
        assertThatThrownBy(() -> inTransaction(() -> replacements.reserve("AS2", SCOPE))).isInstanceOf(BusinessException.class);
        assertStock(9, 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_stock_log WHERE business_no='AS2'", Integer.class))
                .isZero();
    }

    @Test
    void enforcesTheOriginalMerchantWarehouseSkuAndShippedQuantity() {
        for (Scope wrongScope : new Scope[]{
                new Scope("FF1", 44, 22, 31, 51, 2),
                new Scope("FF1", 44, 21, 32, 51, 2),
                new Scope("FF1", 44, 21, 31, 52, 2),
                new Scope("FF1", 44, 21, 31, 51, 4)
        }) {
            assertThatThrownBy(() -> inTransaction(() -> replacements.reserve("AS1", wrongScope)))
                    .isInstanceOf(BusinessException.class);
        }
        assertStock(9, 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_replacement_reservation", Integer.class)).isZero();
        inTransaction(() -> replacements.reserve("AS1", SCOPE));
        var changed = new Scope("FF1", 44, 21, 31, 51, 1);
        assertThatThrownBy(() -> inTransaction(() -> replacements.deduct("AS1", changed))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> inTransaction(() -> replacements.release("AS1", changed))).isInstanceOf(BusinessException.class);
        assertStock(9, 3);
    }

    @Test
    void insufficientStockRollsBackAndAllowsRetryInTheSameWarehouse() {
        jdbc.update("UPDATE inventory_sku_stock SET physical_qty=2 WHERE id=1");
        assertThatThrownBy(() -> inTransaction(() -> replacements.reserve("AS1", SCOPE)))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.code()).isEqualTo("IV40901"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_replacement_reservation", Integer.class)).isZero();
        assertStock(2, 1);
        jdbc.update("UPDATE inventory_sku_stock SET physical_qty=4 WHERE id=1");
        assertThat(inTransaction(() -> replacements.reserve("AS1", SCOPE)).status()).isEqualTo(Status.RESERVED);
        assertStock(4, 3);
    }

    @Test
    void concurrentDuplicateReservationsShareOneHold() throws Exception {
        try (var executor = Executors.newFixedThreadPool(2)) {
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<Result> reserve = () -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Reservation barrier timed out");
                }
                return inTransaction(() -> replacements.reserve("AS1", SCOPE));
            };
            var first = executor.submit(reserve);
            var second = executor.submit(reserve);
            boolean workersReady = ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            assertThat(workersReady).isTrue();
            assertThat(first.get(10, TimeUnit.SECONDS).idempotentReplay())
                    .isNotEqualTo(second.get(10, TimeUnit.SECONDS).idempotentReplay());
            assertStock(9, 3);
        }
    }

    @Test
    void missingAndOversizedInternalKeysAreRejectedOnEveryCommand() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new ReplacementReservationController(replacements, "inventory-test-key"))
                .setControllerAdvice(new ServiceErrorHandler()).build();
        for (String suffix : new String[]{"", "/deduct", "/release"}) {
            String path = "/api/v1/internal/inventory/replacement-reservations/AS1" + suffix;
            String body = new ObjectMapper().writeValueAsString(SCOPE);
            mvc.perform(post(path).contentType("application/json").content(body))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AU40304"));
            mvc.perform(post(path).header("X-Internal-Key", "x".repeat(257)).contentType("application/json").content(body))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AU40304"));
        }
        assertStock(9, 1);
    }

    private Result inTransaction(Supplier<Result> command) {
        return tx.execute(ignored -> command.get());
    }

    private void assertStock(int physical, int locked) {
        assertThat(jdbc.queryForList("SELECT physical_qty FROM inventory_sku_stock ORDER BY id", Integer.class))
                .containsExactly(physical, 40, 40);
        assertThat(jdbc.queryForList("SELECT locked_qty FROM inventory_sku_stock ORDER BY id", Integer.class))
                .containsExactly(locked, 0, 0);
    }
}
