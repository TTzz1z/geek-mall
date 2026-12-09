package com.geekmall.member;

import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MemberEdgeCaseTest {
    private static final String KEY = "test-internal-key";
    private JdbcTemplate jdbc;
    private MemberController memberController;
    private AddressController addressController;
    private AddressInternalController addressInternalController;
    private MockHttpServletRequest request;

    @BeforeEach
    void setUp() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:member_edge_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE member_profile (
                    user_id BIGINT PRIMARY KEY,
                    level_code VARCHAR(32) NOT NULL DEFAULT 'NORMAL',
                    growth_value INT NOT NULL DEFAULT 0,
                    point_balance INT NOT NULL DEFAULT 0,
                    frozen_points INT NOT NULL DEFAULT 0,
                    updated_at TIMESTAMP NOT NULL
                );
                CREATE TABLE member_point_log (
                    id BIGINT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    change_type VARCHAR(32) NOT NULL,
                    points INT NOT NULL,
                    balance INT NOT NULL,
                    frozen_balance INT NOT NULL,
                    source_type VARCHAR(32) NOT NULL,
                    source_id VARCHAR(64) NOT NULL,
                    created_at TIMESTAMP NOT NULL,
                    UNIQUE KEY uk_point_source(user_id, change_type, source_type, source_id)
                );
                CREATE TABLE member_point_reservation (
                    id BIGINT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    order_no VARCHAR(64) NOT NULL,
                    points INT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    UNIQUE KEY uk_point_order(order_no)
                );
                CREATE TABLE member_point_order_lock (
                    order_no VARCHAR(64) PRIMARY KEY,
                    closed BOOLEAN NOT NULL DEFAULT FALSE
                );
                CREATE TABLE member_user_address (
                    id BIGINT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    receiver VARCHAR(64) NOT NULL,
                    mobile VARCHAR(32) NOT NULL,
                    region_code VARCHAR(32) NOT NULL,
                    region_name VARCHAR(128) NOT NULL,
                    detail VARCHAR(255) NOT NULL,
                    is_default TINYINT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                );
                """);
        jdbc.update("INSERT INTO member_profile VALUES(4,'GOLD',2500,50,0,CURRENT_TIMESTAMP)");
        memberController = new MemberController(jdbc, KEY);
        addressController = new AddressController(jdbc);
        addressInternalController = new AddressInternalController(jdbc, KEY);
        request = new MockHttpServletRequest();
        request.setAttribute("requestId", "req-mb-1");
    }

    @Test
    void insufficientPointsRejectedWithoutMutatingBalanceOrReservation() {
        assertThatThrownBy(() -> memberController.freeze(KEY, "GM-LOW-1", 4L, 51, request))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MB40901");

        assertThat(jdbc.queryForObject("SELECT point_balance FROM member_profile WHERE user_id=4", Integer.class)).isEqualTo(50);
        assertThat(jdbc.queryForObject("SELECT frozen_points FROM member_profile WHERE user_id=4", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member_point_reservation", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member_point_log", Integer.class)).isZero();
    }

    @Test
    void timeoutCloseReleaseAndDuplicateEventReconciliationAreIdempotent() {
        memberController.freeze(KEY, "GM-REL-1", 4L, 30, request);
        assertThat(jdbc.queryForObject("SELECT point_balance FROM member_profile WHERE user_id=4", Integer.class)).isEqualTo(20);
        assertThat(jdbc.queryForObject("SELECT frozen_points FROM member_profile WHERE user_id=4", Integer.class)).isEqualTo(30);

        Map<String, Object> r1 = memberController.settle(KEY, "GM-REL-1", "release", request).data();
        Map<String, Object> r2 = memberController.settle(KEY, "GM-REL-1", "release", request).data();
        assertThat(r1).containsEntry("status", "RELEASED").containsEntry("idempotentReplay", false);
        assertThat(r2).containsEntry("status", "RELEASED").containsEntry("idempotentReplay", true);
        assertThat(jdbc.queryForObject("SELECT point_balance FROM member_profile WHERE user_id=4", Integer.class)).isEqualTo(50);
        assertThat(jdbc.queryForObject("SELECT frozen_points FROM member_profile WHERE user_id=4", Integer.class)).isZero();

        // Freeze -> use -> duplicate use -> refund -> duplicate refund
        memberController.freeze(KEY, "GM-USE-1", 4L, 20, request);
        Map<String, Object> u1 = memberController.settle(KEY, "GM-USE-1", "use", request).data();
        Map<String, Object> u2 = memberController.settle(KEY, "GM-USE-1", "use", request).data();
        assertThat(u1).containsEntry("status", "USED").containsEntry("idempotentReplay", false);
        assertThat(u2).containsEntry("status", "USED").containsEntry("idempotentReplay", true);
        assertThat(jdbc.queryForObject("SELECT point_balance FROM member_profile WHERE user_id=4", Integer.class)).isEqualTo(30);
        assertThat(jdbc.queryForObject("SELECT frozen_points FROM member_profile WHERE user_id=4", Integer.class)).isZero();

        Map<String, Object> ref1 = memberController.settle(KEY, "GM-USE-1", "refund", request).data();
        Map<String, Object> ref2 = memberController.settle(KEY, "GM-USE-1", "refund", request).data();
        assertThat(ref1).containsEntry("status", "REFUNDED").containsEntry("idempotentReplay", false);
        assertThat(ref2).containsEntry("status", "REFUNDED").containsEntry("idempotentReplay", true);
        assertThat(jdbc.queryForObject("SELECT point_balance FROM member_profile WHERE user_id=4", Integer.class)).isEqualTo(50);

        // Late release after refund cannot convert or credit again
        assertThatThrownBy(() -> memberController.settle(KEY, "GM-USE-1", "release", request))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MB40902");
    }

    @Test
    void addressOwnershipIsolationAcrossUsers() {
        AuthPrincipal user4 = new AuthPrincipal(4L, "u4", "mall", null, null, Set.of("USER"), Set.of());
        AuthPrincipal user7 = new AuthPrincipal(7L, "u7", "mall", null, null, Set.of("USER"), Set.of());

        Map<String, Object> addr4 = addressController.create(
                new AddressController.AddressBody("极客四", "13800000004", "310000", "上海市", "极客路4号", true),
                user4, request).data();
        long addr4Id = ((Number) addr4.get("id")).longValue();

        assertThatThrownBy(() -> addressController.detail(addr4Id, user7, request))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MB40402");
        assertThatThrownBy(() -> addressController.update(addr4Id,
                new AddressController.AddressBody("越权", "139", "110000", "北京市", "篡改", true),
                user7, request))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MB40402");
        assertThatThrownBy(() -> addressController.delete(addr4Id, user7, request))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MB40402");
        assertThatThrownBy(() -> addressController.setDefault(addr4Id, user7, request))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MB40402");
        assertThatThrownBy(() -> addressInternalController.detail(KEY, addr4Id, 7L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo("MB40402");

        addressController.create(
                new AddressController.AddressBody("极客七", "13800000007", "310000", "上海市", "极客路7号", true),
                user7, request);
        assertThat(addressController.detail(addr4Id, user4, request).data()).containsEntry("isDefault", 1);
    }
}
