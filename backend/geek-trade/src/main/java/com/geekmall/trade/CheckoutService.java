package com.geekmall.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
class CheckoutService {
    private final JdbcTemplate jdbc;
    private final CartService cart;
    private final ProductSnapshotClient products;
    private final InventoryClient inventory;
    private final MarketingClient marketing;
    private final MemberClient member;
    private final ObjectMapper mapper;
    private final CheckoutAttributionClient attributionClient;
    private final TradeEventStore events;
    private final TransactionTemplate tx;
    private final long ttlSeconds;

    CheckoutService(JdbcTemplate jdbc, CartService cart, ProductSnapshotClient products, InventoryClient inventory,
                    MarketingClient marketing, MemberClient member, ObjectMapper mapper,
                    CheckoutAttributionClient attributionClient, TradeEventStore events,
                    PlatformTransactionManager transactionManager,
                    @Value("${geek.checkout-ttl-seconds:900}") long ttlSeconds) {
        this.jdbc = jdbc;
        this.cart = cart;
        this.products = products;
        this.inventory = inventory;
        this.marketing = marketing;
        this.member = member;
        this.mapper = mapper;
        this.attributionClient = attributionClient;
        this.events = events;
        this.tx = new TransactionTemplate(transactionManager);
        this.ttlSeconds = ttlSeconds;
    }

    @Transactional(propagation = Propagation.NEVER)
    CheckoutPayload preview(long userId, CheckoutController.PreviewRequest request) {
        return preview(userId, request, null);
    }

