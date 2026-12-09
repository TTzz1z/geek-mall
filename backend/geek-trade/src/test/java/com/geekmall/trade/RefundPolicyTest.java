package com.geekmall.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class RefundPolicyTest {
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private SettlementClient settlement;
    private RefundService service;

    @BeforeEach
    void setUp() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:refund_policy_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        jdbc.execute("""
                CREATE TABLE trade_order(
                    id BIGINT PRIMARY KEY,
                    order_no VARCHAR(64),
                    status VARCHAR(32),
                    paid_payment_id BIGINT
                );
                CREATE TABLE trade_sub_order(id BIGINT PRIMARY KEY);
                CREATE TABLE trade_invoice_claim(application_no VARCHAR(64),sub_order_id BIGINT,sub_order_no VARCHAR(64));
                CREATE TABLE trade_order_item(
                    id BIGINT PRIMARY KEY,
                    order_id BIGINT,
                    sub_order_id BIGINT,
                    quantity INT,
                    aftersale_qty INT,
                    payable_amount DECIMAL(18,2)
                );
                CREATE TABLE trade_refund(
                    id BIGINT PRIMARY KEY,
                    refund_no VARCHAR(64),
                    payment_id BIGINT,
                    order_id BIGINT,
                    order_item_id BIGINT,
                    aftersale_id VARCHAR(64) UNIQUE,
                    quantity INT,
                    amount DECIMAL(18,2),
                    status VARCHAR(32),
                    channel_refund_no VARCHAR(96),
                    created_at TIMESTAMP,
                    updated_at TIMESTAMP,
                    succeeded_at TIMESTAMP
                );
                CREATE TABLE trade_compensation_task(
                    id BIGINT PRIMARY KEY,
                    task_type VARCHAR(64),
                    business_no VARCHAR(64),
                    payload_json VARCHAR(100),
                    status VARCHAR(32),
                    next_retry_at TIMESTAMP,
                    last_error VARCHAR(500),
                    created_at TIMESTAMP,
                    updated_at TIMESTAMP,
                    UNIQUE(task_type, business_no)
                );
                """);
        jdbc.update("INSERT INTO trade_order VALUES(1,'GM-RP-1','COMPLETED',99)");
        jdbc.update("INSERT INTO trade_sub_order VALUES(11)");
        jdbc.update("INSERT INTO trade_order_item VALUES(10,1,11,3,0,100.00)");
        settlement = mock(SettlementClient.class);
        var invoices = new TradeOrderSupportService(jdbc, new TradeEventStore(jdbc, new ObjectMapper()));
        service = new RefundService(jdbc, settlement, new TradeTasks(jdbc, 120), invoices, manager);
    }

    @Test
    void roundingProbeThreeSequentialDefaultRefundsSumToExactPayableCents() {
        Map<String, Object> r1 = tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-RP-1", 1, null));
        Map<String, Object> r2 = tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-RP-2", 1, null));
        Map<String, Object> r3 = tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-RP-3", 1, null));

        BigDecimal a1 = (BigDecimal) r1.get("amount");
        BigDecimal a2 = (BigDecimal) r2.get("amount");
        BigDecimal a3 = (BigDecimal) r3.get("amount");
        assertThat(a1).isEqualByComparingTo("33.33");
        assertThat(a2).isEqualByComparingTo("33.33");
        assertThat(a3).isEqualByComparingTo("33.34");
        assertThat(a1.add(a2).add(a3)).isEqualByComparingTo("100.00");
        assertThat(jdbc.queryForObject("SELECT aftersale_qty FROM trade_order_item WHERE id=10", Integer.class)).isEqualTo(3);

        // Settle all 3 and verify idempotent replay on settlement calls
        assertThat(service.settle("AS-RP-1")).isTrue();
        assertThat(service.settle("AS-RP-1")).isTrue();
        assertThat(service.settle("AS-RP-2")).isTrue();
        assertThat(service.settle("AS-RP-3")).isTrue();
        verify(settlement, times(1)).refund((String) r1.get("refundNo"), 10L, new BigDecimal("33.33"));
        verify(settlement, times(1)).refund((String) r2.get("refundNo"), 10L, new BigDecimal("33.33"));
        verify(settlement, times(1)).refund((String) r3.get("refundNo"), 10L, new BigDecimal("33.34"));
    }

    @Test
    void cumulativeRefundQuantityMustNotExceedPurchasedQuantity() {
        tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-QTY-1", 2, null));
        assertThatThrownBy(() -> tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-QTY-2", 2, null)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("TR40020");

        Map<String, Object> last = tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-QTY-3", 1, null));
        assertThat((BigDecimal) last.get("amount")).isEqualByComparingTo("33.34");
    }

    @Test
    void explicitApprovedAmountValidatesPositiveBoundsAndRejectedRefundsDoNotConsumeQuota() {
        // Zero and negative explicit approvedAmount must be rejected
        assertThatThrownBy(() -> tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-ZERO", 1, BigDecimal.ZERO)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("TR40020");
        assertThatThrownBy(() -> tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-NEG", 1, new BigDecimal("-1.00"))))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("TR40020");

        // Pre-existing REJECTED/FAILED refunds must not consume qty or amount
        jdbc.update("""
                INSERT INTO trade_refund(id,refund_no,payment_id,order_id,order_item_id,aftersale_id,quantity,amount,status,created_at,updated_at)
                VALUES(501,'RF-REJ',99,1,10,'AS-OLD-REJ',2,80.00,'REJECTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
                      (502,'RF-FAIL',99,1,10,'AS-OLD-FAIL',1,20.00,'FAILED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        jdbc.update("UPDATE trade_order_item SET aftersale_qty=3 WHERE id=10");

        Map<String, Object> first = tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-EXP-1", 1, new BigDecimal("60.00")));
        assertThat((BigDecimal) first.get("amount")).isEqualByComparingTo("60.00");

        // Exceeding remaining payable (100 - 60 = 40) must fail
        assertThatThrownBy(() -> tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-EXP-2", 1, new BigDecimal("40.01"))))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("TR40922");

        // Remaining 2 units split remaining 40.00 cleanly
        Map<String, Object> second = tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-EXP-3", 1, null));
        Map<String, Object> third = tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-EXP-4", 1, null));
        assertThat((BigDecimal) second.get("amount")).isEqualByComparingTo("20.00");
        assertThat((BigDecimal) third.get("amount")).isEqualByComparingTo("20.00");

        // Idempotent replay with same aftersaleId returns same refundNo/amount
        Map<String, Object> replay = tx.execute(s -> service.refund("GM-RP-1", 10L, "AS-EXP-1", 1, new BigDecimal("60.00")));
        assertThat(replay)
                .containsEntry("refundNo", first.get("refundNo"))
                .containsEntry("idempotentReplay", true);
        assertThat((BigDecimal) replay.get("amount")).isEqualByComparingTo("60.00");
    }

    @Test
    void refundControllerExposesAmountAndStatusAndRejectedRowDoesNotSettle() {
        RefundController controller = new RefundController(service, "internal-secret");
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("requestId", "req-refund-1");

        Map<String, Object> created = tx.execute(s ->
                controller.create("internal-secret",
                        new RefundController.Request("GM-RP-1", 10L, "AS-CTRL-1", 1, null), req).data());
        assertThat(created)
                .containsEntry("status", "PROCESSING")
                .containsEntry("orderItemId", 10L)
                .containsEntry("quantity", 1)
                .containsEntry("idempotentReplay", false);
        assertThat((BigDecimal) created.get("amount")).isEqualByComparingTo("33.33");

        jdbc.update("""
                INSERT INTO trade_refund(id,refund_no,payment_id,order_id,order_item_id,aftersale_id,quantity,amount,status,created_at,updated_at)
                VALUES(601,'RF-CTRL-REJ',99,1,10,'AS-CTRL-REJ',1,33.33,'REJECTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        assertThat(service.settle("AS-CTRL-REJ")).isFalse();
    }
}
