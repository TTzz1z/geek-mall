package com.geekmall.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.InternalServiceAccess;
import com.geekmall.common.security.TenantContext;
import com.geekmall.common.web.InternalRestClient;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
class FulfillmentController {
    private static final Logger log = LoggerFactory.getLogger(FulfillmentController.class);
    private final JdbcTemplate jdbc;
    private final String internalKey;
    private final InternalServiceAccess.Verifier internalAccess;
    private final RestClient aftersaleClient;
    private final ObjectMapper mapper;

    FulfillmentController(JdbcTemplate jdbc,
                          @Value("${geek.internal-key}") String internalKey,
                          @Value("${geek.aftersale-service-url:http://localhost:9008}") String aftersaleUrl,
                          ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.internalKey = internalKey;
        this.internalAccess = InternalServiceAccess.verifier(internalKey);
        this.aftersaleClient = InternalRestClient.create(aftersaleUrl);
        this.mapper = mapper;
    }

    @PostMapping("/internal/fulfillments")
    @Transactional
    ApiResponse<Map<String, Object>> create(@RequestHeader("X-Internal-Key") String key, @Valid @RequestBody Create b, HttpServletRequest r) {
        internal(key);
        validateNoDuplicateOrderItems(b.items());
        List<CanonicalItem> requestedItems = canonicalize(b.items());
        var old = jdbc.queryForList("""
                SELECT id, fulfillment_no AS fulfillmentNo, user_id AS userId, status
                FROM inventory_fulfillment
                WHERE order_no=? AND merchant_id=? AND warehouse_id=?
                """, b.orderNo(), b.merchantId(), b.warehouseId());
        if (!old.isEmpty()) {
            Map<String, Object> replay = replayOrReject(old.getFirst(), b.userId(), requestedItems);
            log.info("inventory.fulfillment.created orderNo={} fulfillmentNo={} merchantId={} warehouseId={} replay=true requestId={}",
                    b.orderNo(), replay.get("fulfillmentNo"), b.merchantId(), b.warehouseId(), MDC.get("request_id"));
            return ok(replay, r);
        }
        verifyDeductedReservationsMatch(b);

        long id = DistributedId.next();
        String no = "FF" + id;
        try {
            jdbc.update("INSERT INTO inventory_fulfillment(id,fulfillment_no,order_no,user_id,merchant_id,warehouse_id,status,created_at,updated_at) VALUES(?,?,?,?,?,?,'PICKING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                    id, no, b.orderNo(), b.userId(), b.merchantId(), b.warehouseId());
        } catch (DuplicateKeyException duplicate) {
            var existing = jdbc.queryForList("""
                    SELECT id, fulfillment_no AS fulfillmentNo, user_id AS userId, status
                    FROM inventory_fulfillment
                    WHERE order_no=? AND merchant_id=? AND warehouse_id=? FOR UPDATE
                    """, b.orderNo(), b.merchantId(), b.warehouseId());
            if (existing.isEmpty()) {
                throw duplicate;
            }
            return ok(replayOrReject(existing.getFirst(), b.userId(), requestedItems), r);
        }
        for (Item i : b.items()) {
            jdbc.update("INSERT INTO inventory_fulfillment_item(id,fulfillment_id,order_item_id,sku_id,quantity) VALUES(?,?,?,?,?)",
                    DistributedId.next(), id, i.orderItemId(), i.skuId(), i.quantity());
        }
        log.info("inventory.fulfillment.created orderNo={} fulfillmentNo={} merchantId={} warehouseId={} replay=false requestId={}",
                b.orderNo(), no, b.merchantId(), b.warehouseId(), MDC.get("request_id"));
        return ok(Map.of("fulfillmentNo", no, "status", "PICKING", "idempotentReplay", false), r);
    }

    @GetMapping("/admin/fulfillments")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    ApiResponse<List<Map<String, Object>>> adminList(HttpServletRequest r) {
        return ok(jdbc.queryForList("""
                SELECT f.fulfillment_no AS fulfillmentNo,
                       f.order_no AS orderNo,
                       f.user_id AS userId,
                       f.merchant_id AS merchantId,
                       f.warehouse_id AS warehouseId,
                       f.status,
                       f.created_at AS createdAt,
                       (SELECT p.carrier_code FROM inventory_package p
                         WHERE p.fulfillment_id=f.id
                         ORDER BY p.created_at DESC LIMIT 1) AS carrierCode
                FROM inventory_fulfillment f
                ORDER BY f.created_at DESC
                LIMIT 100
                """), r);
    }

    @GetMapping("/admin/fulfillments/{no}")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    ApiResponse<Map<String, Object>> adminDetail(@PathVariable String no, HttpServletRequest r) {
        var rows = jdbc.queryForList("""
                SELECT id,
                       fulfillment_no AS fulfillmentNo,
                       order_no AS orderNo,
                       user_id AS userId,
                       merchant_id AS merchantId,
                       warehouse_id AS warehouseId,
                       status,
                       created_at AS createdAt
                FROM inventory_fulfillment
                WHERE fulfillment_no=?
                """, no);
        if (rows.isEmpty()) throw new BusinessException("FL40402", "履约单不存在");
        var d = rows.getFirst();
        long fulfillmentId = ((Number) d.get("id")).longValue();
        d.put("items", jdbc.queryForList(
                "SELECT order_item_id AS orderItemId,sku_id AS skuId,quantity,shipped_qty AS shippedQty FROM inventory_fulfillment_item WHERE fulfillment_id=? ORDER BY id",
                fulfillmentId));
        d.put("packages", jdbc.queryForList(
                "SELECT package_no AS packageNo,carrier_code AS carrierCode,tracking_no AS trackingNo,status,shipped_at AS shippedAt FROM inventory_package WHERE fulfillment_id=? ORDER BY id",
                fulfillmentId));
        d.remove("id");
        return ok(d, r);
    }

    @PostMapping("/admin/fulfillments/{no}/force-split-ship")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    @Transactional
    ApiResponse<Map<String, Object>> forceSplitShip(@PathVariable String no, @Valid @RequestBody Ship b, HttpServletRequest r) {
        var rows = jdbc.queryForList("SELECT * FROM inventory_fulfillment WHERE fulfillment_no=? FOR UPDATE", no);
        if (rows.isEmpty()) throw new BusinessException("FL40402", "履约单不存在");
        Map<String, Object> f = rows.getFirst();
        if (Set.of("SHIPPED", "COMPLETED").contains(String.valueOf(f.get("status")))) {
            throw new BusinessException("FL40901", "当前履约单不可发货");
        }
        long fulfillmentId = ((Number) f.get("id")).longValue();
        for (ShipLine line : b.lines()) {
            int changed = jdbc.update(
                    "UPDATE inventory_fulfillment_item SET shipped_qty=shipped_qty+? WHERE fulfillment_id=? AND order_item_id=? AND shipped_qty+?<=quantity",
                    line.quantity(), fulfillmentId, line.orderItemId(), line.quantity());
            if (changed == 0) throw new BusinessException("FL40902", "发货数量超过可发数量");
        }
        long id = DistributedId.next();
        String packageNo = "PK" + id;
        jdbc.update("INSERT INTO inventory_package(id,package_no,fulfillment_id,carrier_code,tracking_no,status,shipped_at,created_at) VALUES(?,?,?,?,?,'SHIPPED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                id, packageNo, fulfillmentId, b.carrierCode(), b.trackingNo());
        track(id, "SHIPPED", "运营强制拆单发货");
        boolean allShipped = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT COUNT(*)=0 FROM inventory_fulfillment_item WHERE fulfillment_id=? AND shipped_qty<quantity", Boolean.class, fulfillmentId));
        String status = allShipped ? "SHIPPED" : "PARTIAL_SHIPPED";
        jdbc.update("UPDATE inventory_fulfillment SET status=?,updated_at=CURRENT_TIMESTAMP WHERE id=?", status, fulfillmentId);
        if (allShipped) {
            notifyIfOrderReady(String.valueOf(f.get("order_no")), "SHIPPED");
        }
        log.info("inventory.fulfillment.shipped orderNo={} fulfillmentNo={} packageNo={} status={} mode=force_split requestId={}",
                f.get("order_no"), no, packageNo, status, MDC.get("request_id"));
        return ok(Map.of("packageNo", packageNo, "status", status), r);
    }

    @GetMapping("/merchant/fulfillments")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<List<Map<String, Object>>> list(HttpServletRequest r) {
        return ok(jdbc.queryForList(
                """
                SELECT f.fulfillment_no AS fulfillmentNo,f.order_no AS orderNo,f.warehouse_id AS warehouseId,f.status,f.created_at AS createdAt,
                       (SELECT p.carrier_code FROM inventory_package p WHERE p.fulfillment_id=f.id ORDER BY p.created_at DESC LIMIT 1) AS carrierCode
                FROM inventory_fulfillment f
                WHERE f.merchant_id=?
                ORDER BY f.created_at DESC
                """,
                TenantContext.requireMerchantId()), r);
    }

    @GetMapping("/merchant/fulfillments/{no}")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<Map<String, Object>> detail(@PathVariable String no, HttpServletRequest r) {
        long merchant = TenantContext.requireMerchantId();
        var rows = jdbc.queryForList(
                "SELECT id,fulfillment_no AS fulfillmentNo,order_no AS orderNo,warehouse_id AS warehouseId,status,created_at AS createdAt FROM inventory_fulfillment WHERE fulfillment_no=? AND merchant_id=?",
                no, merchant);
        if (rows.isEmpty()) throw new BusinessException("FL40402", "履约单不存在");
        var d = rows.getFirst();
        long fulfillmentId = ((Number) d.get("id")).longValue();
        d.put("items", jdbc.queryForList(
                "SELECT order_item_id AS orderItemId,sku_id AS skuId,quantity,shipped_qty AS shippedQty FROM inventory_fulfillment_item WHERE fulfillment_id=? ORDER BY id",
                fulfillmentId));
        d.put("packages", jdbc.queryForList(
                "SELECT package_no AS packageNo,carrier_code AS carrierCode,tracking_no AS trackingNo,status,shipped_at AS shippedAt FROM inventory_package WHERE fulfillment_id=? ORDER BY id",
                fulfillmentId));
        d.remove("id");
        return ok(d, r);
    }

    @PostMapping("/merchant/fulfillments/{no}/ship")
    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional
    ApiResponse<Map<String, Object>> ship(@PathVariable String no, @Valid @RequestBody Ship b, HttpServletRequest r) {
        long merchant = TenantContext.requireMerchantId();
        var rows = jdbc.queryForList("SELECT * FROM inventory_fulfillment WHERE fulfillment_no=? AND merchant_id=? FOR UPDATE", no, merchant);
        if (rows.isEmpty()) throw new BusinessException("FL40402", "履约单不存在");
        Map<String, Object> f = rows.getFirst();
        if (Set.of("SHIPPED", "COMPLETED").contains(String.valueOf(f.get("status")))) {
            throw new BusinessException("FL40901", "当前履约单不可发货");
        }
        long fulfillmentId = ((Number) f.get("id")).longValue();
        for (ShipLine line : b.lines()) {
            int changed = jdbc.update(
                    "UPDATE inventory_fulfillment_item SET shipped_qty=shipped_qty+? WHERE fulfillment_id=? AND order_item_id=? AND shipped_qty+?<=quantity",
                    line.quantity(), fulfillmentId, line.orderItemId(), line.quantity());
            if (changed == 0) throw new BusinessException("FL40902", "发货数量超过可发数量");
        }
        long id = DistributedId.next();
        String packageNo = "PK" + id;
        jdbc.update("INSERT INTO inventory_package(id,package_no,fulfillment_id,carrier_code,tracking_no,status,shipped_at,created_at) VALUES(?,?,?,?,?,'SHIPPED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                id, packageNo, fulfillmentId, b.carrierCode(), b.trackingNo());
        track(id, "SHIPPED", "商家已发货，等待揽收");
        boolean allShipped = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT COUNT(*)=0 FROM inventory_fulfillment_item WHERE fulfillment_id=? AND shipped_qty<quantity", Boolean.class, fulfillmentId));
        String status = allShipped ? "SHIPPED" : "PARTIAL_SHIPPED";
        jdbc.update("UPDATE inventory_fulfillment SET status=?,updated_at=CURRENT_TIMESTAMP WHERE id=?", status, fulfillmentId);
        if (allShipped) {
            notifyIfOrderReady(String.valueOf(f.get("order_no")), "SHIPPED");
        }
        log.info("inventory.fulfillment.shipped orderNo={} fulfillmentNo={} packageNo={} status={} mode=merchant requestId={}",
                f.get("order_no"), no, packageNo, status, MDC.get("request_id"));
        return ok(Map.of("packageNo", packageNo, "status", status), r);
    }

    @PostMapping("/warehouse/fulfillments/{no}/receive-return")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<Map<String, Object>> warehouseReceive(@PathVariable String no, @RequestParam String aftersaleNo,
                                                      @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        long merchant = TenantContext.requireMerchantId();
        var rows = jdbc.queryForList(
                "SELECT id, order_no AS orderNo, merchant_id AS merchantId FROM inventory_fulfillment WHERE fulfillment_no=? AND merchant_id=?",
                no, merchant);
        if (rows.isEmpty()) throw new BusinessException("FL40402", "履约单不存在");
        var f = rows.getFirst();
        long fulfillmentId = ((Number) f.get("id")).longValue();
        String orderNo = String.valueOf(f.get("orderNo"));
        long merchantId = ((Number) f.get("merchantId")).longValue();
        long operatorId = p != null ? p.userId() : 0L;

        var itemRows = jdbc.queryForList(
                "SELECT order_item_id AS orderItemId, sku_id AS skuId, quantity, shipped_qty AS shippedQty FROM inventory_fulfillment_item WHERE fulfillment_id=? ORDER BY id",
                fulfillmentId);
        var totalRows = jdbc.queryForList("""
                SELECT fi.order_item_id AS orderItemId, COALESCE(SUM(fi.shipped_qty), 0) AS totalShippedQty
                FROM inventory_fulfillment_item fi
                JOIN inventory_fulfillment ff ON ff.id = fi.fulfillment_id
                WHERE ff.order_no=? AND ff.merchant_id=?
                GROUP BY fi.order_item_id
                """, orderNo, merchantId);
        Map<Long, Integer> totalShippedByItem = new HashMap<>();
        for (var tr : totalRows) {
            totalShippedByItem.put(((Number) tr.get("orderItemId")).longValue(), ((Number) tr.get("totalShippedQty")).intValue());
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (var item : itemRows) {
            long orderItemId = ((Number) item.get("orderItemId")).longValue();
            long skuId = ((Number) item.get("skuId")).longValue();
            int quantity = ((Number) item.get("quantity")).intValue();
            int shippedQty = ((Number) item.get("shippedQty")).intValue();
            int merchantTotalShippedQty = totalShippedByItem.getOrDefault(orderItemId, shippedQty);
            items.add(Map.of(
                    "orderItemId", orderItemId,
                    "skuId", skuId,
                    "quantity", quantity,
                    "shippedQty", shippedQty,
                    "merchantTotalShippedQty", merchantTotalShippedQty
            ));
        }

        Map<String, Object> body = Map.of(
                "fulfillmentNo", no,
                "merchantId", merchantId,
                "orderNo", orderNo,
                "operatorId", operatorId,
                "items", items
        );

        try {
            aftersaleClient.post().uri("/api/v1/internal/aftersales/{no}/warehouse-receive", aftersaleNo)
                    .header("X-Internal-Key", internalKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientResponseException e) {
            throw parseRemoteException(e);
        } catch (Exception e) {
            throw new BusinessException("FL50301", "售后仓审联动失败");
        }
        log.info("inventory.fulfillment.warehouse_received orderNo={} fulfillmentNo={} aftersaleNo={} requestId={}",
                orderNo, no, aftersaleNo, MDC.get("request_id"));
        return ok(Map.of("fulfillmentNo", no, "aftersaleNo", aftersaleNo, "warehouseStatus", "RECEIVED"), r);
    }

    @GetMapping("/logistics/orders/{orderNo}/fulfillments")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<List<Map<String, Object>>> buyerOrderFulfillments(@PathVariable String orderNo,
                                                                  @AuthenticationPrincipal AuthPrincipal p,
                                                                  HttpServletRequest r) {
        var fulfillments = jdbc.queryForList("""
                SELECT id,
                       fulfillment_no AS fulfillmentNo,
                       order_no AS orderNo,
                       merchant_id AS merchantId,
                       warehouse_id AS warehouseId,
                       status,
                       created_at AS createdAt
                FROM inventory_fulfillment
                WHERE order_no=? AND user_id=?
                ORDER BY id
                """, orderNo, p.userId());
        for (var f : fulfillments) {
            long fulfillmentId = ((Number) f.get("id")).longValue();
            f.put("items", jdbc.queryForList(
                    "SELECT order_item_id AS orderItemId,sku_id AS skuId,quantity,shipped_qty AS shippedQty FROM inventory_fulfillment_item WHERE fulfillment_id=? ORDER BY id",
                    fulfillmentId));
            var packages = jdbc.queryForList(
                    "SELECT id,package_no AS packageNo,carrier_code AS carrierCode,tracking_no AS trackingNo,status,shipped_at AS shippedAt,received_at AS receivedAt FROM inventory_package WHERE fulfillment_id=? ORDER BY id",
                    fulfillmentId);
            for (var pkg : packages) {
                pkg.put("tracks", jdbc.queryForList(
                        "SELECT node_code AS nodeCode,detail,occurred_at AS occurredAt FROM inventory_logistics_track WHERE package_id=? ORDER BY occurred_at,id",
                        pkg.get("id")));
                pkg.remove("id");
            }
            f.put("packages", packages);
            f.remove("id");
        }
        return ok(fulfillments, r);
    }

    @GetMapping("/logistics/packages/{no}")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<Map<String, Object>> packageDetail(@PathVariable String no, @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        var rows = jdbc.queryForList(
                "SELECT p.id,p.package_no AS packageNo,p.carrier_code AS carrierCode,p.tracking_no AS trackingNo,p.status,p.shipped_at AS shippedAt,p.received_at AS receivedAt,f.order_no AS orderNo FROM inventory_package p JOIN inventory_fulfillment f ON f.id=p.fulfillment_id WHERE p.package_no=? AND f.user_id=?",
                no, p.userId());
        if (rows.isEmpty()) throw new BusinessException("FL40401", "物流包裹不存在");
        var d = rows.getFirst();
        d.put("tracks", jdbc.queryForList(
                "SELECT node_code AS nodeCode,detail,occurred_at AS occurredAt FROM inventory_logistics_track WHERE package_id=? ORDER BY occurred_at",
                d.get("id")));
        d.remove("id");
        return ok(d, r);
    }

    @PostMapping("/logistics/packages/{no}/receive")
    @PreAuthorize("hasRole('USER')")
    @Transactional
    ApiResponse<Map<String, Object>> receive(@PathVariable String no, @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        var rows = jdbc.queryForList(
                "SELECT p.id,p.status,f.id AS fulfillmentId,f.order_no AS orderNo FROM inventory_package p JOIN inventory_fulfillment f ON f.id=p.fulfillment_id WHERE p.package_no=? AND f.user_id=? FOR UPDATE",
                no, p.userId());
        if (rows.isEmpty()) throw new BusinessException("FL40401", "物流包裹不存在");
        var row = rows.getFirst();
        if ("RECEIVED".equals(row.get("status"))) return ok(Map.of("packageNo", no, "idempotentReplay", true), r);
        jdbc.update("UPDATE inventory_package SET status='RECEIVED',received_at=CURRENT_TIMESTAMP WHERE id=?", row.get("id"));
        track(((Number) row.get("id")).longValue(), "RECEIVED", "用户确认收货");
        long fulfillmentId = ((Number) row.get("fulfillmentId")).longValue();
        boolean allReceived = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT COUNT(*)=0 FROM inventory_package p JOIN inventory_fulfillment f ON f.id=p.fulfillment_id
                WHERE p.fulfillment_id=? AND (p.status<>'RECEIVED' OR f.status NOT IN ('SHIPPED','COMPLETED'))
                """, Boolean.class, fulfillmentId));
        if (allReceived) {
            jdbc.update("UPDATE inventory_fulfillment SET status='COMPLETED',updated_at=CURRENT_TIMESTAMP WHERE id=?", fulfillmentId);
            notifyIfOrderReady(String.valueOf(row.get("orderNo")), "COMPLETED");
        }
        return ok(Map.of("packageNo", no, "status", "RECEIVED", "idempotentReplay", false), r);
    }

    private static void validateNoDuplicateOrderItems(List<Item> items) {
        Set<Long> seenOrderItemIds = new HashSet<>();
        for (Item item : items) {
            if (!seenOrderItemIds.add(item.orderItemId())) {
                throw new BusinessException("FL40001", "履约明细存在重复订单行");
            }
        }
    }

    private static List<CanonicalItem> canonicalize(List<Item> items) {
        return items.stream()
                .map(i -> new CanonicalItem(i.orderItemId(), i.skuId(), i.quantity()))
                .sorted(Comparator.comparingLong(CanonicalItem::orderItemId).thenComparingLong(CanonicalItem::skuId))
                .toList();
    }

    private Map<String, Object> replayOrReject(Map<String, Object> row, long userId, List<CanonicalItem> requestedItems) {
        long existingId = ((Number) row.get("id")).longValue();
        long existingUserId = ((Number) row.get("userId")).longValue();
        List<CanonicalItem> existingItems = jdbc.query("""
                SELECT order_item_id, sku_id, quantity
                FROM inventory_fulfillment_item
                WHERE fulfillment_id=?
                ORDER BY order_item_id, sku_id
                FOR UPDATE
                """,
                (rs, rowNum) -> new CanonicalItem(rs.getLong("order_item_id"), rs.getLong("sku_id"), rs.getInt("quantity")),
                existingId);
        if (existingUserId != userId || !existingItems.equals(requestedItems)) {
            throw new BusinessException("FL40903", "重复创建履约单明细或归属不一致");
        }
        return Map.of(
                "fulfillmentNo", String.valueOf(row.get("fulfillmentNo")),
                "status", String.valueOf(row.get("status")),
                "idempotentReplay", true
        );
    }

    private void verifyDeductedReservationsMatch(Create b) {
        var allOrderReservations = jdbc.queryForList("""
                SELECT merchant_id AS merchantId, warehouse_id AS warehouseId, sku_id AS skuId, quantity, status
                FROM inventory_stock_reservation
                WHERE order_no=?
                """, b.orderNo());
        if (allOrderReservations.isEmpty()) {
            return;
        }
        Map<Long, Integer> deductedBySku = new LinkedHashMap<>();
        for (var row : allOrderReservations) {
            long merchantId = ((Number) row.get("merchantId")).longValue();
            long warehouseId = ((Number) row.get("warehouseId")).longValue();
            if (merchantId == b.merchantId() && warehouseId == b.warehouseId()) {
                if (!"DEDUCTED".equals(String.valueOf(row.get("status")))) {
                    throw new BusinessException("FL40904", "履约明细与已扣减库存不一致");
                }
                long skuId = ((Number) row.get("skuId")).longValue();
                int qty = ((Number) row.get("quantity")).intValue();
                deductedBySku.merge(skuId, qty, Integer::sum);
            }
        }
        if (deductedBySku.isEmpty()) {
            throw new BusinessException("FL40904", "履约明细与已扣减库存不一致");
        }
        Map<Long, Integer> requestedBySku = new LinkedHashMap<>();
        for (Item i : b.items()) {
            requestedBySku.merge(i.skuId(), i.quantity(), Integer::sum);
        }
        if (!deductedBySku.equals(requestedBySku)) {
            throw new BusinessException("FL40904", "履约明细与已扣减库存不一致");
        }
    }

    private BusinessException parseRemoteException(RestClientResponseException e) {
        try {
            JsonNode n = mapper.readTree(e.getResponseBodyAsString());
            String code = n.path("code").asText("");
            String message = n.path("message").asText("");
            if (!code.isBlank()) {
                return new BusinessException(code, message.isBlank() ? "售后仓审联动失败" : message);
            }
        } catch (Exception ignored) {
        }
        int status = e.getStatusCode().value();
        String fallbackCode = status == 403 ? "FL40301" : status == 404 ? "FL40403" : status == 409 ? "FL40905" : "FL50301";
        return new BusinessException(fallbackCode, "售后仓审联动失败");
    }

    private void notifyIfOrderReady(String orderNo, String status) {
        var states = jdbc.queryForList("""
                SELECT status FROM inventory_fulfillment WHERE order_no=? ORDER BY id FOR UPDATE
                """, String.class, orderNo);
        if (states.isEmpty()) return;
        Integer expectedGroups = jdbc.queryForObject("""
                SELECT COUNT(*) FROM (
                    SELECT DISTINCT merchant_id, warehouse_id
                    FROM inventory_stock_reservation
                    WHERE order_no=? AND status='DEDUCTED'
                ) g
                """, Integer.class, orderNo);
        if (expectedGroups != null && expectedGroups > 0 && states.size() < expectedGroups) return;
        Set<String> accepted = "SHIPPED".equals(status) ? Set.of("SHIPPED", "COMPLETED") : Set.of("COMPLETED");
        if (!accepted.containsAll(states)) return;
        notifyTradeOrder(orderNo, status);
    }

    private void notifyTradeOrder(String orderNo, String status) {
        String eventId = UUID.randomUUID().toString();
        String type = "inventory.fulfillment.status-changed.v1";
        try {
            String payload = mapper.writeValueAsString(Map.of("eventId", eventId, "eventType", type,
                    "occurredAt", Instant.now().toString(), "producer", "geek-inventory-fulfillment",
                    "aggregateId", orderNo, "version", 1, "payload", Map.of("orderNo", orderNo, "status", status)));
            jdbc.update("""
                    INSERT INTO event_outbox(id,event_id,aggregate_type,aggregate_id,event_type,payload_json,status,created_at)
                    VALUES(?,?,'TRADE_ORDER',?,?,?,'PENDING',CURRENT_TIMESTAMP)
                    """, DistributedId.next(), eventId, orderNo, type, payload);
            log.info("inventory.fulfillment.outbox_enqueued orderNo={} eventId={} eventType={} status={} requestId={}",
                    orderNo, eventId, type, status, MDC.get("request_id"));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void track(long id, String node, String detail) {
        jdbc.update("INSERT INTO inventory_logistics_track(id,package_id,node_code,detail,occurred_at,created_at) VALUES(?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                DistributedId.next(), id, node, detail);
    }

    private void internal(String key) {
        internalAccess.require(key);
    }

    private static <T> ApiResponse<T> ok(T d, HttpServletRequest r) {
        return ApiResponse.success(d, String.valueOf(r.getAttribute("requestId")));
    }

    private record CanonicalItem(long orderItemId, long skuId, int quantity) {}

    record Item(@NotNull Long orderItemId, @NotNull Long skuId, @Min(1) int quantity) {}

    record Create(@NotBlank String orderNo, @NotNull Long userId, @NotNull Long merchantId, @NotNull Long warehouseId,
                  @NotEmpty List<@Valid Item> items) {}

    record ShipLine(@NotNull Long orderItemId, @Min(1) int quantity) {}

    record Ship(@NotBlank String carrierCode, @NotBlank String trackingNo, @NotEmpty List<@Valid ShipLine> lines) {}
}
