package com.geekmall.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
class OrderService {
    private static final Logger log = LoggerFactory.getLogger(OrderService.class);
    private static final Set<String> RESERVING_STATUSES = Set.of("RESERVING", "RESERVATION_RETRY");
    private static final Set<String> CANCELLABLE_STATUSES = Set.of("PENDING_PAYMENT", "RESERVING", "RESERVATION_RETRY");
    private static final Set<String> REFUNDABLE_STATUSES = Set.of("PAID", "PARTIAL_SHIPPED", "SHIPPED", "COMPLETED");

    private static final String SELECT_ORDER_COLUMNS = """
            SELECT id, order_no AS orderNo, user_id,
                   total_amount AS totalAmount, discount_amount AS discountAmount,
                   freight_amount AS freightAmount, payable_amount AS payableAmount,
                   paid_amount AS paidAmount, status, inventory_status AS inventoryStatus,
                   checkout_token, created_at AS createdAt, updated_at AS updatedAt,
                   paid_at AS paidAt, closed_at AS closedAt
            FROM trade_order
            """;

    private final JdbcTemplate jdbc;
    private final CheckoutService checkout;
    private final InventoryClient inventory;
    private final TradeEventStore events;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final long timeoutSeconds;
    private final MarketingClient marketing;
    private final MemberClient member;
    private final TradeTasks tasks;

    OrderService(
            JdbcTemplate jdbc,
            CheckoutService checkout,
            InventoryClient inventory,
            TradeEventStore events,
            ObjectMapper mapper,
            PlatformTransactionManager manager,
            MarketingClient marketing,
            MemberClient member,
            TradeTasks tasks,
            @Value("${geek.order-timeout-seconds:1800}") long timeoutSeconds) {
        this.jdbc = jdbc;
        this.checkout = checkout;
        this.inventory = inventory;
        this.events = events;
        this.mapper = mapper;
        this.tx = new TransactionTemplate(manager);
        this.marketing = marketing;
        this.member = member;
        this.tasks = tasks;
        this.timeoutSeconds = timeoutSeconds;
    }

    Map<String, Object> create(long userId, OrderController.CreateOrder request, String key) {
        if (key == null || key.isBlank()) {
            throw new BusinessException("TR40004", "提交订单必须携带 Idempotency-Key");
        }
        Prepared prepared = tx.execute(status -> prepare(userId, request, key, hash(request)));
        log.info("trade.order.create orderNo={} requestId={} replay={}",
                prepared.orderNo(), MDC.get("request_id"), prepared.replay());
        if (!prepared.replay()) {
            executeInitialReservation(prepared);
        }
        return detail(userId, prepared.orderNo());
    }

    private void executeInitialReservation(Prepared prepared) {
        long taskId = jdbc.queryForObject("""
                SELECT id FROM trade_compensation_task WHERE task_type='RESERVE_STOCK' AND business_no=?
                """, Long.class, prepared.orderNo());
        String token = tasks.claim(taskId);
        if (token == null) {
            return;
        }
        try {
            reserveAndActivate(prepared, taskId, token);
            tasks.finish(taskId, token, "SUCCESS", null);
            log.info("trade.order.reserved orderNo={} requestId={} taskId={}",
                    prepared.orderNo(), MDC.get("request_id"), taskId);
        } catch (BusinessException e) {
            if (e.code().contains("409")) {
                tx.executeWithoutResult(status -> {
                    if (tasks.owns(taskId, token)) {
                        failStock(prepared.orderId(), prepared.orderNo(), e.getMessage());
                    }
                });
                tasks.finish(taskId, token, "SUCCESS", null);
                log.warn("trade.order.reserve_failed orderNo={} requestId={} code={}",
                        prepared.orderNo(), MDC.get("request_id"), e.code());
                throw e;
            }
            tx.executeWithoutResult(status -> {
                if (tasks.owns(taskId, token)) {
                    jdbc.update("""
                            UPDATE trade_order
                            SET status='RESERVATION_RETRY', updated_at=CURRENT_TIMESTAMP
                            WHERE order_no=? AND status='RESERVING'
                            """, prepared.orderNo());
                }
            });
            log.warn("trade.order.reserve_retry orderNo={} requestId={} code={}",
                    prepared.orderNo(), MDC.get("request_id"), e.code());
        } finally {
            releaseReservationLease(taskId, token);
        }
    }