    @Transactional(propagation = Propagation.NEVER)
    CheckoutPayload preview(long userId, CheckoutController.PreviewRequest request, String analyticsSession) {
        String source = normalizeSource(request.source());
        CheckoutAddress address = resolveAddress(userId, request);
        PreviewSource resolved = "BUY_NOW".equals(source)
                ? loadBuyNowSource(request)
                : loadCartSource(userId, request.cartItemIds());

        Map<Long, SkuSnapshot> skus = resolved.skus();
        Map<Long, StockAvailability> stock = resolved.stock();
        Map<String, Object> profile = Optional.ofNullable(member.profile(userId)).orElse(Map.of());
        String levelCode = String.valueOf(profile.getOrDefault("levelCode", "NORMAL"));
        BigDecimal memberRate = "GOLD".equals(levelCode) ? new BigDecimal("0.05") : BigDecimal.ZERO;

        List<CheckoutItem> raw = new ArrayList<>();
        BigDecimal merchandise = BigDecimal.ZERO;
        BigDecimal memberDiscount = BigDecimal.ZERO;
        for (CheckoutLineInput line : resolved.lines()) {
            long skuId = line.skuId();
            SkuSnapshot sku = skus.get(skuId);
            requireSaleable(sku);
            int quantity = line.quantity();
            StockAvailability available = stock.get(skuId);
            if (available == null || available.availableQty() < quantity) {
                throw new BusinessException("TR40902", sku.title() + " 库存不足");
            }
            BigDecimal subtotal = sku.salePrice().multiply(BigDecimal.valueOf(quantity));
            BigDecimal lineMember = subtotal.multiply(memberRate).setScale(2, RoundingMode.DOWN);
            merchandise = merchandise.add(subtotal);
            memberDiscount = memberDiscount.add(lineMember);
            raw.add(new CheckoutItem(line.cartItemId(), sku.spuId(), sku.skuId(), sku.merchantId(), sku.shopId(),
                    sku.shopName(), sku.title(), sku.coverUrl(), sku.skuCode(), sku.salePrice(), quantity,
                    subtotal, lineMember, subtotal.subtract(lineMember)));
        }

        List<PromotionLine> promotionLines = new ArrayList<>();
        if (memberDiscount.signum() > 0) {
            promotionLines.add(new PromotionLine("MEMBER_PRICE", levelCode, "会员价优惠", memberDiscount, "黄金会员专享 95 折"));
        }

        BigDecimal afterMember = merchandise.subtract(memberDiscount);
        Map<String, Object> quote = marketing.quote(userId, afterMember, request.userCouponId());
        BigDecimal promoDiscount = new BigDecimal(String.valueOf(quote.getOrDefault("discountAmount", "0")));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> quoteLines = (List<Map<String, Object>>) quote.getOrDefault("promotionLines", List.of());
        for (Map<String, Object> line : quoteLines) {
            String condition = line.get("condition") != null ? String.valueOf(line.get("condition"))
                    : ("COUPON".equals(String.valueOf(line.get("type"))) ? "满足优惠券使用门槛可用" : "系统自动参与满减活动");
            promotionLines.add(new PromotionLine(String.valueOf(line.get("type")), String.valueOf(line.get("sourceId")),
                    String.valueOf(line.get("label")), new BigDecimal(String.valueOf(line.get("amount"))), condition));
        }

        int pointsToUse = request.pointsToUse() == null ? 0 : request.pointsToUse();
        if (pointsToUse < 0) {
            throw new BusinessException("TR40002", "积分抵扣数量不能为负");
        }
        BigDecimal pointsDiscount = BigDecimal.ZERO;
        if (pointsToUse > 0) {
            int balance = ((Number) profile.getOrDefault("pointBalance", 0)).intValue();
            if (pointsToUse > balance) throw new BusinessException("TR40910", "积分不足");
            pointsDiscount = BigDecimal.valueOf(pointsToUse).divide(new BigDecimal("100"), 2, RoundingMode.DOWN);
            BigDecimal cap = afterMember.subtract(promoDiscount).multiply(new BigDecimal("0.5")).setScale(2, RoundingMode.DOWN);
            if (cap.signum() < 0) cap = BigDecimal.ZERO;
            if (pointsDiscount.compareTo(cap) > 0) {
                pointsToUse = cap.multiply(new BigDecimal("100")).intValue();
                pointsDiscount = BigDecimal.valueOf(pointsToUse).divide(new BigDecimal("100"), 2, RoundingMode.DOWN);
            }
            if (pointsDiscount.signum() > 0) {
                promotionLines.add(new PromotionLine("POINTS", String.valueOf(pointsToUse), "积分抵扣", pointsDiscount, "100 积分抵扣 ¥1，最高抵扣 50%"));
            }
        }

        BigDecimal totalDiscount = memberDiscount.add(promoDiscount).add(pointsDiscount);
        if (totalDiscount.compareTo(merchandise) > 0) totalDiscount = merchandise;
        List<CheckoutItem> items = allocateDiscount(raw, merchandise, totalDiscount);
        Map<Long, List<CheckoutItem>> byShop = items.stream().collect(Collectors.groupingBy(CheckoutItem::shopId, LinkedHashMap::new, Collectors.toList()));
        List<CheckoutShopGroup> groups = new ArrayList<>();
        for (var entry : byShop.entrySet()) {
            List<CheckoutItem> shopItems = entry.getValue();
            BigDecimal shopTotal = sum(shopItems, CheckoutItem::subtotal), shopDiscount = sum(shopItems, CheckoutItem::discountAmount);
            List<CheckoutWarehousePlan> plans = new ArrayList<>();
            for (CheckoutItem item : shopItems) {
                int remaining = item.quantity();
                List<WarehouseAvailability> warehouses = new ArrayList<>(stock.get(item.skuId()).warehouses());
                warehouses.sort(Comparator.comparing((WarehouseAvailability w) -> !w.regionCode().equals(address.regionCode())).thenComparing(WarehouseAvailability::priority, Comparator.reverseOrder()));
                for (WarehouseAvailability w : warehouses) {
                    if (remaining == 0) break;
                    int qty = Math.min(remaining, w.availableQty());
                    if (qty > 0) {
                        plans.add(new CheckoutWarehousePlan(w.warehouseId(), w.warehouseName(), item.skuId(), qty));
                        remaining -= qty;
                    }
                }
                if (remaining > 0) throw new BusinessException("TR40902", item.title() + " 无法完成分仓");
            }
            CheckoutItem first = shopItems.getFirst();
            groups.add(new CheckoutShopGroup(entry.getKey(), first.merchantId(), first.shopName(), shopTotal, shopDiscount, shopTotal.subtract(shopDiscount), shopItems, plans));
        }

        String discountType = promotionLines.isEmpty() ? "NONE" : promotionLines.getFirst().type();
        String discountSourceId = promotionLines.isEmpty() ? "NONE" : promotionLines.getFirst().sourceId();
        CheckoutAttribution attribution = attributionClient.verify(userId, analyticsSession, request.attribution());
        String token = UUID.randomUUID().toString();
        Instant createdAt = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant expiresAt = createdAt.plusSeconds(ttlSeconds);
        CheckoutPayload payload = new CheckoutPayload(token, expiresAt, address, merchandise, totalDiscount, BigDecimal.ZERO, merchandise.subtract(totalDiscount),
                discountType, discountSourceId, request.userCouponId(), pointsToUse, promotionLines, items, groups, source);

        String json;
        String hash;
        try {
            json = mapper.writeValueAsString(payload);
            hash = sha256(mapper.writeValueAsString(request));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        Map<String, Object> eventPayload = attribution.eventPayload();
        eventPayload.put("checkoutSource", source);
        var event = events.prepare("CHECKOUT", attribution.previewId(), "trade.checkout.previewed.v1", eventPayload);
        tx.executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO trade_checkout_snapshot(id,checkout_token,user_id,request_hash,snapshot_json,status,
                        expires_at,created_at,preview_id,actor_key,session_key,ai_turn_id,exposure_id)
                    VALUES(?,?,?,?,?,'ACTIVE',?,?,?,?,?,?,?)
                    """, DistributedId.next(), token, userId, hash, json, java.sql.Timestamp.from(expiresAt),
                    java.sql.Timestamp.from(createdAt), attribution.previewId(), attribution.actorKey(),
                    attribution.sessionKey(), attribution.aiTurnId(), attribution.exposureId());
            events.append(event);
        });
        return payload;
    }

    private PreviewSource loadCartSource(long userId, List<Long> cartItemIds) {
        List<CheckoutLineInput> lines = cart.selectedRows(userId, cartItemIds).stream()
                .map(r -> new CheckoutLineInput(number(r.get("id")), number(r.get("sku_id")),
                        number(r.get("merchant_id")), integer(r.get("quantity"))))
                .toList();
        if (lines.isEmpty()) throw new BusinessException("TR40003", "请选择需要结算的商品");
        List<Long> skuIds = lines.stream().map(CheckoutLineInput::skuId).toList();
        Map<Long, SkuSnapshot> skus = products.snapshots(skuIds).stream().collect(Collectors.toMap(SkuSnapshot::skuId, Function.identity()));
        List<Map<String, Object>> availabilityRequest = lines.stream()
                .map(line -> Map.<String, Object>of("merchantId", line.merchantId(),
                        "skuId", line.skuId(), "quantity", line.quantity())).toList();
        Map<Long, StockAvailability> stock = inventory.availability(availabilityRequest).stream().collect(Collectors.toMap(StockAvailability::skuId, Function.identity()));
        return new PreviewSource(lines, skus, stock);
    }

    private PreviewSource loadBuyNowSource(CheckoutController.PreviewRequest request) {
        if (request.directItem() != null && request.items() != null && !request.items().isEmpty()) {
            throw new BusinessException("TR40003", "不能同时指定 directItem 和 items");
        }
        List<CheckoutController.DirectItemRequest> requested = request.directItem() != null
                ? List.of(request.directItem())
                : request.items();
        if (requested == null || requested.isEmpty()) {
            throw new BusinessException("TR40003", "请选择需要结算的商品");
        }
        Map<Long, Integer> merged = new LinkedHashMap<>();
        for (CheckoutController.DirectItemRequest item : requested) {
            if (item == null || item.skuId() == null || item.quantity() < 1) {
                throw new BusinessException("TR40003", "购买商品和数量必须有效");
            }
            merged.merge(item.skuId(), item.quantity(), Integer::sum);
        }
        List<Long> skuIds = List.copyOf(merged.keySet());
        Map<Long, SkuSnapshot> skus = products.snapshots(skuIds).stream().collect(Collectors.toMap(SkuSnapshot::skuId, Function.identity()));
        List<Map<String, Object>> availabilityRequest = new ArrayList<>();
        List<CheckoutLineInput> lines = new ArrayList<>();
        for (var entry : merged.entrySet()) {
            SkuSnapshot sku = skus.get(entry.getKey());
            requireSaleable(sku);
            availabilityRequest.add(Map.of("merchantId", sku.merchantId(), "skuId", sku.skuId(), "quantity", entry.getValue()));
            lines.add(new CheckoutLineInput(0L, entry.getKey(), sku.merchantId(), entry.getValue()));
        }
        Map<Long, StockAvailability> stock = inventory.availability(availabilityRequest).stream().collect(Collectors.toMap(StockAvailability::skuId, Function.identity()));
        return new PreviewSource(lines, skus, stock);
    }

    private static String normalizeSource(String source) {
        if (source == null || source.isBlank()) return "CART";
        String normalized = source.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("CART", "BUY_NOW").contains(normalized)) {
            throw new BusinessException("TR40003", "不支持的结算来源: " + source);
        }
        return normalized;
    }

    private static void requireSaleable(SkuSnapshot sku) {
        if (sku == null || !"APPROVED".equals(sku.auditStatus()) || !"ON_SALE".equals(sku.saleStatus()) || !"ENABLED".equals(sku.skuStatus())) {
            throw new BusinessException("TR40903", "商品状态已变化，请返回购物车确认");
        }
    }

    private CheckoutAddress resolveAddress(long userId, CheckoutController.PreviewRequest request) {
        if (request.addressId() == null) {
            throw new BusinessException("TR40031", "结算必须选择地址簿中的收货地址");
        }
        Map<String, Object> addr = member.address(userId, request.addressId());
        return new CheckoutAddress(request.addressId(), text(addr.get("receiver")), text(addr.get("mobile")),
                text(addr.get("regionCode")), text(addr.get("detail")));
    }

    private static String text(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private record CheckoutLineInput(long cartItemId, long skuId, long merchantId, int quantity) {}
    private record PreviewSource(List<CheckoutLineInput> lines, Map<Long, SkuSnapshot> skus, Map<Long, StockAvailability> stock) {}

    CheckoutPayload confirm(long userId, String token) {
        Map<String, Object> row = lookup(userId, token);
        if ("EXPIRED".equals(row.get("status")) || ((java.sql.Timestamp) row.get("expires_at")).toInstant().isBefore(Instant.now()))
            throw new BusinessException("TR40904", "结算凭证已过期，请重新结算");
        try {
            return mapper.readValue(String.valueOf(row.get("snapshot_json")), CheckoutPayload.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    Map<String, Object> lookup(long userId, String token) {
        var rows = jdbc.queryForList("SELECT id,checkout_token,user_id,request_hash,snapshot_json,status,result_order_no,expires_at FROM trade_checkout_snapshot WHERE checkout_token=? AND user_id=?", token, userId);
        if (rows.isEmpty()) throw new BusinessException("TR40403", "结算凭证不存在");
        return rows.getFirst();
    }

    CheckoutPayload payload(String json) {
        try {
            return mapper.readValue(json, CheckoutPayload.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    String hashOrderRequest(String token) {
        return sha256(token);
    }

    private static List<CheckoutItem> allocateDiscount(List<CheckoutItem> raw, BigDecimal total, BigDecimal discount) {
        List<CheckoutItem> result = new ArrayList<>();
        BigDecimal allocated = BigDecimal.ZERO;
        for (int i = 0; i < raw.size(); i++) {
            CheckoutItem item = raw.get(i);
            BigDecimal share = total.signum() == 0
                    ? BigDecimal.ZERO
                    : (i == raw.size() - 1 ? discount.subtract(allocated) : discount.multiply(item.subtotal()).divide(total, 2, RoundingMode.DOWN));
            allocated = allocated.add(share);
            result.add(new CheckoutItem(item.cartItemId(), item.spuId(), item.skuId(), item.merchantId(), item.shopId(), item.shopName(), item.title(), item.coverUrl(), item.skuCode(), item.unitPrice(), item.quantity(), item.subtotal(), share, item.subtotal().subtract(share)));
        }
        return result;
    }

    private static BigDecimal sum(List<CheckoutItem> items, Function<CheckoutItem, BigDecimal> getter) {
        return items.stream().map(getter).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static long number(Object v) {
        return ((Number) v).longValue();
    }

    private static int integer(Object v) {
        return ((Number) v).intValue();
    }
}
