package com.geekmall.aftersale;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.TenantContext;
import com.geekmall.common.web.ServiceErrorHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AftersaleWarehouseAttributionTest {
    private static final String INTERNAL_KEY = "test-internal-key";

    private JdbcTemplate jdbc;
    private AftersaleController aftersaleController;
    private MockMvc mockMvc;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:aftersale_attr_" + UUID.randomUUID()
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        PlatformTransactionManager txManager = new DataSourceTransactionManager(dataSource);
        mapper = new ObjectMapper();

        jdbc.execute("""
                CREATE TABLE aftersale_order (
                    id BIGINT PRIMARY KEY,
                    aftersale_no VARCHAR(64) NOT NULL,
                    order_no VARCHAR(64) NOT NULL,
                    order_item_id BIGINT NOT NULL,
                    user_id BIGINT NOT NULL,
                    merchant_id BIGINT NOT NULL,
                    type VARCHAR(32) NOT NULL,
                    quantity INT NOT NULL,
                    reason VARCHAR(500) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    requested_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    estimated_amount DECIMAL(18,2) NULL,
                    approved_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    approve_reason VARCHAR(500) NULL,
                    actual_refund_amount DECIMAL(18,2) NULL,
                    snapshot_json VARCHAR(2000) NOT NULL,
                    refund_retry_at TIMESTAMP(3) NULL,
                    refund_retry_count INT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP(3) NOT NULL,
                    updated_at TIMESTAMP(3) NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE aftersale_log (
                    id BIGINT PRIMARY KEY,
                    aftersale_id BIGINT NOT NULL,
                    from_status VARCHAR(32) NULL,
                    to_status VARCHAR(32) NOT NULL,
                    operator_type VARCHAR(32) NOT NULL,
                    operator_id BIGINT NOT NULL,
                    reason VARCHAR(500) NULL,
                    created_at TIMESTAMP(3) NOT NULL
                )
                """);

        org.springframework.jdbc.datasource.init.ResourceDatabasePopulator migration =
                new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource("db/migration/V4__round2_exchange_repair_workflow.sql"));
        migration.execute(dataSource);
        jdbc.execute("CREATE TABLE aftersale_order_item_lock (order_item_id BIGINT PRIMARY KEY)");

        TradeOrderClient stubTradeOrders = new TradeOrderClient("http://localhost:9005", INTERNAL_KEY);
        aftersaleController = new AftersaleController(jdbc, mapper, stubTradeOrders, txManager);
        AftersaleInternalController internalController = new AftersaleInternalController(aftersaleController, INTERNAL_KEY);
        mockMvc = MockMvcBuilders.standaloneSetup(internalController)
                .setControllerAdvice(new ServiceErrorHandler())
                .build();

        insertAftersale(1001L, "AS-1001", "ORD-100", 5001L, 10L, 2001L, "RETURN_REFUND", 1, "RETURNING");
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void rejectsCrossMerchantWarehouseReceiveWithoutMutatingState() throws Exception {
        String body = payload("FF-B-9001", 2002L, "ORD-100", 22L,
                List.of(item(5001L, 11001L, 1, 1, 1)));

        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1001/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-cross-merchant")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AS40311"));

        assertThat(statusOf("AS-1001")).isEqualTo("RETURNING");
        assertThat(logCount(1001L)).isZero();
    }

    @Test
    void rejectsWrongOrderNoWithoutMutatingState() throws Exception {
        String body = payload("FF-A-9001", 2001L, "ORD-WRONG", 21L,
                List.of(item(5001L, 11001L, 1, 1, 1)));

        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1001/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-wrong-order")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AS40312"));

        assertThat(statusOf("AS-1001")).isEqualTo("RETURNING");
        assertThat(logCount(1001L)).isZero();
    }

    @Test
    void rejectsMissingOrderItemIdWithoutMutatingState() throws Exception {
        String body = payload("FF-A-9001", 2001L, "ORD-100", 21L,
                List.of(item(5002L, 11002L, 1, 1, 1)));

        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1001/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-wrong-item")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AS40313"));

        assertThat(statusOf("AS-1001")).isEqualTo("RETURNING");
        assertThat(logCount(1001L)).isZero();
    }

    @Test
    void rejectsUnshippedItemWithoutMutatingState() throws Exception {
        String body = payload("FF-A-9001", 2001L, "ORD-100", 21L,
                List.of(item(5001L, 11001L, 1, 0, 2)));

        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1001/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-unshipped")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("AS40911"));

        assertThat(statusOf("AS-1001")).isEqualTo("RETURNING");
        assertThat(logCount(1001L)).isZero();
    }

    @Test
    void rejectsOverQuantityAcrossAftersalesWithoutMutatingState() throws Exception {
        insertAftersale(1002L, "AS-1002", "ORD-100", 5001L, 10L, 2001L, "RETURN_REFUND", 1, "COMPLETED");
        jdbc.update("UPDATE aftersale_order SET quantity=2 WHERE aftersale_no='AS-1001'");

        String body = payload("FF-A-9001", 2001L, "ORD-100", 21L,
                List.of(item(5001L, 11001L, 2, 2, 2)));

        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1001/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-over-qty")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("AS40911"));

        assertThat(statusOf("AS-1001")).isEqualTo("RETURNING");
        assertThat(logCount(1001L)).isZero();
    }

    @Test
    void validWarehouseReceiveAdvancesAndIdempotentReplayChecksAttributionFirst() throws Exception {
        String validBody = payload("FF-A-9001", 2001L, "ORD-100", 21L,
                List.of(item(5001L, 11001L, 1, 1, 1)));

        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1001/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-ok-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("REFUNDING"));

        assertThat(statusOf("AS-1001")).isEqualTo("REFUNDING");
        assertThat(logCount(1001L)).isEqualTo(2);

        // Idempotent replay with valid attribution succeeds without duplicating logs
        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1001/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-ok-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("REFUNDING"));

        assertThat(logCount(1001L)).isEqualTo(2);

        // Mismatched replay is still rejected BEFORE idempotent replay check
        String crossMerchantBody = payload("FF-B-9001", 2002L, "ORD-100", 22L,
                List.of(item(5001L, 11001L, 1, 1, 1)));

        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1001/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-replay-bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(crossMerchantBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AS40311"));
    }

    @Test
    void exchangeAftersaleCompletesAndRejectsMissingOrBadKeyOrEmptyItems() throws Exception {
        insertAftersale(1003L, "AS-1003", "ORD-100", 5003L, 10L, 2001L, "EXCHANGE", 2, "RETURNING");

        // Uses max(shippedQty=1, merchantTotalShippedQty=2) when item is split across warehouses and this fulfillment shipped > 0
        String exchangeBody = payload("FF-A-9001", 2001L, "ORD-100", 21L,
                List.of(item(5003L, 11003L, 1, 1, 2)));

        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1003/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(exchangeBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMPLETED"));

        mockMvc.perform(post("/api/v1/internal/aftersales/AS-MISSING/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-missing")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(exchangeBody))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("AS40401"));

        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1001/warehouse-receive")
                        .header("X-Internal-Key", "wrong-key")
                        .requestAttr("requestId", "req-bad-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(exchangeBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AU40304"));

        String emptyItemsBody = payload("FF-A-9001", 2001L, "ORD-100", 21L, List.of());
        mockMvc.perform(post("/api/v1/internal/aftersales/AS-1001/warehouse-receive")
                        .header("X-Internal-Key", INTERNAL_KEY)
                        .requestAttr("requestId", "req-empty-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(emptyItemsBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CM40001"));
    }

    @Test
    void merchantReceiveEndpointPreservesTenantScopeAndRepairsComplete() {
        insertAftersale(1004L, "AS-1004", "ORD-100", 5004L, 10L, 2001L, "REPAIR", 1, "RETURNING");
        var merchantB = new AuthPrincipal(22L, "merchant_b", "BACKOFFICE", 2002L, 3002L, Set.of("MERCHANT"), Set.of());
        var merchantA = new AuthPrincipal(21L, "merchant_a", "BACKOFFICE", 2001L, 3001L, Set.of("MERCHANT"), Set.of());

        var reqB = new org.springframework.mock.web.MockHttpServletRequest();
        reqB.setAttribute("requestId", "req-merchant-b");
        TenantContext.setMerchantId(2002L);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> aftersaleController.receive("AS-1004", merchantB, reqB))
                .isInstanceOf(com.geekmall.common.api.BusinessException.class)
                .extracting(e -> ((com.geekmall.common.api.BusinessException) e).code())
                .isEqualTo("AS40401");
        assertThat(statusOf("AS-1004")).isEqualTo("RETURNING");

        TenantContext.setMerchantId(2001L);
        var reqA = new org.springframework.mock.web.MockHttpServletRequest();
        reqA.setAttribute("requestId", "req-merchant-a");
        var res = aftersaleController.receive("AS-1004", merchantA, reqA);
        assertThat(res.data()).containsEntry("status", "COMPLETED");
        assertThat(statusOf("AS-1004")).isEqualTo("COMPLETED");
    }

    private void insertAftersale(long id, String no, String orderNo, long orderItemId,
                                 long userId, long merchantId, String type, int quantity, String status) {
        jdbc.update("""
                INSERT INTO aftersale_order(id,aftersale_no,order_no,order_item_id,user_id,merchant_id,type,quantity,reason,status,requested_amount,approved_amount,snapshot_json,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,'质量问题',?,100.00,100.00,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, no, orderNo, orderItemId, userId, merchantId, type, quantity, status);
        if (AftersaleWorkflow.applies(type)) {
            jdbc.update("UPDATE aftersale_order SET workflow_stage='LEGACY_PENDING' WHERE id=?", id);
        }
    }

    private String statusOf(String no) {
        return jdbc.queryForObject("SELECT status FROM aftersale_order WHERE aftersale_no=?", String.class, no);
    }

    private int logCount(long aftersaleId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM aftersale_log WHERE aftersale_id=?", Integer.class, aftersaleId);
        return count == null ? 0 : count;
    }

    private String payload(String fulfillmentNo, long merchantId, String orderNo, long operatorId, List<Map<String, Object>> items)
            throws Exception {
        return mapper.writeValueAsString(Map.of(
                "fulfillmentNo", fulfillmentNo,
                "merchantId", merchantId,
                "orderNo", orderNo,
                "operatorId", operatorId,
                "items", items
        ));
    }

    private Map<String, Object> item(long orderItemId, long skuId, int quantity, int shippedQty, int merchantTotalShippedQty) {
        return Map.of(
                "orderItemId", orderItemId,
                "skuId", skuId,
                "quantity", quantity,
                "shippedQty", shippedQty,
                "merchantTotalShippedQty", merchantTotalShippedQty
        );
    }
}