    private void releaseReservationLease(long taskId, String token) {
        jdbc.update("""
                UPDATE trade_compensation_task
                SET status='RETRY', lease_token=NULL, lease_until=NULL,
                    next_retry_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND lease_token=?
                """, taskId, token);
    }

    private Prepared prepare(long userId, OrderController.CreateOrder request, String key, String requestHash) {
        Map<String, Object> existing = idempotency(key, userId);
        if (existing != null) {
            if (!requestHash.equals(existing.get("request_hash"))) {
                throw new BusinessException("TR40905", "Idempotency-Key 已用于不同订单请求");
            }
            return existingPrepared(String.valueOf(existing.get("result_ref")));
        }

        Map<String, Object> snapshot = lockAndValidateSnapshot(userId, request);
        CheckoutPayload payload = checkout.payload(String.valueOf(snapshot.get("snapshot_json")));
        if (request.addressId() != null && !Objects.equals(request.addressId(), payload.address().addressId())) {
            throw new BusinessException("TR40906", "收货地址与结算快照不一致");
        }
        if (snapshot.get("result_order_no") != null) {
            String existingOrderNo = String.valueOf(snapshot.get("result_order_no"));
            insertIdempotency(key, userId, requestHash, existingOrderNo);
            return existingPrepared(existingOrderNo);
        }

        long orderId = DistributedId.next();
        String orderNo = "GM" + orderId;
        insertIdempotency(key, userId, requestHash, orderNo);
        markSnapshotConsumed(snapshot.get("id"), orderNo);
        insertOrder(orderId, orderNo, userId, payload, request.checkoutToken(), snapshot);

        Map<Long, Long> subIdsByShop = insertSubOrders(orderId, orderNo, payload, request.remarkByShop());
        insertOrderItems(orderId, payload.items(), subIdsByShop);
        insertOrderDiscounts(orderId, payload.promotionLines());
        insertOrderAddress(orderId, payload.address());
        insertDiscountReservationIfNeeded(orderId, payload);

        tasks.enqueue("RESERVE_STOCK", orderNo);
        log(orderId, null, "RESERVING", "USER", userId, "订单快照已创建，等待库存预占");
        return new Prepared(orderId, orderNo, payload, false);
    }

    private Map<String, Object> lockAndValidateSnapshot(long userId, OrderController.CreateOrder request) {
        Map<String, Object> snapshot = jdbc.queryForMap("""
                SELECT id, snapshot_json, status, result_order_no, expires_at,
                       preview_id, actor_key, session_key, ai_turn_id, exposure_id
                FROM trade_checkout_snapshot
                WHERE checkout_token=? AND user_id=?
                FOR UPDATE
                """, request.checkoutToken(), userId);
        Timestamp expiresAt = (Timestamp) snapshot.get("expires_at");
        if (expiresAt.toInstant().isBefore(Instant.now())) {
            throw new BusinessException("TR40904", "结算凭证已过期，请重新结算");
        }
        return snapshot;
    }

    private void markSnapshotConsumed(Object snapshotId, String orderNo) {
        jdbc.update("""
                UPDATE trade_checkout_snapshot
                SET status='CONSUMED', result_order_no=?, consumed_at=CURRENT_TIMESTAMP
                WHERE id=?
                """, orderNo, snapshotId);
    }

    private void insertOrder(long orderId, String orderNo, long userId, CheckoutPayload payload, String checkoutToken,
                             Map<String, Object> snapshot) {
        jdbc.update("""
                INSERT INTO trade_order(
                    id, order_no, user_id, total_amount, discount_amount, freight_amount,
                    payable_amount, status, checkout_token, inventory_status, created_at, updated_at,
                    preview_id, actor_key, session_key, ai_turn_id, exposure_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 'RESERVING', ?, 'RESERVING', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP,
                          ?, ?, ?, ?, ?)
                """,
                orderId, orderNo, userId, payload.totalAmount(), payload.discountAmount(),
                payload.freightAmount(), payload.payableAmount(), checkoutToken, snapshot.get("preview_id"),
                snapshot.get("actor_key"), snapshot.get("session_key"), snapshot.get("ai_turn_id"),
                snapshot.get("exposure_id"));
    }

