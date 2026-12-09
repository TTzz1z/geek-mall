package com.geekmall.trade;

import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
class MerchantOrderService {
    static final int DEFAULT_PAGE_SIZE = 20;
    static final int MAX_PAGE_SIZE = 100;
    static final int LEGACY_LIST_CAP = 200;

    private static final String SELECT_ORDER = """
            SELECT s.id, o.order_no AS orderNo, s.sub_order_no AS subOrderNo,
                   s.merchant_id AS merchantId, s.shop_id AS shopId, s.shop_name AS shopName,
                   s.total_amount AS totalAmount, s.discount_amount AS discountAmount,
                   s.payable_amount AS payableAmount, s.status, s.remark,
                   o.inventory_status AS inventoryStatus, o.created_at AS createdAt,
                   o.paid_at AS paidAt, o.closed_at AS closedAt
            FROM trade_sub_order s
            JOIN trade_order o ON o.id = s.order_id
            WHERE s.merchant_id = ?
            """;

    private static final String ORDER_BY_STABLE = " ORDER BY o.created_at DESC, s.id DESC";

    private final JdbcTemplate jdbc;

    MerchantOrderService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Map<String, Object>> orders() {
        long merchantId = TenantContext.requireMerchantId();
        List<Map<String, Object>> orders = jdbc.queryForList(
                SELECT_ORDER + ORDER_BY_STABLE + " LIMIT ?",
                merchantId, LEGACY_LIST_CAP);
        attachItemsBatch(orders, merchantId);
        return orders;
    }

    MerchantOrderPage ordersPage(Integer page, Integer pageSize) {
        long merchantId = TenantContext.requireMerchantId();
        int resolvedPage = page == null ? 1 : Math.max(1, page);
        int resolvedPageSize = pageSize == null
                ? DEFAULT_PAGE_SIZE
                : Math.min(MAX_PAGE_SIZE, Math.max(1, pageSize));

        Long totalCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM trade_sub_order WHERE merchant_id = ?",
                Long.class, merchantId);
        long total = totalCount == null ? 0L : totalCount;
        int totalPages = total == 0 ? 0 : (int) ((total + resolvedPageSize - 1) / resolvedPageSize);
        long offset = (long) (resolvedPage - 1) * resolvedPageSize;

        if (total == 0 || offset >= total) {
            return new MerchantOrderPage(List.of(), resolvedPage, resolvedPageSize, total, totalPages, false);
        }

        List<Map<String, Object>> orders = jdbc.queryForList(
                SELECT_ORDER + ORDER_BY_STABLE + " LIMIT ? OFFSET ?",
                merchantId, resolvedPageSize, offset);
        attachItemsBatch(orders, merchantId);

        boolean hasMore = offset + orders.size() < total;
        return new MerchantOrderPage(orders, resolvedPage, resolvedPageSize, total, totalPages, hasMore);
    }

    Map<String, Object> detail(String subOrderNo) {
        long merchantId = TenantContext.requireMerchantId();
        List<Map<String, Object>> rows = jdbc.queryForList(
                SELECT_ORDER + " AND s.sub_order_no = ?", merchantId, subOrderNo);
        if (rows.isEmpty()) {
            throw new BusinessException("TR40410", "商家子订单不存在");
        }
        Map<String, Object> order = rows.getFirst();
        attachItemsBatch(List.of(order), merchantId);
        return order;
    }

    private void attachItemsBatch(List<Map<String, Object>> orders, long merchantId) {
        if (orders.isEmpty()) {
            return;
        }
        Map<Long, List<Map<String, Object>>> itemsBySubOrderId = new LinkedHashMap<>(orders.size() * 2);
        List<Object> params = new ArrayList<>(orders.size() + 1);
        for (Map<String, Object> order : orders) {
            long subOrderId = ((Number) order.remove("id")).longValue();
            List<Map<String, Object>> bucket = new ArrayList<>();
            order.put("items", bucket);
            itemsBySubOrderId.put(subOrderId, bucket);
            params.add(subOrderId);
        }
        params.add(merchantId);

        String placeholders = String.join(",", Collections.nCopies(itemsBySubOrderId.size(), "?"));
        String sql = """
                SELECT i.sub_order_id AS sub_order_id, i.id, i.spu_id AS spuId, i.sku_id AS skuId, i.title,
                       i.cover_url AS coverUrl, i.sku_snapshot AS skuSnapshot,
                       i.quantity, i.unit_price AS unitPrice,
                       i.discount_amount AS discountAmount, i.payable_amount AS payableAmount,
                       i.aftersale_qty AS aftersaleQty
                FROM trade_order_item i
                JOIN trade_sub_order owner ON owner.id = i.sub_order_id
                WHERE i.sub_order_id IN (%s) AND owner.merchant_id = ?
                ORDER BY i.sub_order_id, i.id
                """.formatted(placeholders);

        List<Map<String, Object>> itemRows = jdbc.queryForList(sql, params.toArray());
        for (Map<String, Object> item : itemRows) {
            Object rawSubId = item.remove("sub_order_id");
            if (rawSubId == null) {
                rawSubId = item.remove("SUB_ORDER_ID");
            }
            if (rawSubId instanceof Number number) {
                List<Map<String, Object>> bucket = itemsBySubOrderId.get(number.longValue());
                if (bucket != null) {
                    bucket.add(item);
                }
            }
        }
    }

    record MerchantOrderPage(
            List<Map<String, Object>> items,
            int page,
            int pageSize,
            long total,
            int totalPages,
            boolean hasMore
    ) {}
}
