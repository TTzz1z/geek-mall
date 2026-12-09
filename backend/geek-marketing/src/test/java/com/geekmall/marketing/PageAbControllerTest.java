package com.geekmall.marketing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.servlet.http.Cookie;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.HashMap;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PageAbControllerTest {
    private JdbcTemplate jdbc;
    private PageAbController controller;
    private MockHttpServletRequest request;
    private AuthPrincipal opsPrincipal;
    private final Map<String, Cookie> visitors = new HashMap<>();
    private AbExposureService exposures;
    private ObjectMapper mapper;
    private TransactionTemplate tx;
    private static final Clock FIXED = Clock.fixed(Instant.parse("2026-07-16T11:50:00Z"), ZoneOffset.UTC);
    private static final String SESSION = "89b993e4-c099-4dff-8578-1d840af717fe";

    @BeforeEach
    void setUp() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:page_ab_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE cms_page_version (
                    id BIGINT PRIMARY KEY,
                    page_code VARCHAR(64) NOT NULL,
                    version_no INT NOT NULL,
                    title VARCHAR(200) NOT NULL,
                    blocks_json VARCHAR(4000) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    published_at TIMESTAMP NULL,
                    created_by BIGINT NOT NULL,
                    created_at TIMESTAMP NOT NULL,
                    UNIQUE KEY uk_page_version(page_code, version_no)
                );
                CREATE TABLE ab_experiment (
                    id BIGINT PRIMARY KEY,
                    experiment_code VARCHAR(64) NOT NULL,
                    name VARCHAR(128) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    traffic_percent INT NOT NULL DEFAULT 100,
                    attribution_window_hours INT NOT NULL DEFAULT 24,
                    exposure_denominator VARCHAR(64) NOT NULL DEFAULT 'ASSIGNED_ELIGIBLE_USERS',
                    conversion_denominator VARCHAR(64) NOT NULL DEFAULT 'ASSIGNED_ELIGIBLE_USERS',
                    created_at TIMESTAMP NOT NULL,
                    UNIQUE KEY uk_exp_code(experiment_code)
                );
                CREATE TABLE ab_variant (
                    id BIGINT PRIMARY KEY,
                    experiment_id BIGINT NOT NULL,
                    variant_code VARCHAR(32) NOT NULL,
                    weight INT NOT NULL,
                    config_json VARCHAR(4000) NOT NULL,
                    UNIQUE KEY uk_variant(experiment_id, variant_code)
                );
                CREATE TABLE ab_assignment (
                    id BIGINT PRIMARY KEY,
                    experiment_id BIGINT NOT NULL,
                    user_key VARCHAR(128) NOT NULL,
                    variant_code VARCHAR(32) NOT NULL,
                    assigned_at TIMESTAMP NOT NULL,
                    UNIQUE KEY uk_ab_user(experiment_id, user_key)
                );
                """);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V7__round2_ab_rendered_exposures.sql")).execute(ds);
        jdbc.execute("""
                CREATE TABLE marketing_event_outbox (
                    id BIGINT PRIMARY KEY, event_id VARCHAR(64), aggregate_type VARCHAR(64),
                    aggregate_id VARCHAR(64), event_type VARCHAR(64), payload_json VARCHAR(4096),
                    status VARCHAR(32), created_at TIMESTAMP
                )
                """);
        mapper = new ObjectMapper();
        exposures = proofs(FIXED);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        controller = new PageAbController(jdbc, mapper, exposures);
        request = new MockHttpServletRequest();
        request.setAttribute("requestId", "req-ab-1");
        opsPrincipal = new AuthPrincipal(1L, "admin", "admin", null, null, Set.of("SYSTEM_ADMIN", "OPS"), Set.of("*"));
    }

    private Map<String, Object> assign(String experiment, String visitor) {
        var req = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        req.setParameter("userKey", visitor);
        if (visitors.containsKey(visitor)) req.setCookies(visitors.get(visitor));
        var data = controller.assign(experiment, null, req, response).data();
        if (response.getCookie(AbExposureService.VISITOR_COOKIE) != null) {
            visitors.put(visitor, response.getCookie(AbExposureService.VISITOR_COOKIE));
        }
        return data;
    }

    private AbExposureService proofs(Clock clock) {
        return new AbExposureService(jdbc, mapper, new MarketingEventStore(jdbc, mapper),
                "test-analytics-key", "test-marketing-signing-key", clock);
    }

    @Test
    void rendersOncePerAssignmentAndGuestProofCannotFollowLogin() throws Exception {
        publishHome();
        createProofExperiment();

        var guest = receiptRequest(null);
        guest.setParameter("userKey", "7");
        var response = new MockHttpServletResponse();
        var assignment = controller.assign("HOME_HERO", null, guest, response).data();
        assertThat(assignment).containsEntry("pageCode", "HOME").containsEntry("pageVersion", "1")
                .containsEntry("expiresAt", "2026-07-16T12:00:00Z");
        assertThat(response.getHeader("Set-Cookie")).contains("HttpOnly", "SameSite=Lax");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(count("ab_rendered_exposure")).isZero();
        var auth = new AuthPrincipal(7L, "buyer", "USER", null, null, Set.of("USER"), Set.of());
        var cookie = response.getCookie(AbExposureService.VISITOR_COOKIE);
        String token = (String) assignment.get("exposureToken");
        var sameGuest = receiptRequest(cookie);
        sameGuest.setParameter("userKey", "other-account");
        var repeated = controller.assign("HOME_HERO", null, sameGuest, new MockHttpServletResponse()).data();
        assertThat(repeated.get("assignmentId")).isEqualTo(assignment.get("assignmentId"));
        assertThatThrownBy(() -> record("HOME_HERO", token, auth, sameGuest)).isInstanceOf(BusinessException.class);

        var visitorReceipt = record("HOME_HERO", token, null, sameGuest);
        assertThat(record("HOME_HERO", token, null, sameGuest)).isEqualTo(visitorReceipt);
        assertThat(count("marketing_event_outbox")).isEqualTo(1);
        var envelope = mapper.readTree(jdbc.queryForObject("SELECT payload_json FROM marketing_event_outbox", String.class));
        var payload = envelope.path("payload");
        assertThat(envelope.path("eventType").asText()).isEqualTo("marketing.ab.exposed.v1");
        assertThat(envelope.path("occurredAt").asText()).isEqualTo(visitorReceipt.get("recordedAt"));
        assertThat(payload.path("actorKind").asText()).isEqualTo("VISITOR");
        assertThat(payload.path("sessionKey").asText()).isEqualTo(SESSION);
        var internal = new AbExposureController(exposures, jdbc, "test-internal-key");
        String exposureId = (String) visitorReceipt.get("exposureId");
        assertThat(internal.attribution(exposureId, payload.path("actorKey").asText(), SESSION,
                "test-internal-key", request).data()).containsEntry("occurredAt", visitorReceipt.get("recordedAt"));
        assertThatThrownBy(() -> internal.attribution(exposureId, "wrong", SESSION, "test-internal-key", request))
                .isInstanceOf(BusinessException.class).extracting(e -> ((BusinessException) e).code()).isEqualTo("MK40921");
        assertThatThrownBy(() -> internal.attribution("unknown", "wrong", SESSION, "test-internal-key", request))
                .isInstanceOf(BusinessException.class).extracting(e -> ((BusinessException) e).code()).isEqualTo("MK40413");
        assertThatThrownBy(() -> internal.attribution(exposureId, "wrong", SESSION, null, request))
                .isInstanceOf(BusinessException.class).extracting(e -> ((BusinessException) e).code()).isEqualTo("AU40304");

        var signedIn = controller.assign("HOME_HERO", auth, sameGuest, new MockHttpServletResponse()).data();
        assertThat(signedIn.get("assignmentId")).isNotEqualTo(assignment.get("assignmentId"));
        var today = java.time.LocalDate.now(ZoneOffset.UTC);
        assertThat(internal.assignmentCounts(today, today, "HOME_HERO", "test-internal-key", request).data())
                .singleElement().extracting(AbExposureController.AssignmentCount::assignmentCount).isEqualTo(2L);
        assertThat(count("ab_rendered_exposure")).isEqualTo(1);
        assertThat(record("HOME_HERO", (String) signedIn.get("exposureToken"), auth, sameGuest))
                .doesNotContainEntry("exposureId", exposureId);
        assertThat(count("marketing_event_outbox")).isEqualTo(2);
    }

    @Test
    void rejectsForgeryWrongSessionExperimentAndExactExpiry() {
        publishHome();
        createProofExperiment();
        var response = new MockHttpServletResponse();
        var data = controller.assign("HOME_HERO", null, receiptRequest(null), response).data();
        String token = (String) data.get("exposureToken");
        var cookie = response.getCookie(AbExposureService.VISITOR_COOKIE);
        var otherSession = receiptRequest(cookie);
        otherSession.removeHeader("X-Analytics-Session-Id");
        otherSession.addHeader("X-Analytics-Session-Id", "883d56f5-d642-4e7f-8d29-a9150f3b92e2");
        var forged = new Cookie(AbExposureService.VISITOR_COOKIE, cookie.getValue() + "x");
        assertThatThrownBy(() -> record("HOME_HERO", token, null, receiptRequest(forged))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> record("HOME_HERO", token, null, otherSession)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> record("OTHER", token, null, receiptRequest(cookie))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> record("HOME_HERO", "X" + token.substring(1), null, receiptRequest(cookie)))
                .isInstanceOf(BusinessException.class);
        var expired = proofs(Clock.offset(FIXED, Duration.ofMinutes(10)));
        assertThatThrownBy(() -> expired.record("HOME_HERO", token, null, receiptRequest(cookie)))
                .isInstanceOf(BusinessException.class);
        assertThat(count("ab_rendered_exposure")).isZero();
    }

    @Test
    void concurrentReceiptsShareCommittedIdAndOutboxRow() throws Exception {
        publishHome();
        createProofExperiment();
        var response = new MockHttpServletResponse();
        String token = (String) controller.assign("HOME_HERO", null, receiptRequest(null), response).data().get("exposureToken");
        var cookie = response.getCookie(AbExposureService.VISITOR_COOKIE);
        var ready = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Map<String, Object>> task = () -> {
                ready.await();
                return record("HOME_HERO", token, null, receiptRequest(cookie));
            };
            var first = pool.submit(task);
            var second = pool.submit(task);
            ready.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(second.get(5, TimeUnit.SECONDS));
        }
        assertThat(count("ab_rendered_exposure")).isEqualTo(1);
        assertThat(count("marketing_event_outbox")).isEqualTo(1);
    }

    @Test
    void outboxFailureRollsBackExposure() {
        publishHome();
        createProofExperiment();
        var response = new MockHttpServletResponse();
        String token = (String) controller.assign("HOME_HERO", null, receiptRequest(null), response).data().get("exposureToken");
        jdbc.execute("DROP TABLE marketing_event_outbox");
        var guest = receiptRequest(response.getCookie(AbExposureService.VISITOR_COOKIE));
        assertThatThrownBy(() -> record("HOME_HERO", token, null, guest))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(count("ab_rendered_exposure")).isZero();
    }

    private void createProofExperiment() {
        controller.createExperiment(new PageAbController.ExperimentBody("HOME_HERO", "Hero", 100,
                List.of(new PageAbController.VariantBody("A", 100, Map.of("pageCode", "HOME")))), request);
    }

    private MockHttpServletRequest receiptRequest(Cookie cookie) {
        var proofRequest = new MockHttpServletRequest();
        proofRequest.addHeader("X-Analytics-Session-Id", SESSION);
        if (cookie != null) proofRequest.setCookies(cookie);
        return proofRequest;
    }

    private Map<String, Object> record(String experiment, String token, AuthPrincipal principal,
                                       MockHttpServletRequest proofRequest) {
        return tx.execute(s -> exposures.record(experiment, token, principal, proofRequest));
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private void publishHome() {
        controller.createVersion("HOME", new PageAbController.PageBody("Home", List.of()), opsPrincipal, request);
        controller.publish("HOME", 1, request);
    }

    @Test
    void experiment5_trafficOnePercentGatesEligibilityAndDefaultsUnassigned() {
        publishHome();
        controller.createExperiment(new PageAbController.ExperimentBody(
                "EXP-1PCT", "1% 流量实验", 1,
                List.of(
                        new PageAbController.VariantBody("A", 50, Map.of("heroTitle", "对照组")),
                        new PageAbController.VariantBody("B", 50, Map.of("heroTitle", "实验组"))
                )), request);

        int assignedCount = 0;
        int unassignedCount = 0;
        for (int i = 0; i < 2000; i++) {
            Map<String, Object> res = assign("EXP-1PCT", "visitor-" + i);
            if (Boolean.TRUE.equals(res.get("assigned"))) {
                assignedCount++;
                assertThat(String.valueOf(res.get("variantCode"))).isIn("A", "B");
            } else {
                unassignedCount++;
                assertThat(res.get("assigned")).isEqualTo(false);
                assertThat(res.get("variantCode")).isEqualTo("DEFAULT");
                assertThat(res.get("defaultPageCode")).isEqualTo("HOME");
            }
        }

        // Old buggy code assigned 2000/2000 (100%). 1% of 2000 should be ~20 (tight statistical bound 5..45).
        assertThat(assignedCount).isBetween(5, 45);
        assertThat(assignedCount + unassignedCount).isEqualTo(2000);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ab_assignment", Integer.class)).isEqualTo(assignedCount);
    }

    @Test
    void trafficFiftyAndHundredPercentAndRepeatVisitStability() {
        publishHome();
        controller.createExperiment(new PageAbController.ExperimentBody(
                "EXP-50PCT", "50% 流量实验", 50,
                List.of(
                        new PageAbController.VariantBody("A", 50, Map.of("label", "A")),
                        new PageAbController.VariantBody("B", 50, Map.of("label", "B"))
                )), request);

        int assigned50 = 0;
        int aCount = 0;
        int bCount = 0;
        String firstAssignedVisitor = null;
        String firstAssignedVariant = null;
        String firstUnassignedVisitor = null;

        for (int i = 0; i < 400; i++) {
            String visitor = "u50-" + i;
            Map<String, Object> res = assign("EXP-50PCT", visitor);
            if (Boolean.TRUE.equals(res.get("assigned"))) {
                assigned50++;
                String v = String.valueOf(res.get("variantCode"));
                if ("A".equals(v)) aCount++;
                if ("B".equals(v)) bCount++;
                if (firstAssignedVisitor == null) {
                    firstAssignedVisitor = visitor;
                    firstAssignedVariant = v;
                }
            } else if (firstUnassignedVisitor == null) {
                firstUnassignedVisitor = visitor;
            }
        }
        assertThat(assigned50).isBetween(140, 260);
        assertThat(aCount).isGreaterThan(40);
        assertThat(bCount).isGreaterThan(40);

        // Repeat visits stay deterministic for both eligible and ineligible visitors
        assertThat(firstAssignedVisitor).isNotNull();
        assertThat(firstUnassignedVisitor).isNotNull();
        Map<String, Object> repeatAssigned = assign("EXP-50PCT", firstAssignedVisitor);
        assertThat(repeatAssigned).containsEntry("assigned", true).containsEntry("variantCode", firstAssignedVariant);
        Map<String, Object> repeatUnassigned = assign("EXP-50PCT", firstUnassignedVisitor);
        assertThat(repeatUnassigned).containsEntry("assigned", false).containsEntry("variantCode", "DEFAULT");
        assertThat(repeatAssigned.get("assignmentId")).isNotNull();
        assertThat(repeatUnassigned).doesNotContainKey("assignmentId");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ab_assignment", Integer.class)).isEqualTo(assigned50);

        controller.createExperiment(new PageAbController.ExperimentBody(
                "EXP-100PCT", "100% 流量实验", 100,
                List.of(
                        new PageAbController.VariantBody("A", 50, Map.of("label", "A")),
                        new PageAbController.VariantBody("B", 50, Map.of("label", "B"))
                )), request);
        int assigned100 = 0;
        for (int i = 0; i < 50; i++) {
            if (Boolean.TRUE.equals(assign("EXP-100PCT", "u100-" + i).get("assigned"))) {
                assigned100++;
            }
        }
        assertThat(assigned100).isEqualTo(50);
    }

    @Test
    void exposesAttributionWindowAndExposureConversionDenominators() {
        controller.createExperiment(new PageAbController.ExperimentBody(
                "EXP-ATTR", "归因口径实验", 25, 48,
                "ASSIGNED_ELIGIBLE_USERS", "ASSIGNED_ELIGIBLE_USERS",
                List.of(
                        new PageAbController.VariantBody("A", 50, Map.of()),
                        new PageAbController.VariantBody("B", 50, Map.of())
                )), request);

        List<Map<String, Object>> list = controller.listExperiments(request).data();
        assertThat(list).hasSize(1);
        Map<String, Object> row = list.getFirst();
        assertThat(row).containsEntry("experimentCode", "EXP-ATTR")
                .containsEntry("trafficPercent", 25)
                .containsEntry("attributionWindowHours", 48)
                .containsEntry("exposureDenominator", "ASSIGNED_ELIGIBLE_USERS")
                .containsEntry("conversionDenominator", "ASSIGNED_ELIGIBLE_USERS");

        Map<String, Object> assigned = assign("EXP-ATTR", "attr-visitor-1");
        assertThat(assigned).containsEntry("trafficPercent", 25)
                .containsEntry("attributionWindowHours", 48)
                .containsEntry("exposureDenominator", "ASSIGNED_ELIGIBLE_USERS")
                .containsEntry("conversionDenominator", "ASSIGNED_ELIGIBLE_USERS");
    }

    @Test
    void cmsDraftPublishRollbackDistinguishesVersionsForPcAndH5Clients() {
        var v1 = controller.createVersion("HOME",
                new PageAbController.PageBody("首页 v1", List.of(Map.of("type", "HERO", "title", "V1 主推"))),
                opsPrincipal, request).data();
        assertThat(v1).containsEntry("versionNo", 1).containsEntry("status", "DRAFT");
        controller.publish("HOME", 1, request);

        Map<String, Object> pcV1 = controller.publishedPage("HOME", "PC", request).data();
        Map<String, Object> h5V1 = controller.publishedPage("HOME", "H5", request).data();
        assertThat(pcV1).containsEntry("versionNo", 1).containsEntry("title", "首页 v1").containsEntry("client", "PC");
        assertThat(h5V1).containsEntry("versionNo", 1).containsEntry("title", "首页 v1").containsEntry("client", "H5");

        // Creating & updating draft v2 must not affect published v1
        controller.createVersion("HOME",
                new PageAbController.PageBody("首页 v2 草稿", List.of(Map.of("type", "HERO", "title", "V2 草稿"))),
                opsPrincipal, request);
        controller.updateVersion("HOME", 2,
                new PageAbController.PageBody("首页 v2 正式内容", List.of(Map.of("type", "HERO", "title", "V2 新版"))),
                request);
        assertThat(controller.publishedPage("HOME", "PC", request).data()).containsEntry("versionNo", 1);
        assertThat(controller.publishedPage("HOME", "H5", request).data()).containsEntry("versionNo", 1);

        // Published version cannot be edited in place
        assertThatThrownBy(() -> controller.updateVersion("HOME", 1,
                new PageAbController.PageBody("篡改 v1", List.of()), request))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MK40920");

        // Publish v2 -> PC and H5 immediately observe v2
        controller.publish("HOME", 2, request);
        Map<String, Object> pcV2 = controller.publishedPage("HOME", "PC", request).data();
        Map<String, Object> h5V2 = controller.publishedPage("HOME", "H5", request).data();
        assertThat(pcV2).containsEntry("versionNo", 2).containsEntry("title", "首页 v2 正式内容");
        assertThat(h5V2).containsEntry("versionNo", 2).containsEntry("title", "首页 v2 正式内容");

        // Archived v1 cannot be edited either
        assertThatThrownBy(() -> controller.updateVersion("HOME", 1,
                new PageAbController.PageBody("篡改已归档 v1", List.of()), request))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MK40920");

        // Rollback to v1 -> PC and H5 revert to v1
        controller.rollback("HOME", 1, request);
        assertThat(controller.publishedPage("HOME", "PC", request).data()).containsEntry("versionNo", 1).containsEntry("title", "首页 v1");
        assertThat(controller.publishedPage("HOME", "H5", request).data()).containsEntry("versionNo", 1).containsEntry("title", "首页 v1");
    }
}