    private Map<Long, Long> insertSubOrders(
            long orderId, String orderNo, CheckoutPayload payload, Map<String, String> remarkByShop) {
        Map<Long, Long> subIdsByShop = new HashMap<>();
        int index = 1;
        for (CheckoutShopGroup group : payload.shopGroups()) {
            long subId = DistributedId.next();
            subIdsByShop.put(group.shopId(), subId);
            String subNo = orderNo + "-" + index++;
            String remark = remarkByShop == null ? null : remarkByShop.get(String.valueOf(group.shopId()));
            jdbc.update("""
                    INSERT INTO trade_sub_order(
                        id, sub_order_no, order_id, merchant_id, shop_id, shop_name,
                        total_amount, discount_amount, payable_amount, status, remark, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'RESERVING', ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    """,
                    subId, subNo, orderId, group.merchantId(), group.shopId(), group.shopName(),
                    group.totalAmount(), group.discountAmount(), group.payableAmount(), remark);
        }
        return subIdsByShop;
    }

    private void insertOrderItems(long orderId, List<CheckoutItem> items, Map<Long, Long> subIdsByShop) {
        for (CheckoutItem item : items) {
            long itemId = DistributedId.next();
            String skuJson = json(Map.of(
                    "skuId", item.skuId(),
                    "skuCode", item.skuCode(),
                    "unitPrice", item.unitPrice()));
            jdbc.update("""
                    INSERT INTO trade_order_item(
                        id, order_id, sub_order_id, spu_id, sku_id, title, cover_url, sku_snapshot,
                        quantity, unit_price, discount_amount, payable_amount, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                    """,
                    itemId, orderId, subIdsByShop.get(item.shopId()), item.spuId(), item.skuId(),
                    item.title(), item.coverUrl(), skuJson, item.quantity(),
                    item.unitPrice(), item.discountAmount(), item.payableAmount());
        }
    }

    private void insertOrderDiscounts(long orderId, List<PromotionLine> promotionLines) {
        List<PromotionLine> lines = promotionLines == null ? List.of() : promotionLines;
        for (PromotionLine line : lines) {
            jdbc.update("""
                    INSERT INTO trade_order_discount(
                        id, order_id, order_item_id, discount_type, source_id, amount, snapshot_json
                    ) VALUES (?, ?, NULL, ?, ?, ?, ?)
                    """,
                    DistributedId.next(), orderId, line.type(), line.sourceId(),
                    line.amount(), json(Map.of("label", line.label())));
        }
    }

