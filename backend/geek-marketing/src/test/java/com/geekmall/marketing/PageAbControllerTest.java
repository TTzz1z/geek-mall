package com.geekmall.marketing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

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
        controller = new PageAbController(jdbc, new ObjectMapper());
        request = new MockHttpServletRequest();
        request.setAttribute("requestId", "req-ab-1");
        opsPrincipal = new AuthPrincipal(1L, "admin", "admin", null, null, Set.of("SYSTEM_ADMIN", "OPS"), Set.of("*"));
    }

    @Test
    void experiment5_trafficOnePercentGatesEligibilityAndDefaultsUnassigned() {
        controller.createExperiment(new PageAbController.ExperimentBody(
                "EXP-1PCT", "1% 流量实验", 1,
                List.of(
                        new PageAbController.VariantBody("A", 50, Map.of("heroTitle", "对照组")),
                        new PageAbController.VariantBody("B", 50, Map.of("heroTitle", "实验组"))
                )), request);

        int assignedCount = 0;
        int unassignedCount = 0;
        for (int i = 0; i < 2000; i++) {
            Map<String, Object> res = controller.assign("EXP-1PCT", "visitor-" + i, null, request).data();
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
            Map<String, Object> res = controller.assign("EXP-50PCT", visitor, null, request).data();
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
        Map<String, Object> repeatAssigned = controller.assign("EXP-50PCT", firstAssignedVisitor, null, request).data();
        assertThat(repeatAssigned).containsEntry("assigned", true).containsEntry("variantCode", firstAssignedVariant);
        Map<String, Object> repeatUnassigned = controller.assign("EXP-50PCT", firstUnassignedVisitor, null, request).data();
        assertThat(repeatUnassigned).containsEntry("assigned", false).containsEntry("variantCode", "DEFAULT");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ab_assignment WHERE user_key=?", Integer.class, firstAssignedVisitor)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ab_assignment WHERE user_key=?", Integer.class, firstUnassignedVisitor)).isZero();

        controller.createExperiment(new PageAbController.ExperimentBody(
                "EXP-100PCT", "100% 流量实验", 100,
                List.of(
                        new PageAbController.VariantBody("A", 50, Map.of("label", "A")),
                        new PageAbController.VariantBody("B", 50, Map.of("label", "B"))
                )), request);
        int assigned100 = 0;
        for (int i = 0; i < 50; i++) {
            if (Boolean.TRUE.equals(controller.assign("EXP-100PCT", "u100-" + i, null, request).data().get("assigned"))) {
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

        Map<String, Object> assigned = controller.assign("EXP-ATTR", "attr-visitor-1", null, request).data();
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
