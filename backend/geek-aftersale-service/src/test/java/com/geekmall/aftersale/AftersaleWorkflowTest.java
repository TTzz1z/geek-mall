package com.geekmall.aftersale;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.TenantContext;
import com.geekmall.common.web.ServiceErrorHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.geekmall.aftersale.AftersaleInventoryClient.Operation.*;
import static com.geekmall.aftersale.AftersaleInventoryClient.Result.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AftersaleWorkflowTest {
    private static final String KEY = "test-internal-key";
    private static final AuthPrincipal BUYER = new AuthPrincipal(10, "buyer", "USER", null, null, Set.of("USER"), Set.of());
    private static final AuthPrincipal MERCHANT = new AuthPrincipal(11, "merchant", "BACKOFFICE", 20L, null, Set.of("MERCHANT"), Set.of());
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final ArrayList<AftersaleInventoryClient.Operation> commands = new ArrayList<>();
    private final ArrayList<AftersaleInventoryClient.Scope> scopes = new ArrayList<>();
    private AftersaleInventoryClient.Result reserveResult = APPLIED;
    private JdbcTemplate jdbc;
    private AftersaleWorkflowJob job;
    private MockMvc mvc;
    private AuthPrincipal principal = BUYER;

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:workflow-" + UUID.randomUUID() +
                ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__aftersale.sql"),
                new ClassPathResource("db/migration/V4__round2_exchange_repair_workflow.sql")).execute(source);
        jdbc.execute("CREATE TABLE aftersale_order_item_lock(order_item_id BIGINT PRIMARY KEY)");
        jdbc.execute("ALTER TABLE aftersale_order ADD COLUMN estimated_amount DECIMAL(18,2) NULL");
        jdbc.execute("ALTER TABLE aftersale_order ADD COLUMN approve_reason VARCHAR(500) NULL");
        jdbc.execute("ALTER TABLE aftersale_order ADD COLUMN actual_refund_amount DECIMAL(18,2) NULL");

        var manager = new DataSourceTransactionManager(source);
        var workflow = new AftersaleWorkflow(jdbc, mapper);
        var trade = new TradeOrderClient("http://127.0.0.1", KEY) {
            @Override
            Map<String, Object> requireOwnedPaidItem(long userId, String no, long item, long merchant, int qty) {
                return Map.of("quantity", 2, "skuId", 91L, "subOrderNo", "SUB-1", "status", "SHIPPED",
                        "title", "Product", "payableAmount", new BigDecimal("10.00"));
            }
        };
        var inventory = new AftersaleInventoryClient("http://127.0.0.1", KEY) {
            @Override
            Allocation originalAllocation(String authorization, String orderNo, long merchantId, long itemId,
                                          long skuId, int qty, String fulfillmentNo) {
                assertThat(authorization).isEqualTo("Bearer buyer-token");
                assertThat(merchantId).isEqualTo(20);
                assertThat(skuId).isEqualTo(91);
                return new Allocation(fulfillmentNo, "F2".equals(fulfillmentNo) ? 52 : 51, 1);
            }

            @Override
            Result execute(Operation operation, String no, Scope scope) {
                commands.add(operation);
                scopes.add(scope);
                return operation == RESERVE ? reserveResult : APPLIED;
            }
        };
        job = new AftersaleWorkflowJob(jdbc, manager, workflow, inventory);
        var controller = new AftersaleController(jdbc, mapper, trade, manager, workflow, inventory);
        mvc = MockMvcBuilders.standaloneSetup(controller, new AftersaleInternalController(controller, KEY))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .setControllerAdvice(new ServiceErrorHandler())
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    public boolean supportsParameter(MethodParameter parameter) {
                        return parameter.hasParameterAnnotation(AuthenticationPrincipal.class);
                    }

                    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container,
                                                  NativeWebRequest request, WebDataBinderFactory factory) {
                        return principal;
                    }
                }).build();
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void exchangeUsesIndependentAllocationsAndCompletesOnlyAfterDeductAndBuyerAcknowledgement() throws Exception {
        String number = apply("EXCHANGE", "F1");
        String otherAllocation = apply("EXCHANGE", "F2");
        assertThat(otherAllocation).isNotEqualTo(number);
        approve(number, "AWAITING_RETURN");
        assertThat(jdbc.queryForObject("SELECT original_warehouse_id FROM aftersale_order WHERE aftersale_no=?", Long.class, number))
                .isEqualTo(51);
        principal = MERCHANT;
        mvc.perform(post("/api/v1/merchant/aftersales/{no}/complete", number)).andExpect(status().isConflict());
        receive(number, "F1", 20).andExpect(status().isConflict());

        returnInTransit(number);
        receive(number, "F1", 21).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AS40311"));
        receive(number, "F2", 20).andExpect(status().isForbidden());
        receive(number, "F1", 20).andExpect(status().isOk()).andExpect(jsonPath("$.data.workflowStage").value("RECEIVED"));
        receive(number, "F1", 20).andExpect(status().isOk());

        TenantContext.setMerchantId(21L);
        action(number, "inspect", "{\"action\":\"INSPECT_ACCEPT\"}").andExpect(status().isNotFound());
        TenantContext.setMerchantId(20L);
        verifyActionReplay(number, "inspect", "{\"action\":\"INSPECT_ACCEPT\"}", "REPLACEMENT_PENDING");
        action(number, "inspect", "{\"action\":\"INSPECT_REJECT\",\"reason\":\"changed\"}").andExpect(status().isConflict());
        job.runInventory();
        assertThat(stage(number)).isEqualTo("REPLACEMENT_READY");

        verifyActionReplay(number, "ship", shipping(), "REPLACEMENT_READY");
        assertThat(commands).containsExactly(RESERVE);
        principal = BUYER;
        mvc.perform(post("/api/v1/aftersales/{no}/confirm-receipt", number).header("X-Idempotency-Key", "confirm"))
                .andExpect(status().isConflict());
        job.runInventory();
        job.runInventory();
        assertThat(commands).containsExactly(RESERVE, DEDUCT);
        assertThat(scopes).containsOnly(new AftersaleInventoryClient.Scope("F1", 30, 20, 51, 91, 1));
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/v1/aftersales/{no}/confirm-receipt", number).header("X-Idempotency-Key", "confirm"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.workflowStage").value("COMPLETED"));
        }
        assertThat(jdbc.queryForObject("SELECT status FROM aftersale_order WHERE aftersale_no=?", String.class, number))
                .isEqualTo("COMPLETED");
        assertThat(stage(otherAllocation)).isNull();
    }

    @Test
    void stockMissRetriesAtMostOncePerMinuteThenReleasesAndShipsOriginal() throws Exception {
        String no = apply("EXCHANGE", "F1");
        approve(no, "AWAITING_RETURN");
        returnInTransit(no);
        receive(no, "F1", 20).andExpect(status().isOk());
        action(no, "inspect", "{\"action\":\"INSPECT_ACCEPT\"}").andExpect(status().isOk());
        reserveResult = STOCK_MISS;

        var command = new AftersaleWorkflowJob.Command(caseId(no), RESERVE);
        Instant start = Instant.now();
        job.process(command, start);
        job.process(command, start.plusSeconds(59));
        assertThat(commands).containsExactly(RESERVE);
        assertThat(stage(no)).isEqualTo("REPLACEMENT_PENDING");
        job.process(command, start.plusSeconds(61));
        assertThat(commands).containsExactly(RESERVE, RESERVE);
        Instant expired = start.plus(49, ChronoUnit.HOURS);
        job.process(command, expired);
        assertThat(stage(no)).isEqualTo("RETURN_ORIGINAL_READY");
        job.process(new AftersaleWorkflowJob.Command(caseId(no), RELEASE), expired.plusSeconds(1));
        action(no, "ship", shipping()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outboundOutcome").value("RETURNED_UNRESOLVED"));
        assertThat(commands).containsExactly(RESERVE, RESERVE, RELEASE);
        assertThat(jdbc.queryForObject("SELECT actual_refund_amount FROM aftersale_order WHERE aftersale_no=?",
                BigDecimal.class, no)).isNull();
    }

    @Test
    void repairClosesSevenDaysAfterRecordedDeliveryAndLegacyRepairCanStillComplete() throws Exception {
        String no = apply("REPAIR", "F1");
        approve(no, "AWAITING_RETURN");
        returnInTransit(no);
        receive(no, "F1", 20).andExpect(status().isOk());
        action(no, "inspect", "{\"action\":\"INSPECT_ACCEPT\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workflowStage").value("REPAIR_IN_PROGRESS"));
        action(no, "repair", "{\"action\":\"REPAIR_SUCCEEDED\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workflowStage").value("REPAIR_READY"));
        action(no, "ship", shipping()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outboundOutcome").value("REPAIRED"));

        Instant shipped = jdbc.queryForObject("SELECT outbound_shipped_at FROM aftersale_order WHERE aftersale_no=?",
                Timestamp.class, no).toInstant();
        job.autoClose(shipped.plus(30, ChronoUnit.DAYS));
        assertThat(stage(no)).isEqualTo("OUTBOUND_SHIPPED");
        String body = mapper.writeValueAsString(Map.of("merchantId", 20, "carrierCode", "SF", "trackingNo", "TRACK",
                "deliveredAt", shipped.toString()));
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/v1/internal/aftersales/{no}/outbound-delivered", no)
                    .header("X-Internal-Key", KEY).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk());
        }
        job.autoClose(shipped.plus(7, ChronoUnit.DAYS).minusSeconds(1));
        assertThat(stage(no)).isEqualTo("OUTBOUND_SHIPPED");
        job.autoClose(shipped.plus(7, ChronoUnit.DAYS));
        assertThat(stage(no)).isEqualTo("COMPLETED");
        assertThat(commands).isEmpty();

        seed(8001, "LEGACY", 10, "REPAIR", "REPAIRING", "LEGACY_PENDING");
        mvc.perform(post("/api/v1/merchant/aftersales/LEGACY/complete"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.workflowStage").value("COMPLETED"));
    }

    @Test
    void rejectedIntakeAndUnrepairableItemReturnOriginalWithReasons() throws Exception {
        String rejected = apply("EXCHANGE", "F1");
        String unrepairable = apply("REPAIR", "F2");
        approve(rejected, "AWAITING_RETURN");
        returnInTransit(rejected);
        receive(rejected, "F1", 20).andExpect(status().isOk());
        action(rejected, "inspect", "{\"action\":\"INSPECT_REJECT\"}").andExpect(status().isBadRequest());
        action(rejected, "inspect", "{\"action\":\"INSPECT_REJECT\",\"reason\":\"incorrect item\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.workflowStage").value("RETURN_ORIGINAL_READY"))
                .andExpect(jsonPath("$.data.workflowReason").value("incorrect item"));

        approve(unrepairable, "AWAITING_RETURN");
        returnInTransit(unrepairable);
        receive(unrepairable, "F2", 20).andExpect(status().isOk());
        action(unrepairable, "inspect", "{\"action\":\"INSPECT_ACCEPT\"}").andExpect(status().isOk());
        action(unrepairable, "repair", "{\"action\":\"REPAIR_UNREPAIRABLE\",\"reason\":\"parts unavailable\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.workflowStage").value("RETURN_ORIGINAL_READY"))
                .andExpect(jsonPath("$.data.workflowReason").value("parts unavailable"));
        action(unrepairable, "ship", shipping()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outboundOutcome").value("RETURNED_UNRESOLVED"));
        job.runInventory();
        assertThat(commands).isEmpty();
    }

    @Test
    void lookupIsKeyProtectedBuyerScopedAndStableWithTruncation() throws Exception {
        for (int i = 1; i <= 51; i++) seed(i, "AS-" + i, 10, "REFUND_ONLY", "APPLIED", null);
        seed(52, "OTHER", 99, "REPAIR", "REPAIRING", "LEGACY_PENDING");
        String url = "/api/v1/internal/aftersales/lookup";
        mvc.perform(get(url).param("buyerId", "10").param("orderNo", "ORDER"))
                .andExpect(status().isForbidden());
        mvc.perform(get(url).header("X-Internal-Key", KEY).param("buyerId", "10"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(url).header("X-Internal-Key", KEY).param("buyerId", "10").param("orderNo", "ORDER"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.cases.length()").value(50))
                .andExpect(jsonPath("$.data.cases[49].aftersaleNo").value("AS-50"))
                .andExpect(jsonPath("$.data.truncated").value(true));
        mvc.perform(get(url).header("X-Internal-Key", KEY).param("buyerId", "10").param("aftersaleNo", "OTHER"))
                .andExpect(status().isNotFound());
        mvc.perform(get(url).header("X-Internal-Key", KEY).param("buyerId", "10")
                        .param("orderNo", "MISMATCH").param("aftersaleNo", "AS-1"))
                .andExpect(status().isConflict());
    }

    private void seed(long id, String no, long buyer, String type, String status, String stage) {
        jdbc.update("""
                INSERT INTO aftersale_order(id,aftersale_no,order_no,order_item_id,user_id,merchant_id,type,quantity,reason,
                    status,snapshot_json,workflow_stage,created_at,updated_at)
                VALUES(?,?,'ORDER',?,?,20,?,1,'reason',?,'{}',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, no, id, buyer, type, status, stage);
    }

    private String apply(String type, String fulfillment) throws Exception {
        principal = BUYER;
        String body = mapper.writeValueAsString(Map.of("orderNo", "ORDER", "merchantId", 20, "orderItemId", 30,
                "type", type, "quantity", 1, "reason", "broken", "fulfillmentNo", fulfillment));
        var result = mvc.perform(post("/api/v1/aftersales").header("Authorization", "Bearer buyer-token")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn();
        return mapper.readTree(result.getResponse().getContentAsString()).path("data").path("aftersaleNo").asText();
    }

    private void approve(String no, String stage) throws Exception {
        principal = MERCHANT;
        TenantContext.setMerchantId(20L);
        mvc.perform(post("/api/v1/merchant/aftersales/{no}/approve", no)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workflowStage").value(stage));
    }

    private void returnInTransit(String no) throws Exception {
        principal = BUYER;
        mvc.perform(post("/api/v1/aftersales/{no}/return-logistics", no).param("trackingNo", "RETURN")
                .param("carrierCode", "SF").header("X-Idempotency-Key", "return")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workflowStage").value("IN_TRANSIT"));
        principal = MERCHANT;
    }

    private ResultActions receive(String no, String fulfillment, long merchant) throws Exception {
        String body = """
                {"fulfillmentNo":"%s","merchantId":%d,"orderNo":"ORDER","operatorId":12,
                 "items":[{"orderItemId":30,"skuId":91,"quantity":1,"shippedQty":1,"merchantTotalShippedQty":2}]}
                """.formatted(fulfillment, merchant);
        return mvc.perform(post("/api/v1/internal/aftersales/{no}/warehouse-receive", no)
                .header("X-Internal-Key", KEY).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions action(String no, String key, String body) throws Exception {
        return mvc.perform(post("/api/v1/merchant/aftersales/{no}/workflow-actions", no).header("X-Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void verifyActionReplay(String no, String key, String body, String stage) throws Exception {
        for (int i = 0; i < 2; i++) {
            action(no, key, body).andExpect(status().isOk()).andExpect(jsonPath("$.data.workflowStage").value(stage));
        }
    }

    private static String shipping() {
        return "{\"action\":\"SHIP_OUTBOUND\",\"carrierCode\":\"SF\",\"trackingNo\":\"TRACK\"}";
    }

    private String stage(String no) {
        return jdbc.queryForObject("SELECT workflow_stage FROM aftersale_order WHERE aftersale_no=?", String.class, no);
    }

    private long caseId(String no) {
        return jdbc.queryForObject("SELECT id FROM aftersale_order WHERE aftersale_no=?", Long.class, no);
    }
}