    private void insertOrderAddress(long orderId, CheckoutAddress address) {
        jdbc.update("""
                INSERT INTO trade_order_address(order_id, address_id, receiver, mobile, region_code, detail)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                orderId, address.addressId(), address.receiver(), address.mobile(),
                address.regionCode(), address.detail());
    }

    private void insertDiscountReservationIfNeeded(long orderId, CheckoutPayload payload) {
        if (payload.discountAmount().signum() <= 0) {
            return;
        }
        jdbc.update("""
                INSERT INTO trade_discount_reservation(
                    id, order_id, source_type, source_id, amount, status, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, 'FROZEN', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """,
                DistributedId.next(), orderId, payload.discountType(),
                payload.discountSourceId(), payload.discountAmount());
    }

    private void activate(Prepared prepared, List<StockAllocation> allocations, Instant expires) {
        int changed = jdbc.update("""
                UPDATE trade_order
                SET status='PENDING_PAYMENT', inventory_status='RESERVED',
                    version=version+1, updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status IN ('RESERVING','RESERVATION_RETRY')
                """, prepared.orderId());
        if (changed == 0) {
            return;
        }
        jdbc.update("""
                UPDATE trade_sub_order SET status='PENDING_PAYMENT', updated_at=CURRENT_TIMESTAMP WHERE order_id=?
                """, prepared.orderId());
        insertFulfillmentPlans(prepared.orderId(), allocations);
        upsertPaymentTimeout(prepared.orderId(), expires);
        clearPurchasedCartItems(prepared.payload());
        log(prepared.orderId(), "RESERVING", "PENDING_PAYMENT", "SYSTEM", 0, "库存预占成功");
        events.append("TRADE_ORDER", prepared.orderNo(), "trade.order.created.v1", Map.of(
                "orderId", prepared.orderId(),
                "orderNo", prepared.orderNo(),
                "payableAmount", prepared.payload().payableAmount()));
    }

    private void insertFulfillmentPlans(long orderId, List<StockAllocation> allocations) {
        for (StockAllocation allocation : allocations) {
            Long subId = resolveSubOrderId(orderId, allocation);
            jdbc.update("""
                    INSERT IGNORE INTO trade_fulfillment_plan(
                        id, order_id, sub_order_id, warehouse_id, sku_id, quantity, status
                    ) VALUES (?, ?, ?, ?, ?, ?, 'RESERVED')
                    """,
                    DistributedId.next(), orderId, subId, allocation.warehouseId(),
                    allocation.skuId(), allocation.quantity());
        }
    }

    private Long resolveSubOrderId(long orderId, StockAllocation allocation) {
        if (allocation.merchantId() > 0) {
            return jdbc.queryForObject("""
                    SELECT i.sub_order_id
                    FROM trade_order_item i
                    JOIN trade_sub_order s ON s.id = i.sub_order_id
                    WHERE i.order_id=? AND i.sku_id=? AND s.merchant_id=?
                    LIMIT 1
                    """, Long.class, orderId, allocation.skuId(), allocation.merchantId());
        }
        return jdbc.queryForObject("""
                SELECT sub_order_id FROM trade_order_item WHERE order_id=? AND sku_id=? LIMIT 1
                """, Long.class, orderId, allocation.skuId());
    }

    private void upsertPaymentTimeout(long orderId, Instant expires) {
        jdbc.update("""
                INSERT INTO trade_order_timeout(id, order_id, timeout_type, execute_at, status, updated_at)
                VALUES (?, ?, 'PAYMENT', ?, 'PENDING', CURRENT_TIMESTAMP)
                ON DUPLICATE KEY UPDATE execute_at=VALUES(execute_at), status='PENDING', updated_at=CURRENT_TIMESTAMP
                """, DistributedId.next(), orderId, Timestamp.from(expires));
    }

    private void clearPurchasedCartItems(CheckoutPayload payload) {
        List<Long> cartIds = payload.items().stream()
                .map(CheckoutItem::cartItemId)
                .filter(id -> id > 0)
                .toList();
        if (cartIds.isEmpty()) {
            return;
        }
        String placeholders = String.join(",", Collections.nCopies(cartIds.size(), "?"));
        jdbc.update("DELETE FROM trade_cart_item WHERE id IN (" + placeholders + ")", cartIds.toArray());
    }

    private void failStock(long orderId, String orderNo, String reason) {
        int changed = jdbc.update("""
                UPDATE trade_order
                SET status='CANCELLED', inventory_status='RELEASE_PENDING',
                    closed_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status IN ('RESERVING','RESERVATION_RETRY')
                """, orderId);
        if (changed == 0) {
            return;
        }
        jdbc.update("UPDATE trade_sub_order SET status='CANCELLED', updated_at=CURRENT_TIMESTAMP WHERE order_id=?", orderId);
        jdbc.update("""
                UPDATE trade_discount_reservation
                SET status='RELEASED', updated_at=CURRENT_TIMESTAMP
                WHERE order_id=? AND status='FROZEN'
                """, orderId);
        tasks.enqueue("RELEASE_STOCK", orderNo);
        tasks.enqueue("RELEASE_ASSETS", orderNo);
        log(orderId, "RESERVING", "CANCELLED", "SYSTEM", 0, reason);
        events.append("TRADE_ORDER", orderNo, "trade.order.cancelled.v1",
                Map.of("orderNo", orderNo, "reason", "STOCK_FAILED"));
    }

    void resumeReservation(String orderNo, long taskId, String token) {
        Map<String, Object> order = internalOrder(orderNo);
        if (!RESERVING_STATUSES.contains(order.get("status"))) {
            return;
        }
        Prepared prepared = existingPrepared(orderNo);
        try {
            reserveAndActivate(prepared, taskId, token);
        } catch (BusinessException e) {
            if (!e.code().contains("409")) {
                throw e;
            }
            tx.executeWithoutResult(status -> {
                if (tasks.owns(taskId, token)) {
                    failStock(prepared.orderId(), orderNo, e.getMessage());
                }
            });
        }
    }

    private void reserveAndActivate(Prepared prepared, long taskId, String token) {
        if (!Boolean.TRUE.equals(tx.execute(status -> tasks.owns(taskId, token)))) {
            return;
        }
        CheckoutPayload payload = prepared.payload();
        String orderNo = prepared.orderNo();
        long userId = jdbc.queryForObject("SELECT user_id FROM trade_order WHERE id=?", Long.class, prepared.orderId());
        freezeCouponIfPresent(payload, orderNo, userId);
        freezePointsIfPresent(payload, orderNo, userId);

        List<Map<String, Object>> items = payload.items().stream()
                .map(item -> Map.<String, Object>of(
                        "merchantId", item.merchantId(),
                        "shopId", item.shopId(),
                        "skuId", item.skuId(),
                        "quantity", item.quantity()))
                .toList();
        Instant expires = Instant.now().plusSeconds(timeoutSeconds);
        List<StockAllocation> allocations = inventory.reserve(
                prepared.orderId(), orderNo, payload.address().regionCode(), expires, items);

        tx.executeWithoutResult(status -> {
            if (tasks.owns(taskId, token)) {
                activate(prepared, allocations, expires);
            }
        });
    }

    private void freezeCouponIfPresent(CheckoutPayload payload, String orderNo, long userId) {
        if (payload.userCouponId() == null) {
            return;
        }
        List<PromotionLine> lines = payload.promotionLines() == null ? List.of() : payload.promotionLines();
        BigDecimal couponAmount = lines.stream()
                .filter(line -> "COUPON".equals(line.type()))
                .map(PromotionLine::amount)
                .findFirst()
                .orElse(BigDecimal.ZERO);
        if (couponAmount.signum() > 0) {
            marketing.freezeCoupon(orderNo, userId, payload.userCouponId(), couponAmount);
        }
    }

    private void freezePointsIfPresent(CheckoutPayload payload, String orderNo, long userId) {
        if (payload.pointsUsed() != null && payload.pointsUsed() > 0) {
            member.freezePoints(orderNo, userId, payload.pointsUsed());
        }
    }

    void cancel(long userId, String orderNo, String operator) {
        tx.executeWithoutResult(status -> {
            Map<String, Object> order = userId == 0
                    ? internalOrderForUpdate(orderNo)
                    : ownForUpdate(userId, orderNo);
            long id = number(order.get("id"));
            String current = String.valueOf(order.get("status"));
            if ("CANCELLED".equals(current)) {
                return;
            }
            if (!CANCELLABLE_STATUSES.contains(current)) {
                throw new BusinessException("TR40907", "当前订单状态不可取消");
            }
            jdbc.update("""
                    UPDATE trade_order
                    SET status='CANCELLED', inventory_status='RELEASE_PENDING',
                        version=version+1, closed_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP
                    WHERE id=?
                    """, id);
            jdbc.update("UPDATE trade_sub_order SET status='CANCELLED', updated_at=CURRENT_TIMESTAMP WHERE order_id=?", id);
            jdbc.update("UPDATE trade_order_timeout SET status='COMPLETED', updated_at=CURRENT_TIMESTAMP WHERE order_id=?", id);
            jdbc.update("""
                    UPDATE trade_discount_reservation
                    SET status='RELEASED', updated_at=CURRENT_TIMESTAMP
                    WHERE order_id=? AND status='FROZEN'
                    """, id);
            tasks.enqueue("RELEASE_STOCK", orderNo);
            tasks.enqueue("RELEASE_ASSETS", orderNo);
            if (orderNo.startsWith("SK")) {
                tasks.enqueue("RELEASE_SECKILL", orderNo);
            }
            log(id, current, "CANCELLED", operator, userId, "订单取消，等待释放库存优惠");
            events.append("TRADE_ORDER", orderNo, "trade.order.cancelled.v1",
                    Map.of("orderNo", orderNo, "reason", operator));
        });
    }

    List<Map<String, Object>> orders(long userId, String status) {
        String baseSql = """
                SELECT order_no AS orderNo, total_amount AS totalAmount, discount_amount AS discountAmount,
                       freight_amount AS freightAmount, payable_amount AS payableAmount, paid_amount AS paidAmount,
                       status, inventory_status AS inventoryStatus,
                       created_at AS createdAt, paid_at AS paidAt, closed_at AS closedAt
                FROM trade_order
                WHERE user_id=?
                """;
        if (status == null || status.isBlank()) {
            return jdbc.queryForList(baseSql + " ORDER BY created_at DESC", userId);
        }
        return jdbc.queryForList(baseSql + " AND status=? ORDER BY created_at DESC", userId, status);
    }

    Map<String, Object> detail(long userId, String orderNo) {
        Map<String, Object> order = userId == 0 ? internalOrder(orderNo) : own(userId, orderNo);
        long orderId = number(order.get("id"));
        Map<Long, Map<String, Object>> refundByItem = loadRefundSummaryByItem(orderId, order.get("status"));

        order.put("subOrders", loadSubOrdersWithItems(orderId, refundByItem));
        order.put("address", jdbc.queryForMap("""
                SELECT address_id AS addressId, receiver, mobile, region_code AS regionCode, detail
                FROM trade_order_address
                WHERE order_id=?
                """, orderId));
        order.put("discounts", jdbc.queryForList("""
                SELECT discount_type AS discountType, source_id AS sourceId, amount
                FROM trade_order_discount
                WHERE order_id=?
                """, orderId));
        order.put("payments", jdbc.queryForList("""
                SELECT payment_no AS paymentNo, channel, amount, status,
                       channel_trade_no AS channelTradeNo, created_at AS createdAt, paid_at AS paidAt
                FROM trade_payment
                WHERE order_id=?
                ORDER BY created_at DESC
                """, orderId));

        order.remove("id");
        order.remove("user_id");
        order.remove("checkout_token");
        return order;
    }

    private Map<Long, Map<String, Object>> loadRefundSummaryByItem(long orderId, Object orderStatus) {
        Map<Long, Map<String, Object>> refundByItem = new HashMap<>();
        if (!REFUNDABLE_STATUSES.contains(orderStatus)) {
            return refundByItem;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT order_item_id AS itemId,
                       COALESCE(SUM(quantity), 0) AS refundedQty,
                       COALESCE(SUM(amount), 0) AS refundedAmount
                FROM trade_refund
                WHERE order_id=? AND status NOT IN ('REJECTED','FAILED')
                GROUP BY order_item_id
                """, orderId);
        for (Map<String, Object> row : rows) {
            refundByItem.put(number(row.get("itemId")), row);
        }
        return refundByItem;
    }

    private List<Map<String, Object>> loadSubOrdersWithItems(
            long orderId, Map<Long, Map<String, Object>> refundByItem) {
        List<Map<String, Object>> subOrders = jdbc.queryForList("""
                SELECT id, sub_order_no AS subOrderNo, merchant_id AS merchantId,
                       shop_id AS shopId, shop_name AS shopName,
                       total_amount AS totalAmount, discount_amount AS discountAmount,
                       payable_amount AS payableAmount, status, remark
                FROM trade_sub_order
                WHERE order_id=?
                ORDER BY sub_order_no
                """, orderId);
        for (Map<String, Object> sub : subOrders) {
            long subId = number(sub.get("id"));
            List<Map<String, Object>> items = jdbc.queryForList("""
                    SELECT id, spu_id AS spuId, sku_id AS skuId, title, cover_url AS coverUrl,
                           sku_snapshot AS skuSnapshot, quantity, unit_price AS unitPrice,
                           discount_amount AS discountAmount, payable_amount AS payableAmount,
                           aftersale_qty AS aftersaleQty
                    FROM trade_order_item
                    WHERE sub_order_id=?
                    ORDER BY id
                    """, subId);
            for (Map<String, Object> item : items) {
                enrichItemRefundCapacity(item, refundByItem);
            }
            sub.put("items", items);
            sub.put("fulfillmentPlans", jdbc.queryForList("""
                    SELECT warehouse_id AS warehouseId, sku_id AS skuId, quantity, status
                    FROM trade_fulfillment_plan
                    WHERE sub_order_id=?
                    ORDER BY warehouse_id, sku_id
                    """, subId));
        }
        return subOrders;
    }

    private void enrichItemRefundCapacity(
            Map<String, Object> item, Map<Long, Map<String, Object>> refundByItem) {
        int qty = ((Number) item.get("quantity")).intValue();
        int aftersaleQty = item.get("aftersaleQty") == null ? 0 : ((Number) item.get("aftersaleQty")).intValue();
        Map<String, Object> refund = refundByItem.get(number(item.get("id")));
        int refundedQty = refund == null ? 0 : ((Number) refund.get("refundedQty")).intValue();
        BigDecimal refundedAmount = refund == null
                ? BigDecimal.ZERO
                : toBigDecimal(refund.get("refundedAmount")).setScale(2, RoundingMode.HALF_UP);
        BigDecimal payableAmount = toBigDecimal(item.get("payableAmount")).setScale(2, RoundingMode.HALF_UP);
        int usedQty = Math.max(aftersaleQty, refundedQty);

        item.put("refundedQty", refundedQty);
        item.put("refundedAmount", refundedAmount);
        item.put("remainingRefundableQty", Math.max(0, qty - usedQty));
        item.put("remainingRefundableAmount", payableAmount.subtract(refundedAmount).max(BigDecimal.ZERO));
    }

    private Map<String, Object> own(long userId, String orderNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                SELECT_ORDER_COLUMNS + " WHERE order_no=? AND user_id=?", orderNo, userId);
        if (rows.isEmpty()) {
            throw new BusinessException("TR40404", "订单不存在");
        }
        return rows.getFirst();
    }

