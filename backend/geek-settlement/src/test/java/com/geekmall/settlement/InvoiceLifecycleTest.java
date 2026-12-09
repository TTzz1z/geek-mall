package com.geekmall.settlement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class InvoiceLifecycleTest {
    private static final String TRADE = "http://trade/api/v1/internal/trade";
    private static final String KEY = "trade-internal-key";
    private static final long BUYER = 17;
    private static final String ORDER = "GM1";
    private static final String SUBORDER = "GM1-S01";
    private static final InvoiceController.Apply APPLICATION = new InvoiceController.Apply(ORDER, SUBORDER, 11L, null);
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private InvoiceService invoices;
    private InvoiceAdjustments adjustments;
    private MockRestServiceServer server;

    @BeforeEach
    void setup() throws Exception {
        jdbc = SettlementTestDatabase.create();
        SettlementTestDatabase.invoices(jdbc);
        var builder = RestClient.builder().baseUrl("http://trade");
        server = MockRestServiceServer.bindTo(builder).build();
        var manager = new DataSourceTransactionManager(jdbc.getDataSource());
        tx = new TransactionTemplate(manager);
        adjustments = new InvoiceAdjustments(jdbc, mapper);
        invoices = new InvoiceService(jdbc, mapper, new TradeInvoiceClient(builder.build(), KEY), manager, adjustments);
        jdbc.update("""
                INSERT INTO invoice_title(id,user_id,title_type,title,tax_no,status,created_at)
                VALUES (11,17,'COMPANY','Original title','TAX','ACTIVE',CURRENT_TIMESTAMP),
                       (12,18,'PERSONAL','Foreign title',NULL,'ACTIVE',CURRENT_TIMESTAMP),
                       (13,17,'PERSONAL','Inactive title',NULL,'DISABLED',CURRENT_TIMESTAMP)
                """);
    }

    @Test
    void durableRequestSurvivesTimeoutAndDeferredRefundThenVoidsWithoutRegression() throws Exception {
        eligible("100.00", false);
        var applicationNo = new AtomicReference<String>();
        server.expect(requestTo(TRADE + "/invoice-claims"))
                .andExpect(method(HttpMethod.POST)).andExpect(header("X-Internal-Key", KEY))
                .andExpect(request -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    var staged = invoices.mine(BUYER).getFirst();
                    assertThat(staged.status()).isEqualTo("REQUESTED");
                    applicationNo.set(staged.applicationNo());
                    assertThat(jdbc.queryForObject("SELECT title_snapshot FROM invoice_application", String.class))
                            .contains("Original title", "TAX");
                })
                .andRespond(withException(new SocketTimeoutException("response lost")));

        assertCode("ST50311", () -> invoices.apply(BUYER, "attempt", APPLICATION));
        String no = applicationNo.get();
        adjust(no, SUBORDER, "R1", "25.50", "74.50");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM invoice_adjustment WHERE applied_at IS NULL", Long.class)).isEqualTo(1);
        assertThat(invoices.mine(BUYER).getFirst().status()).isEqualTo("REQUESTED");
        jdbc.update("UPDATE invoice_title SET status='DISABLED',title='Edited' WHERE id=11");

        server.verify();
        server.reset();
        claim(no, "100.00");
        var issued = invoices.apply(BUYER, "attempt", APPLICATION);
        assertThat(issued.applicationNo()).isEqualTo(no);
        assertThat(issued.status()).isEqualTo("ADJUSTED");
        assertThat(issued.amount()).isEqualByComparingTo("100.00");
        assertThat(issued.remainingAmount()).isEqualByComparingTo("74.50");
        assertThat(issued.provider()).isEqualTo("SIMULATED");
        assertThat(issued.legacy()).isFalse();
        assertThat(invoices.apply(BUYER, "attempt", APPLICATION)).isEqualTo(issued);
        assertCode("ST40912", () -> invoices.apply(BUYER, "attempt", new InvoiceController.Apply(ORDER, SUBORDER, 13L, null)));
        assertThat(jdbc.queryForObject("SELECT title_snapshot FROM invoice_application", String.class)).contains("Original title");

        adjust(no, SUBORDER, "R1", "25.50", "74.50");
        adjust(no, SUBORDER, "R2", "74.50", "0.00");
        adjust(no, SUBORDER, "R3", "10.00", "64.50");
        var current = invoices.mine(BUYER).getFirst();
        assertThat(current.status()).isEqualTo("VOIDED");
        assertThat(current.remainingAmount()).isEqualByComparingTo("0.00");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM invoice_adjustment WHERE applied_at IS NOT NULL", Long.class))
                .isEqualTo(3);
        assertThat(invoices.mine(18)).isEmpty();
        server.verify();
    }

    @Test
    void definiteClaimRejectionReleasesFenceAndRetainsIdempotentFailure() {
        eligible("100.00", false);
        server.expect(requestTo(TRADE + "/invoice-claims")).andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":\"TR40945\",\"message\":\"Refund pending\"}"));
        assertCode("ST40911", () -> invoices.apply(BUYER, "first", APPLICATION));
        assertThat(invoices.mine(BUYER).getFirst().status()).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT fenced_sub_order_no FROM invoice_application", String.class)).isNull();
        assertCode("ST40911", () -> invoices.apply(BUYER, "first", APPLICATION));
        server.verify();
        server.reset();

        eligible("74.50", false);
        claim(null, "74.50");
        var retried = invoices.apply(BUYER, "second", APPLICATION);
        assertThat(retried.status()).isEqualTo("ISSUED");
        assertThat(retried.amount()).isEqualByComparingTo("74.50");
        assertThat(invoices.queue(1, 1).total()).isEqualTo(2);
        server.verify();
    }

    @Test
    void perSuborderFenceDoesNotFenceSameMerchantOtherSuborder() {
        eligible("100.00", true);
        claim(null, "100.00");
        assertThat(invoices.apply(BUYER, "first", APPLICATION).status()).isEqualTo("ISSUED");
        server.verify();
        server.reset();

        eligible("100.00", true);
        assertCode("ST40912", () -> invoices.apply(BUYER, "duplicate", APPLICATION));
        server.verify();
        server.reset();

        eligible("100.00", true);
        claim(null, "30.00");
        var second = invoices.apply(BUYER, "second", new InvoiceController.Apply(ORDER, "GM1-S02", 11L, null));
        assertThat(second.subOrderNo()).isEqualTo("GM1-S02");
        assertThat(second.merchantId()).isEqualTo(2001);
        assertThat(invoices.mine(BUYER)).hasSize(2);
        server.verify();
    }

    @Test
    void activeBuyerTitleLegacySingleSuborderAndExactAmountAreRequired() {
        eligible("100.00", false);
        assertCode("ST40412", () -> invoices.apply(BUYER, "foreign", new InvoiceController.Apply(ORDER, SUBORDER, 12L, null)));
        server.verify();
        server.reset();

        eligible("100.00", false);
        assertCode("ST40412", () -> invoices.apply(BUYER, "inactive", new InvoiceController.Apply(ORDER, SUBORDER, 13L, null)));
        server.verify();
        server.reset();

        eligible("100.00", true);
        assertCode("ST40912", () -> invoices.apply(BUYER, "multi", new InvoiceController.Apply(ORDER, null, 11L, null)));
        server.verify();
        server.reset();

        eligible("100.00", false);
        assertCode("ST40912", () -> invoices.apply(BUYER, "amount",
                new InvoiceController.Apply(ORDER, null, 11L, new BigDecimal("99.99"))));
        assertThat(invoices.mine(BUYER)).isEmpty();
        server.verify();
        server.reset();

        eligible("100.00", false);
        claim(null, "100.00");
        var legacyClient = invoices.apply(BUYER, "legacy-client",
                new InvoiceController.Apply(ORDER, null, 11L, new BigDecimal("100")));
        assertThat(legacyClient.status()).isEqualTo("ISSUED");
        assertThat(legacyClient.subOrderNo()).isEqualTo(SUBORDER);
        assertThat(legacyClient.legacy()).isFalse();
        server.verify();
    }

    @Test
    void legacyHistoryIsReadableAndHoldsOwnedOrderForReview() {
        jdbc.update("""
                INSERT INTO invoice_application(id,application_no,user_id,order_no,title_id,amount,status,created_at,updated_at)
                VALUES(1,'LEGACY',17,'GM1',11,100,'ISSUED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        assertThat(invoices.mine(BUYER)).singleElement().satisfies(row -> {
            assertThat(row.legacy()).isTrue();
            assertThat(row.provider()).isEqualTo("SIMULATED");
            assertThat(row.subOrderNo()).isNull();
        });

        eligible("100.00", false);
        assertThat(invoices.eligibility(BUYER, ORDER)).singleElement().satisfies(row -> {
            assertThat(row.eligible()).isFalse();
            assertThat(row.reason()).isEqualTo("LEGACY_REVIEW_REQUIRED");
        });
        server.verify();
        server.reset();

        eligible("100.00", true);
        assertCode("ST40912", () -> invoices.apply(BUYER, "legacy-hold", APPLICATION));
        assertThat(invoices.mine(BUYER)).hasSize(1);
        var controller = new InvoiceController(invoices);
        var denied = new AuthPrincipal(18, "ops", "BACKOFFICE", null, null, Set.of("OPS"), Set.of());
        var ops = new AuthPrincipal(18, "ops", "BACKOFFICE", null, null, Set.of("OPS"), Set.of("invoice:read:any"));
        var request = new MockHttpServletRequest();
        assertCode("ST40311", () -> controller.adminInvoices(1, 1, denied, request));
        assertThat(controller.adminInvoices(1, 1, ops, request).data().total()).isEqualTo(1);
        server.verify();
    }

    private void eligible(String amount, boolean two) {
        var first = eligibleRow(SUBORDER, amount);
        var rows = two ? List.of(first, eligibleRow("GM1-S02", "30.00")) : List.of(first);
        server.expect(requestTo(TRADE + "/orders/GM1/invoice-eligibility?buyerId=17"))
                .andExpect(method(HttpMethod.GET)).andExpect(header("X-Internal-Key", KEY))
                .andRespond(withSuccess(json(Map.of("code", "0", "data", rows)), MediaType.APPLICATION_JSON));
    }

    private void claim(String expectedApplicationNo, String amount) {
        server.expect(requestTo(TRADE + "/invoice-claims"))
                .andExpect(method(HttpMethod.POST)).andExpect(header("X-Internal-Key", KEY))
                .andRespond(request -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    var body = mapper.readTree(((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsBytes());
                    String applicationNo = body.path("applicationNo").asText();
                    if (expectedApplicationNo != null) assertThat(applicationNo).isEqualTo(expectedApplicationNo);
                    assertThat(body.path("buyerId").asLong()).isEqualTo(BUYER);
                    return withSuccess(json(Map.of("code", "0", "data", Map.of("applicationNo", applicationNo,
                            "orderNo", ORDER, "subOrderNo", body.path("subOrderNo").asText(), "merchantId", 2001,
                            "amount", amount, "currency", "CNY"))), MediaType.APPLICATION_JSON).createResponse(request);
                });
    }

    private void adjust(String applicationNo, String suborder, String refundNo, String amount, String remaining) {
        String message = json(Map.of("eventId", "event-" + refundNo, "eventType", SettlementEvents.ADJUSTMENT,
                "occurredAt", "2026-07-17T12:00:00Z", "payload", Map.of("applicationNo", applicationNo, "subOrderNo", suborder,
                        "refundNo", refundNo, "refundAmount", amount, "remainingAmount", remaining, "currency", "CNY")));
        tx.executeWithoutResult(s -> adjustments.consume(message));
    }

    private static Map<String, Object> eligibleRow(String suborder, String amount) {
        var row = new LinkedHashMap<String, Object>();
        row.put("orderNo", ORDER);
        row.put("subOrderNo", suborder);
        row.put("merchantId", 2001);
        row.put("currency", "CNY");
        row.put("eligibleAmount", amount);
        row.put("eligible", true);
        row.put("reason", null);
        return row;
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertCode(String code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .extracting(exception -> ((BusinessException) exception).code()).isEqualTo(code);
    }
}
