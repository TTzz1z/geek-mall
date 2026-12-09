package com.geekmall.product;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ProductCatalogAndProjectionTest {

    private JdbcTemplate jdbc;
    private ProductService service;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "product_test_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=MySQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection conn = ds.getConnection()) {
            ScriptUtils.executeSqlScript(conn, new ClassPathResource("db/migration/V1__merchant_product.sql"));
            String v2 = new String(new ClassPathResource("db/migration/V2__governance.sql").getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int prepIdx = v2.indexOf("SET @col_exists");
            String v2Head = prepIdx > 0 ? v2.substring(0, prepIdx) : v2;
            jdbc = new JdbcTemplate(ds);
            for (String stmt : v2Head.split(";")) {
                if (!stmt.isBlank()) jdbc.execute(stmt);
            }
            jdbc.execute("ALTER TABLE shop ADD COLUMN cert_status VARCHAR(32) NOT NULL DEFAULT 'NONE'");
            jdbc.execute("ALTER TABLE shop ADD COLUMN cert_brand_id BIGINT NULL");
            String seed = new String(new ClassPathResource("db/migration/R__phase2_seed.sql").getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                    .replace("\uFEFF", "");
            ScriptUtils.executeSqlScript(conn, new ByteArrayResource(seed.getBytes(StandardCharsets.UTF_8)));
        }
        service = new ProductService(jdbc, new ObjectMapper(), mock(DocumentStorageService.class), mock(KnowledgeSyncNotifier.class));

        // Grant category & brand auth for merchant 2001 (category 110, brand 501)
        service.grantCategoryAuth(2001L, 110L, null);
        service.grantBrandAuth(2001L, 501L, "/auth/brand-501.pdf", null);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void onSaleAndOffSaleControlSearchDocumentsVisibilityAndOutbox() {
        AuthPrincipal merchant = new AuthPrincipal(1001L, "merchant", "MERCHANT", 2001L, 3001L, Set.of("MERCHANT"), Set.of());
        AuthPrincipal admin = new AuthPrincipal(1L, "admin", "ADMIN", null, null, Set.of("SYSTEM_ADMIN"), Set.of("*"));
        TenantContext.setMerchantId(2001L);

        var req = new ProductController.ProductRequest(
                "NovaBook Studio 15",
                "OLED 创作本",
                110L,
                501L,
                "/covers/studio-15.jpg",
                "<p>detail</p>",
                "host",
                "1y",
                List.of(
                        new ProductController.SkuRequest("NVS-15-16", "69001", new BigDecimal("7999.00"), new BigDecimal("8499.00"), new BigDecimal("6000.00"), 1200, 2000, List.of()),
                        new ProductController.SkuRequest("NVS-15-32", "69002", new BigDecimal("8999.00"), new BigDecimal("9499.00"), new BigDecimal("6800.00"), 1200, 2000, List.of())
                ),
                List.of()
        );
        long spuId = service.createSpu(req, merchant, "req-create");

        // Draft/off-sale product must NOT be in search documents or publicly visible
        assertThat(service.allSearchDocuments()).noneMatch(d -> ((Number) d.get("id")).longValue() == spuId);
        assertThatThrownBy(() -> service.spu(spuId, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("未上架");

        service.submit(spuId, merchant, "req-submit");
        service.approve(spuId, admin, "ok", "req-approve");
        service.onSale(spuId, merchant, "req-onsale");

        assertThat(service.allSearchDocuments()).anyMatch(d -> ((Number) d.get("id")).longValue() == spuId);
        Map<String, Object> publicSpu = service.spu(spuId, null);
        assertThat(((BigDecimal) publicSpu.get("minPrice"))).isEqualByComparingTo("7999.00");
        assertThat(((BigDecimal) publicSpu.get("maxPrice"))).isEqualByComparingTo("8999.00");

        // Update multi-SKU prices on approved on-sale SPU -> projects min/max price and emits on-sale event
        var updatedReq = new ProductController.ProductRequest(
                "NovaBook Studio 15",
                "OLED 创作本",
                110L,
                501L,
                "/covers/studio-15.jpg",
                "<p>detail</p>",
                "host",
                "1y",
                List.of(
                        new ProductController.SkuRequest("NVS-15-16", "69001", new BigDecimal("7499.00"), new BigDecimal("8499.00"), new BigDecimal("6000.00"), 1200, 2000, List.of()),
                        new ProductController.SkuRequest("NVS-15-32", "69002", new BigDecimal("9299.00"), new BigDecimal("9499.00"), new BigDecimal("6800.00"), 1200, 2000, List.of())
                ),
                List.of()
        );
        service.updateSpu(spuId, updatedReq, merchant, "req-update");

        Map<String, Object> doc = service.searchDocument(spuId);
        assertThat(((BigDecimal) doc.get("minPrice"))).isEqualByComparingTo("7499.00");
        assertThat(((BigDecimal) doc.get("maxPrice"))).isEqualByComparingTo("9299.00");

        // Off-sale immediately excludes from searchDocuments, catalog, batchSpus, public spu, and marks skuSnapshots OFF_SALE
        service.offSale(spuId, merchant, "req-offsale");
        assertThat(service.allSearchDocuments()).noneMatch(d -> ((Number) d.get("id")).longValue() == spuId);
        assertThat(service.batchSpus(List.of(spuId))).isEmpty();
        assertThatThrownBy(() -> service.spu(spuId, null)).isInstanceOf(BusinessException.class);

        List<Long> skuIds = jdbc.queryForList("SELECT id FROM product_sku WHERE spu_id=? ORDER BY id", Long.class, spuId);
        List<Map<String, Object>> snapshots = service.skuSnapshots(skuIds);
        assertThat(snapshots).hasSize(2).allSatisfy(snap -> assertThat(snap.get("saleStatus")).isEqualTo("OFF_SALE"));

        List<String> events = jdbc.queryForList(
                "SELECT event_type FROM event_outbox WHERE aggregate_id=? ORDER BY created_at", String.class, String.valueOf(spuId));
        assertThat(events).containsExactly("product.spu.on-sale.v1", "product.spu.on-sale.v1", "product.spu.off-sale.v1");
    }

    @Test
    void categoryTreeFilteringAndSalesSortingWorkCleanly() {
        List<Map<String, Object>> computerCatalog = service.catalog(100L);
        assertThat(computerCatalog).isNotEmpty();
        assertThat(computerCatalog).extracting(r -> ((Number) r.get("id")).longValue())
                .contains(10001L, 10003L);
        for (int i = 1; i < computerCatalog.size(); i++) {
            long prev = ((Number) computerCatalog.get(i - 1).get("salesCount")).longValue();
            long curr = ((Number) computerCatalog.get(i).get("salesCount")).longValue();
            assertThat(prev).isGreaterThanOrEqualTo(curr);
        }
    }
}