    private Map<String, Object> ownForUpdate(long userId, String orderNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM trade_order WHERE order_no=? AND user_id=? FOR UPDATE", orderNo, userId);
        if (rows.isEmpty()) {
            throw new BusinessException("TR40404", "订单不存在");
        }
        return rows.getFirst();
    }

    private Map<String, Object> internalOrder(String orderNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                SELECT_ORDER_COLUMNS + " WHERE order_no=?", orderNo);
        if (rows.isEmpty()) {
            throw new BusinessException("TR40404", "订单不存在");
        }
        return rows.getFirst();
    }

    private Map<String, Object> internalOrderForUpdate(String orderNo) {
        return jdbc.queryForMap("SELECT * FROM trade_order WHERE order_no=? FOR UPDATE", orderNo);
    }

    private Prepared existingPrepared(String orderNo) {
        Map<String, Object> order = internalOrder(orderNo);
        String snapshotJson = jdbc.queryForObject(
                "SELECT snapshot_json FROM trade_checkout_snapshot WHERE checkout_token=?",
                String.class, order.get("checkout_token"));
        return new Prepared(number(order.get("id")), orderNo, checkout.payload(snapshotJson), true);
    }

    private Map<String, Object> idempotency(String key, long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT request_hash, result_ref
                FROM trade_idempotency
                WHERE idempotency_key=? AND user_id=? AND business_type='CREATE_ORDER'
                """, key, userId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private void insertIdempotency(String key, long userId, String requestHash, String resultRef) {
        try {
            jdbc.update("""
                    INSERT INTO trade_idempotency(
                        idempotency_key, user_id, business_type, request_hash, result_ref, expires_at, created_at
                    ) VALUES (?, ?, 'CREATE_ORDER', ?, ?, ?, CURRENT_TIMESTAMP)
                    """,
                    key, userId, requestHash, resultRef, Timestamp.from(Instant.now().plusSeconds(86400)));
        } catch (DuplicateKeyException e) {
            Map<String, Object> old = idempotency(key, userId);
            if (old == null || !requestHash.equals(old.get("request_hash"))) {
                throw new BusinessException("TR40905", "Idempotency-Key 已用于不同订单请求");
            }
        }
    }

    private void log(long orderId, String fromStatus, String toStatus, String operatorType, long operatorId, String detail) {
        jdbc.update("""
                INSERT INTO trade_order_log(
                    id, order_id, from_status, to_status, operator_type, operator_id, detail, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                """, DistributedId.next(), orderId, fromStatus, toStatus, operatorType, operatorId, detail);
    }

    private String hash(Object value) {
        try {
            return CheckoutService.sha256(mapper.writeValueAsString(value));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static BigDecimal toBigDecimal(Object value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        if (value instanceof BigDecimal bd) {
            return bd;
        }
        return new BigDecimal(String.valueOf(value));
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }

    record Prepared(long orderId, String orderNo, CheckoutPayload payload, boolean replay) {}
}
