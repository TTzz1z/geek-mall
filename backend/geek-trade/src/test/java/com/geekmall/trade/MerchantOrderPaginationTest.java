package com.geekmall.trade;

import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class MerchantOrderPaginationTest {
    private AtomicInteger sqlExecutions;
    private MerchantOrderService service;
    private MerchantOrderController controller;

    @BeforeEach
    void setUp() {
        var rawDs = new DriverManagerDataSource(
                "jdbc:h2:mem:merchant_orders_page_" + UUID.randomUUID()
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate setupJdbc = new JdbcTemplate(rawDs);
        setupJdbc.execute("""
                CREATE TABLE trade_order (
                    id BIGINT PRIMARY KEY, order_no VARCHAR(64), inventory_status VARCHAR(32),
                    created_at TIMESTAMP, paid_at TIMESTAMP, closed_at TIMESTAMP
                )
                """);
        setupJdbc.execute("""
                CREATE TABLE trade_sub_order (
                    id BIGINT PRIMARY KEY, sub_order_no VARCHAR(64), order_id BIGINT,
                    merchant_id BIGINT, shop_id BIGINT, shop_name VARCHAR(128),
                    total_amount DECIMAL(18,2), discount_amount DECIMAL(18,2),
                    payable_amount DECIMAL(18,2), status VARCHAR(32), remark VARCHAR(500)
                )
                """);
        setupJdbc.execute("""
                CREATE TABLE trade_order_item (
                    id BIGINT PRIMARY KEY, order_id BIGINT, sub_order_id BIGINT,
                    spu_id BIGINT, sku_id BIGINT, title VARCHAR(255), cover_url VARCHAR(500),
                    sku_snapshot VARCHAR(1000), quantity INT, unit_price DECIMAL(18,2),
                    discount_amount DECIMAL(18,2), payable_amount DECIMAL(18,2), aftersale_qty INT
                )
                """);

        // Seed 25 sub-orders for merchant 2001 (with intentional timestamp ties!) and 10 for merchant 2002.
        Instant base = Instant.parse("2026-12-08T10:00:00Z");
        long itemId = 10_000L;
        for (int i = 1; i <= 25; i++) {
            long orderId = i;
            long subId = 100L + i;
            // Every 5 orders share the exact same created_at to exercise tie-breaker s.id DESC
            Timestamp ts = Timestamp.from(base.plusSeconds((i / 5) * 60L));
            setupJdbc.update("INSERT INTO trade_order VALUES (?, ?, 'DEDUCTED', ?, ?, NULL)",
                    orderId, "GM-" + orderId, ts, ts);
            setupJdbc.update("INSERT INTO trade_sub_order VALUES (?, ?, ?, 2001, 3001, 'Shop A', 100, 0, 100, 'PAID', NULL)",
                    subId, "GM-" + orderId + "-1", orderId);
            for (int k = 0; k < 2; k++) {
                setupJdbc.update("INSERT INTO trade_order_item VALUES (?, ?, ?, 501, ?, ?, NULL, '{}', 1, 50, 0, 50, 0)",
                        itemId++, orderId, subId, 600L + k, "Item-" + subId + "-" + k);
            }
        }
        for (int i = 1; i <= 10; i++) {
            long orderId = 500L + i;
            long subId = 600L + i;
            Timestamp ts = Timestamp.from(base.plusSeconds(i * 60L));
            setupJdbc.update("INSERT INTO trade_order VALUES (?, ?, 'DEDUCTED', ?, ?, NULL)",
                    orderId, "GM-OTHER-" + orderId, ts, ts);
            setupJdbc.update("INSERT INTO trade_sub_order VALUES (?, ?, ?, 2002, 3002, 'Shop B', 200, 0, 200, 'PAID', NULL)",
                    subId, "GM-OTHER-" + orderId + "-1", orderId);
            setupJdbc.update("INSERT INTO trade_order_item VALUES (?, ?, ?, 502, 701, 'Other Item', NULL, '{}', 1, 200, 0, 200, 0)",
                    itemId++, orderId, subId);
        }

        sqlExecutions = new AtomicInteger();
        DataSource countingDs = countingProxy(rawDs, sqlExecutions);
        service = new MerchantOrderService(new JdbcTemplate(countingDs));
        controller = new MerchantOrderController(service);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void paginatedTraversalHasNoDuplicatesGapsOrLeakageAndCapsSqlAtThree() {
        TenantContext.setMerchantId(2001L);

        List<String> seen = new ArrayList<>();
        int page = 1;
        while (true) {
            sqlExecutions.set(0);
            MerchantOrderService.MerchantOrderPage result = service.ordersPage(page, 6);
            assertThat(sqlExecutions.get())
                    .as("SQL count on page " + page)
                    .isLessThanOrEqualTo(3);
            assertThat(result.page()).isEqualTo(page);
            assertThat(result.pageSize()).isEqualTo(6);
            assertThat(result.total()).isEqualTo(25L);
            assertThat(result.totalPages()).isEqualTo(5);
            assertThat(result.hasMore()).isEqualTo(page < 5);

            for (Map<String, Object> order : result.items()) {
                assertThat(order).doesNotContainKey("id");
                assertThat(order.get("merchantId")).isEqualTo(2001L);
                String subNo = String.valueOf(order.get("subOrderNo"));
                seen.add(subNo);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> items = (List<Map<String, Object>>) order.get("items");
                assertThat(items).hasSize(2);
                assertThat(items).allSatisfy(item -> assertThat(item).doesNotContainKey("sub_order_id"));
            }
            if (!result.hasMore()) {
                break;
            }
            page++;
        }

        assertThat(seen).hasSize(25);
        assertThat(new HashSet<>(seen)).hasSize(25);
        assertThat(seen).noneMatch(no -> no.contains("OTHER"));

        // Out-of-range page executes only the COUNT query (1 SQL)
        sqlExecutions.set(0);
        MerchantOrderService.MerchantOrderPage beyond = service.ordersPage(99, 6);
        assertThat(beyond.items()).isEmpty();
        assertThat(beyond.hasMore()).isFalse();
        assertThat(sqlExecutions.get()).isEqualTo(1);
    }

    @Test
    void controllerSupportsLegacyListAndPaginatedResponseShapes() {
        TenantContext.setMerchantId(2001L);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("requestId", "req-1");

        sqlExecutions.set(0);
        ApiResponse<Object> legacy = controller.list(null, null, req);
        assertThat(legacy.data()).isInstanceOf(List.class);
        assertThat((List<?>) legacy.data()).hasSize(25);
        assertThat(sqlExecutions.get()).isLessThanOrEqualTo(2);

        sqlExecutions.set(0);
        ApiResponse<Object> paged = controller.list(2, 10, req);
        assertThat(paged.data()).isInstanceOf(MerchantOrderService.MerchantOrderPage.class);
        MerchantOrderService.MerchantOrderPage pageData = (MerchantOrderService.MerchantOrderPage) paged.data();
        assertThat(pageData.page()).isEqualTo(2);
        assertThat(pageData.pageSize()).isEqualTo(10);
        assertThat(pageData.total()).isEqualTo(25L);
        assertThat(pageData.totalPages()).isEqualTo(3);
        assertThat(pageData.hasMore()).isTrue();
        assertThat(pageData.items()).hasSize(10);
        assertThat(sqlExecutions.get()).isLessThanOrEqualTo(3);
    }

    @Test
    void pageSizeIsClampedToSafeBounds() {
        TenantContext.setMerchantId(2001L);
        MerchantOrderService.MerchantOrderPage clamped = service.ordersPage(0, 999);
        assertThat(clamped.page()).isEqualTo(1);
        assertThat(clamped.pageSize()).isEqualTo(MerchantOrderService.MAX_PAGE_SIZE);
        assertThat(clamped.items()).hasSize(25);
    }

    private static DataSource countingProxy(DataSource delegate, AtomicInteger counter) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object result = method.invoke(delegate, args);
                    if ("getConnection".equals(method.getName()) && result instanceof Connection conn) {
                        return connectionProxy(conn, counter);
                    }
                    return result;
                });
    }

    private static Connection connectionProxy(Connection delegate, AtomicInteger counter) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName()) || "createStatement".equals(method.getName())) {
                        counter.incrementAndGet();
                    }
                    return method.invoke(delegate, args);
                });
    }
}
