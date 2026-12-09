package com.geekmall.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.web.ServiceErrorHandler;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TradeOrderSupportTest {
    private static final String KEY = "fixture-internal-key";
    private static final String ORDER_PATH = "/api/v1/internal/trade/orders";
    private static final String CLAIM_PATH = "/api/v1/internal/trade/invoice-claims";
    private static final BigDecimal REFUND_AMOUNT = new BigDecimal("25.50");
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;
    private TradeOrderSupportService orders;
    private RefundService refunds;
    private TradeTasks tasks;

    @BeforeEach
    void setUp() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:order_support_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        var invoices = new TradeOrderSupportService(jdbc, new TradeEventStore(jdbc, mapper));
        orders = transactional(invoices, manager);
        tasks = mock(TradeTasks.class);
        refunds = transactional(new RefundService(jdbc, mock(SettlementClient.class), tasks, invoices, manager), manager);
        jdbc.execute("""
                CREATE TABLE trade_order(id BIGINT PRIMARY KEY,order_no VARCHAR(64) UNIQUE,user_id BIGINT,
                    status VARCHAR(32),paid_payment_id BIGINT);
                CREATE TABLE trade_sub_order(id BIGINT PRIMARY KEY,order_id BIGINT,sub_order_no VARCHAR(64) UNIQUE,
                    merchant_id BIGINT,status VARCHAR(32));
                CREATE TABLE trade_payment(id BIGINT PRIMARY KEY,order_id BIGINT,status VARCHAR(32));
                CREATE TABLE trade_order_item(id BIGINT PRIMARY KEY,order_id BIGINT,sub_order_id BIGINT,quantity INT,
                    aftersale_qty INT,payable_amount DECIMAL(18,2));
                CREATE TABLE trade_refund(id BIGINT PRIMARY KEY,refund_no VARCHAR(64),payment_id BIGINT,order_id BIGINT,
                    order_item_id BIGINT,aftersale_id VARCHAR(64) UNIQUE,quantity INT,amount DECIMAL(18,2),
                    status VARCHAR(32),channel_refund_no VARCHAR(96),created_at TIMESTAMP,updated_at TIMESTAMP,succeeded_at TIMESTAMP);
                CREATE TABLE trade_invoice_claim(application_no VARCHAR(64) PRIMARY KEY,sub_order_id BIGINT UNIQUE,
                    order_no VARCHAR(64),sub_order_no VARCHAR(64),buyer_id BIGINT,merchant_id BIGINT,
                    amount DECIMAL(18,2),created_at TIMESTAMP);
                CREATE TABLE event_outbox(id BIGINT PRIMARY KEY,event_id VARCHAR(64),aggregate_type VARCHAR(64),
                    aggregate_id VARCHAR(64),event_type VARCHAR(128),payload_json CLOB,status VARCHAR(32),created_at TIMESTAMP);
                INSERT INTO trade_order VALUES(1,'GM1',4,'PAID',101);
                INSERT INTO trade_sub_order VALUES(11,1,'GM1-S01',50,'PAID'),(12,1,'GM1-S02',50,'PAID');
                INSERT INTO trade_payment VALUES(101,1,'SUCCESS'),(102,1,'LATE_RETURNED'),(103,9,'SUCCESS');
                INSERT INTO trade_order_item VALUES(111,1,11,2,0,60.55),(112,1,11,1,0,39.45),(121,1,12,2,0,50.00);
                """);
    }

    @Test
    void internalLookupReturnsAllStatesAndTypedErrors() throws Exception {
        var api = MockMvcBuilders.standaloneSetup(new TradeOrderSupportController(orders, KEY))
                .setControllerAdvice(new ServiceErrorHandler()).build();
        for (String state : new String[]{"PENDING_PAYMENT", "RESERVING", "RESERVATION_RETRY", "CANCELLED",
                "PAID", "PARTIAL_SHIPPED", "SHIPPED", "COMPLETED"}) {
            jdbc.update("UPDATE trade_order SET status=? WHERE id=1", state);
            jdbc.update("UPDATE trade_sub_order SET status=? WHERE order_id=1", state);
            api.perform(get(ORDER_PATH + "/GM1/support").param("buyerId", "4").header("X-Internal-Key", KEY))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.orderNo").value("GM1"))
                    .andExpect(jsonPath("$.data.buyerId").value(4)).andExpect(jsonPath("$.data.status").value(state))
                    .andExpect(jsonPath("$.data.subOrders.length()").value(2))
                    .andExpect(jsonPath("$.data.subOrders[0].subOrderNo").value("GM1-S01"))
                    .andExpect(jsonPath("$.data.subOrders[1].merchantId").value(50))
                    .andExpect(jsonPath("$.data.subOrders[1].status").value(state));
        }
        api.perform(get(ORDER_PATH + "/ABSENT/support").param("buyerId", "4").header("X-Internal-Key", KEY))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TR40404"));
        api.perform(get(ORDER_PATH + "/GM1/support").param("buyerId", "5").header("X-Internal-Key", KEY))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TR40940"));
        api.perform(get(ORDER_PATH + "/GM1/support").param("buyerId", "4"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AU40304"));
        api.perform(get(ORDER_PATH + "/GM1/invoice-eligibility").param("buyerId", "4").header("X-Internal-Key", "wrong"))
                .andExpect(status().isForbidden());
        api.perform(get(ORDER_PATH + "/GM1/invoice-eligibility").param("buyerId", "4").header("X-Internal-Key", KEY))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].eligibleAmount").value("100.00"));
        String body = mapper.writeValueAsString(request("INV1", "GM1-S01"));
        api.perform(post(CLAIM_PATH).contentType(APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        api.perform(post(CLAIM_PATH).header("X-Internal-Key", KEY).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.applicationNo").value("INV1"))
                .andExpect(jsonPath("$.data.amount").value("100.00"));
    }

    @Test
    void eligibilityUsesRecordedPaymentAndOnlySuccessfulLineRefunds() {
        refunds.refund("GM1", 111, "AS1", 1, new BigDecimal("12.34"));
        refunds.settle("AS1");
        refunds.refund("GM1", 121, "AS2", 1, REFUND_AMOUNT);
        assertThat(orders.invoiceEligibility("GM1", 4)).containsExactly(
                new TradeOrderSupportService.InvoiceEligibility("GM1", "GM1-S01", 50, "CNY", "87.66", true, null),
                new TradeOrderSupportService.InvoiceEligibility("GM1", "GM1-S02", 50, "CNY", "50.00", false, "REFUND_PROCESSING"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_outbox", Integer.class)).isZero();
        jdbc.update("UPDATE trade_refund SET amount=120 WHERE aftersale_id='AS1'");
        assertThat(orders.invoiceEligibility("GM1", 4).getFirst().eligibleAmount()).isEqualTo("0.00");
        jdbc.update("UPDATE trade_order SET paid_payment_id=NULL WHERE id=1");
        assertThat(orders.invoiceEligibility("GM1", 4)).allMatch(row -> "NOT_PAID".equals(row.reason()));
        for (long excludedPayment : new long[]{102, 103}) {
            jdbc.update("UPDATE trade_order SET paid_payment_id=? WHERE id=1", excludedPayment);
            assertThat(orders.invoiceEligibility("GM1", 4)).allMatch(row -> "NOT_PAID".equals(row.reason()));
        }
        jdbc.update("UPDATE trade_order SET paid_payment_id=101 WHERE id=1");
        jdbc.update("UPDATE trade_sub_order SET status='PENDING_PAYMENT' WHERE id=11");
        assertThat(orders.invoiceEligibility("GM1", 4).getFirst().reason()).isEqualTo("NOT_PAID");
        jdbc.update("UPDATE trade_order SET status='CANCELLED' WHERE id=1");
        assertThat(orders.invoiceEligibility("GM1", 4)).allMatch(row -> "CANCELLED".equals(row.reason()));
    }

    @Test
    void invoiceClaimWaitsForTheRefundRowFenceAndSeesTheCommittedRefund() throws Exception {
        var refundWritten = new CountDownLatch(1);
        var commitRefund = new CountDownLatch(1);
        doAnswer(call -> {
            refundWritten.countDown();
            assertThat(commitRefund.await(8, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(tasks).enqueue("REFUND", "AS1");
        var claim = request("INV1", "GM1-S01");
        try (var workers = Executors.newFixedThreadPool(2)) {
            var refund = workers.submit(() -> refunds.refund("GM1", 111, "AS1", 1, REFUND_AMOUNT));
            try {
                assertThat(refundWritten.await(5, TimeUnit.SECONDS)).isTrue();
                var pendingClaim = workers.submit(() -> orders.claim(claim));
                await().atMost(Duration.ofSeconds(4)).until(() -> jdbc.queryForObject("""
                        SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL
                        """, Integer.class) == 1);
                assertThat(pendingClaim.isDone()).isFalse();
                commitRefund.countDown();
                assertThat(refund.get(5, TimeUnit.SECONDS)).containsEntry("status", "PROCESSING");
                assertThatThrownBy(() -> pendingClaim.get(5, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                        .cause().isInstanceOfSatisfying(BusinessException.class, error -> {
                            assertThat(error.code()).isEqualTo("TR40943");
                            assertThat(error.getMessage()).contains("REFUND_PROCESSING");
                        });
            } finally {
                commitRefund.countDown();
            }
        }
        assertThat(refunds.settle("AS1")).isTrue();
        assertThat(orders.claim(claim).amount()).isEqualTo("74.50");
    }

    @Test
    void claimReplaysOriginalAmountAndRefundAdjustmentCommitsOnce() throws Exception {
        var request = request("INV1", "GM1-S01");
        var original = orders.claim(request);
        assertThat(original.amount()).isEqualTo("100.00");
        assertThatThrownBy(() -> orders.claim(request("INV2", "GM1-S01"))).isInstanceOf(BusinessException.class)
                .hasMessageContaining("ALREADY_CLAIMED");
        assertThatThrownBy(() -> orders.claim(request("INV1", "GM1-S02"))).isInstanceOf(BusinessException.class);
        assertThat(orders.claim(request("INV2", "GM1-S02")).amount()).isEqualTo("50.00");

        String refundNo = (String) refunds.refund("GM1", 111, "AS1", 1, REFUND_AMOUNT).get("refundNo");
        jdbc.execute("ALTER TABLE event_outbox ADD CONSTRAINT reject_events CHECK (event_type <> 'trade.invoice.adjustment-required.v1')");
        assertThatThrownBy(() -> refunds.settle("AS1")).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM trade_refund WHERE refund_no=?", String.class, refundNo))
                .isEqualTo("PROCESSING");
        jdbc.execute("ALTER TABLE event_outbox DROP CONSTRAINT reject_events");
        assertThat(refunds.settle("AS1")).isTrue();
        assertThat(refunds.settle("AS1")).isTrue();
        assertThat(orders.claim(request)).isEqualTo(original);

        var event = mapper.readTree(jdbc.queryForObject("SELECT payload_json FROM event_outbox", String.class));
        assertThat(event.path("eventType").asText()).isEqualTo("trade.invoice.adjustment-required.v1");
        assertThat(event.path("aggregateId").asText()).isEqualTo("INV1");
        assertThat(event.path("payload")).isEqualTo(mapper.readTree("""
                {"applicationNo":"INV1","subOrderNo":"GM1-S01","refundNo":"%s","refundAmount":"25.50",
                "remainingAmount":"74.50","currency":"CNY"}
                """.formatted(refundNo)));
    }

    private static TradeOrderSupportService.InvoiceClaimRequest request(String applicationNo, String subOrderNo) {
        return new TradeOrderSupportService.InvoiceClaimRequest(applicationNo, "GM1", subOrderNo, 4);
    }

    @SuppressWarnings("unchecked")
    private static <T> T transactional(T target, DataSourceTransactionManager manager) {
        var proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource(false)));
        return (T) proxy.getProxy();
    }
}
