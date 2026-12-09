package com.geekmall.aftersale;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
class AftersaleController {
    private static final Logger logger = LoggerFactory.getLogger(AftersaleController.class);
    private static final Set<String> REFUND_TYPES = Set.of("REFUND_ONLY", "RETURN_REFUND");

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TradeOrderClient tradeOrders;
    private final TransactionTemplate tx;
    private final AftersaleWorkflow workflow;
    private final AftersaleInventoryClient inventory;

    @Autowired
    AftersaleController(JdbcTemplate jdbc, ObjectMapper mapper, TradeOrderClient tradeOrders,
                        PlatformTransactionManager manager, AftersaleWorkflow workflow, AftersaleInventoryClient inventory) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tradeOrders = tradeOrders;
        this.tx = new TransactionTemplate(manager);
        this.workflow = workflow;
        this.inventory = inventory;
    }

    AftersaleController(JdbcTemplate jdbc, ObjectMapper mapper, TradeOrderClient tradeOrders,
                        PlatformTransactionManager manager) {
        this(jdbc, mapper, tradeOrders, manager, new AftersaleWorkflow(jdbc, mapper), null);
    }

    @GetMapping("/aftersales")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<List<Map<String, Object>>> listUser(@AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT aftersale_no,order_no,order_item_id,type,quantity,status,
                       requested_amount,estimated_amount,approved_amount,approve_reason,actual_refund_amount,
                       snapshot_json,workflow_stage,sub_order_no,created_at
                FROM aftersale_order WHERE user_id=? ORDER BY created_at DESC
                """, p.userId());
        return ok(rows.stream().map(row -> toListView(row)).toList(), r);
    }

    @GetMapping("/merchant/aftersales")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<List<Map<String, Object>>> listMerchant(HttpServletRequest r) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT aftersale_no,order_no,order_item_id,type,quantity,status,
                       requested_amount,estimated_amount,approved_amount,approve_reason,actual_refund_amount,
                       snapshot_json,workflow_stage,sub_order_no,created_at
                FROM aftersale_order WHERE merchant_id=? ORDER BY created_at DESC
                """, TenantContext.requireMerchantId());
        return ok(rows.stream().map(row -> toListView(row)).toList(), r);
    }

    @PostMapping("/aftersales")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<Map<String, Object>> apply(@Valid @RequestBody Apply b, @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        Map<String, Object> owned = tradeOrders.requireOwnedPaidItem(p.userId(), b.orderNo(), b.orderItemId(), b.merchantId(), b.quantity());
        AftersaleInventoryClient.Allocation allocation = null;
        if (AftersaleWorkflow.applies(b.type())) {
            if (!(owned.get("skuId") instanceof Number sku) || sku.longValue() <= 0
                    || !(owned.get("subOrderNo") instanceof String subOrder) || subOrder.isBlank()) {
                throw new BusinessException("AS50312", "原订单履约明细不完整");
            }
            allocation = inventory.originalAllocation(r.getHeader(HttpHeaders.AUTHORIZATION), b.orderNo(),
                    b.merchantId(), b.orderItemId(), sku.longValue(), b.quantity(), b.fulfillmentNo());
        }
        var frozen = allocation;
        return ok(tx.execute(s -> applyForItem(b, p, owned, frozen)), r);
    }

    private Map<String, Object> applyForItem(Apply b, AuthPrincipal p, Map<String, Object> owned,
                                              AftersaleInventoryClient.Allocation allocation) {
        lockOrderItem(b.orderItemId());
        String fulfillmentNo = allocation == null ? null : allocation.fulfillmentNo();
        var open = jdbc.queryForList("""
                SELECT aftersale_no FROM aftersale_order WHERE order_item_id=?
                  AND status NOT IN ('CANCELLED','REJECTED','COMPLETED')
                  AND (? IS NULL OR original_fulfillment_no IS NULL OR original_fulfillment_no=?)
                LIMIT 1 FOR UPDATE
                """, b.orderItemId(), fulfillmentNo, fulfillmentNo);
        if (!open.isEmpty()) {
            throw new BusinessException("AS40901", "该商品已有进行中的售后单：" + open.getFirst().get("aftersale_no"));
        }
        if (allocation != null) {
            Integer used = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(quantity),0) FROM aftersale_order
                    WHERE order_item_id=? AND original_fulfillment_no=? AND status NOT IN ('CANCELLED','REJECTED')
                    """, Integer.class, b.orderItemId(), fulfillmentNo);
            if (b.quantity() + used > allocation.shippedQuantity()) {
                throw new BusinessException("AS40912", "售后数量超过原履约单已发货可退数量");
            }
        }
        int purchasedQty = owned.get("quantity") instanceof Number n ? n.intValue() : b.quantity();
        BigDecimal payableAmount = asMoney(owned.get("payableAmount"));
        if (payableAmount == null) payableAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

        ItemLedger ledger = computeItemLedger(b.orderItemId(), null, purchasedQty, payableAmount, true);
        if (b.quantity() > ledger.remainingQty()) {
            throw new BusinessException("AS40902", "售后数量超过可申请数量");
        }

        BigDecimal estimatedAmount = prorateEstimatedAmount(b.type(), b.quantity(), ledger.remainingQty(), ledger.remainingAmount());
        BigDecimal requestedAmount;
        if (b.amount() == null) {
            requestedAmount = estimatedAmount;
        } else {
            validateAmountScale(b.amount());
            if (b.amount().signum() < 0) {
                throw new BusinessException("AS40001", "退款金额不能为负");
            }
            requestedAmount = b.amount().setScale(2, RoundingMode.HALF_UP);
        }

        if (REFUND_TYPES.contains(b.type())) {
            if (ledger.remainingAmount().signum() <= 0) {
                throw new BusinessException("AS40002", "订单行剩余可退金额不足");
            }
            if (requestedAmount.signum() <= 0) {
                throw new BusinessException("AS40001", "退款金额必须大于0");
            }
        }
        if (requestedAmount.compareTo(ledger.remainingAmount()) > 0) {
            throw new BusinessException("AS40002", "退款金额不能超过订单行剩余可退金额");
        }

        long id = DistributedId.next();
        String no = "AS" + id;
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("orderNo", b.orderNo());
        snap.put("orderItemId", b.orderItemId());
        snap.put("type", b.type());
        snap.put("quantity", b.quantity());
        snap.put("purchasedQuantity", purchasedQty);
        snap.put("payableAmount", payableAmount);
        snap.put("orderStatus", owned.get("status"));
        snap.put("title", owned.get("title"));
        snap.put("merchantId", b.merchantId());
        snap.put("subOrderNo", owned.get("subOrderNo"));
        snap.put("skuId", owned.get("skuId"));
        if (allocation != null) {
            snap.put("originalFulfillmentNo", fulfillmentNo);
            snap.put("originalWarehouseId", allocation.warehouseId());
        }
        String snapshot = json(snap);

        jdbc.update("""
                INSERT INTO aftersale_order
                  (id,aftersale_no,order_no,order_item_id,user_id,merchant_id,type,quantity,reason,status,
                   requested_amount,estimated_amount,approved_amount,snapshot_json,sub_order_no,sku_id,
                   original_fulfillment_no,original_warehouse_id,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,'APPLIED',?,?,0,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, no, b.orderNo(), b.orderItemId(), p.userId(), b.merchantId(), b.type(), b.quantity(),
                b.reason(), requestedAmount, estimatedAmount, snapshot, owned.get("subOrderNo"), owned.get("skuId"),
                fulfillmentNo, allocation == null ? null : allocation.warehouseId());
        log(id, null, "APPLIED", "USER", p.userId(), b.reason());
        return detail(no, p.userId(), false);
    }

    @GetMapping("/aftersales/{no}")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<Map<String, Object>> detailUser(@PathVariable String no, @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        return ok(detail(no, p.userId(), false), r);
    }

    @PostMapping("/aftersales/{no}/cancel")
    @PreAuthorize("hasRole('USER')")
    @Transactional
    ApiResponse<Map<String, Object>> cancel(@PathVariable String no, @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        transition(no, "CANCELLED", "USER", p.userId(), null, false);
        return ok(detail(no, p.userId(), false), r);
    }

    @PostMapping("/merchant/aftersales/{no}/approve")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<Map<String, Object>> approve(@PathVariable String no,
                                             @RequestParam(required = false) BigDecimal amount,
                                             @RequestParam(required = false) String reason,
                                             @RequestParam(required = false) String approveReason,
                                             @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        long merchantId = TenantContext.requireMerchantId();
        return ok(tx.execute(s -> approveInternal(no, amount, reason, approveReason, p, merchantId)), r);
    }

    private Map<String, Object> approveInternal(String no, BigDecimal amount, String reason, String approveReason,
                                                AuthPrincipal p, long merchantId) {
        var itemIdRows = jdbc.queryForList(
                "SELECT order_item_id FROM aftersale_order WHERE aftersale_no=? AND merchant_id=?",
                no, merchantId);
        if (itemIdRows.isEmpty()) throw new BusinessException("AS40401", "售后单不存在");
        long orderItemId = ((Number) itemIdRows.getFirst().get("order_item_id")).longValue();
        lockOrderItem(orderItemId);

        Map<String, Object> row = merchant(no);
        long aftersaleId = ((Number) row.get("id")).longValue();
        String type = String.valueOf(row.get("type"));
        AftersaleStateMachine.require(String.valueOf(row.get("status")), "APPROVED");

        ItemSnapshot snap = resolveItemSnapshot(row);
        ItemLedger ledger = computeItemLedger(orderItemId, aftersaleId, snap.purchasedQty(), snap.payableAmount(), true);
        BigDecimal remainingRefundable = ledger.remainingAmount();

        BigDecimal requestedAmount = asMoney(row.get("requested_amount"));
        BigDecimal estimatedAmount = asMoney(row.get("estimated_amount"));
        String effectiveReason = firstNonBlank(reason, approveReason);

        BigDecimal resolvedAmount;
        if (amount != null) {
            validateAmountScale(amount);
            BigDecimal normalized = amount.setScale(2, RoundingMode.HALF_UP);
            boolean matchesRequested = requestedAmount != null && normalized.compareTo(requestedAmount) == 0;
            boolean matchesEstimated = estimatedAmount != null && normalized.compareTo(estimatedAmount) == 0;
            if (!matchesRequested && !matchesEstimated && effectiveReason == null) {
                throw new BusinessException("AS40003", "调整退款金额必须填写审核说明");
            }
            resolvedAmount = normalized;
        } else {
            if (requestedAmount != null && requestedAmount.signum() > 0) {
                resolvedAmount = requestedAmount;
            } else if (estimatedAmount != null) {
                resolvedAmount = estimatedAmount;
            } else {
                resolvedAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            }
        }

        if (REFUND_TYPES.contains(type)) {
            if (resolvedAmount.signum() <= 0) {
                throw new BusinessException("AS40001", "退款金额必须大于0");
            }
            if (resolvedAmount.compareTo(remainingRefundable) > 0) {
                throw new BusinessException("AS40002", "审核退款金额超过剩余可退余额");
            }
        } else {
            if (resolvedAmount.signum() < 0) {
                throw new BusinessException("AS40001", "退款金额不能为负");
            }
            if (resolvedAmount.compareTo(remainingRefundable) > 0) {
                throw new BusinessException("AS40002", "审核退款金额超过剩余可退余额");
            }
        }

        jdbc.update("UPDATE aftersale_order SET approved_amount=?, approve_reason=? WHERE id=?",
                resolvedAmount, effectiveReason, aftersaleId);
        row.put("approved_amount", resolvedAmount);
        row.put("approve_reason", effectiveReason);

        update(row, "APPROVED", "MERCHANT", p.userId(), effectiveReason);
        // RETURN_REFUND stays APPROVED until user submits return logistics
        if ("REFUND_ONLY".equals(type)) {
            update(row, "REFUNDING", "SYSTEM", 0, null);
        } else if (AftersaleWorkflow.applies(type)) {
            startFulfillmentWorkflow(row, "MERCHANT", p.userId());
        }
        return detail(no, 0, true);
    }

    private void startFulfillmentWorkflow(Map<String, Object> row, String actor, long operatorId) {
        update(row, "EXCHANGE".equals(row.get("type")) ? "EXCHANGING" : "REPAIRING", actor, operatorId, null);
        workflow.approved(row, actor, operatorId);
    }

    @PostMapping("/merchant/aftersales/{no}/reject")
    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional
    ApiResponse<Map<String, Object>> reject(@PathVariable String no, @RequestParam @NotBlank String reason,
                                            @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        transition(no, "REJECTED", "MERCHANT", p.userId(), reason, true);
        return ok(detail(no, 0, true), r);
    }

    @PostMapping("/merchant/aftersales/{no}/receive")
    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional
    ApiResponse<Map<String, Object>> receive(@PathVariable String no, @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        Map<String, Object> row = merchant(no);
        if (AftersaleWorkflow.current(row)) throw new BusinessException("AS40913", "需由原履约仓确认入库");
        return ok(completeWarehouseReceive(row, no, "MERCHANT", p.userId()), r);
    }

    @PostMapping("/merchant/aftersales/{no}/complete")
    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional
    ApiResponse<Map<String, Object>> complete(@PathVariable String no, @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        Map<String, Object> row = merchant(no);
        AftersaleStateMachine.require(String.valueOf(row.get("status")), "COMPLETED");
        if (AftersaleWorkflow.current(row)) throw new BusinessException("AS40913", "出库后由买家确认收货");
        if (AftersaleWorkflow.applies(row.get("type"))) {
            workflow.complete(row, "MERCHANT", p.userId());
        } else {
            update(row, "COMPLETED", "MERCHANT", p.userId(), "履约完成");
        }
        return ok(detail(no, 0, true), r);
    }

    @PostMapping("/aftersales/{no}/return-logistics")
    @PreAuthorize("hasRole('USER')")
    @Transactional
    ApiResponse<Map<String, Object>> returning(@PathVariable String no, @RequestParam @NotBlank String trackingNo,
                                                @RequestParam(required = false) String carrierCode,
                                                @RequestHeader(value = "X-Idempotency-Key", required = false) String key,
                                                @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        Map<String, Object> row = owned(no, p.userId());
        if (AftersaleWorkflow.current(row)) return ok(workflow.returnLogistics(row, key, carrierCode, trackingNo, p.userId()), r);
        transition(row, "RETURNING", "USER", p.userId(), trackingNo);
        return ok(detail(no, p.userId(), false), r);
    }

    @PostMapping("/merchant/aftersales/{no}/workflow-actions")
    @PreAuthorize("hasRole('MERCHANT')")
    ApiResponse<Map<String, Object>> workflowAction(@PathVariable String no,
             @RequestHeader("X-Idempotency-Key") String key, @Valid @RequestBody AftersaleWorkflow.ActionRequest body,
             @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        return ok(tx.execute(status -> workflow.action(merchant(no), key, body, p.userId())), r);
    }

    @PostMapping("/aftersales/{no}/confirm-receipt")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<Map<String, Object>> confirmReceipt(@PathVariable String no,
             @RequestHeader("X-Idempotency-Key") String key, @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        return ok(tx.execute(status -> workflow.confirm(owned(no, p.userId()), key, p.userId())), r);
    }

    @PostMapping("/aftersales/{no}/arbitration")
    @PreAuthorize("hasRole('USER')")
    @Transactional
    ApiResponse<Map<String, Object>> arbitration(@PathVariable String no, @RequestParam @NotBlank String reason,
                                                 @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        Map<String, Object> row = owned(no, p.userId());
        transition(row, "ARBITRATING", "USER", p.userId(), reason);
        jdbc.update("INSERT INTO aftersale_arbitration(id,aftersale_id,reason,status,created_at) VALUES(?,?,?,'PENDING',CURRENT_TIMESTAMP)",
                DistributedId.next(), row.get("id"), reason);
        return ok(detail(no, p.userId(), false), r);
    }

    @GetMapping("/admin/arbitrations")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    ApiResponse<List<Map<String, Object>>> arbitrations(@RequestParam(required = false) String status,
                                                        HttpServletRequest r) {
        String st = status == null || status.isBlank() ? "PENDING" : status.trim().toUpperCase();
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT a.id, a.aftersale_id AS aftersaleId, a.reason, a.status, a.decision, a.decision_reason AS decisionReason,
                       a.operator_id AS operatorId, a.created_at AS createdAt, a.decided_at AS decidedAt,
                       o.aftersale_no AS aftersaleNo, o.order_no AS orderNo, o.type, o.requested_amount AS requestedAmount,
                       o.approved_amount AS approvedAmount, o.user_id AS userId, o.status AS aftersaleStatus
                FROM aftersale_arbitration a
                JOIN aftersale_order o ON o.id = a.aftersale_id
                WHERE (? = 'ALL' OR a.status = ?)
                ORDER BY a.created_at DESC
                LIMIT 200
                """, st, st);
        return ok(rows, r);
    }

    @PostMapping("/admin/arbitrations/{id}/decide")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    @Transactional
    ApiResponse<Map<String, Object>> decide(@PathVariable long id, @RequestParam @Pattern(regexp = "APPROVED|REJECTED") String decision,
                                            @RequestParam @NotBlank String reason, @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        Map<String, Object> a = jdbc.queryForMap(
                "SELECT a.id,a.aftersale_id,o.aftersale_no,o.status,o.type,o.order_no,o.order_item_id,o.quantity,o.approved_amount,o.requested_amount FROM aftersale_arbitration a JOIN aftersale_order o ON o.id=a.aftersale_id WHERE a.id=? FOR UPDATE",
                id);
        var row = jdbc.queryForMap("SELECT * FROM aftersale_order WHERE id=? FOR UPDATE", a.get("aftersale_id"));
        transition(row, decision, "PLATFORM", p.userId(), reason);
        jdbc.update("UPDATE aftersale_arbitration SET status='DECIDED',decision=?,decision_reason=?,operator_id=?,decided_at=CURRENT_TIMESTAMP WHERE id=?",
                decision, reason, p.userId(), id);
        if ("APPROVED".equals(decision)) {
            BigDecimal approved = asMoney(row.get("approved_amount"));
            BigDecimal requested = asMoney(row.get("requested_amount"));
            if ((approved == null || approved.signum() == 0) && requested != null && requested.signum() > 0) {
                jdbc.update("UPDATE aftersale_order SET approved_amount=?, approve_reason=? WHERE id=?",
                        requested, reason, row.get("id"));
            }
            if ("REFUND_ONLY".equals(String.valueOf(row.get("type")))) {
                update(row, "REFUNDING", "PLATFORM", p.userId(), "仲裁支持退款");
            } else if ("RETURN_REFUND".equals(String.valueOf(row.get("type")))) {
                // Wait for return logistics / warehouse receive before refund
            } else {
                startFulfillmentWorkflow(row, "PLATFORM", p.userId());
            }
        }
        return ok(detail(String.valueOf(a.get("aftersale_no")), 0, true), r);
    }

    @PostMapping("/reviews")
    @PreAuthorize("hasRole('USER')")
    @Transactional
    ApiResponse<Map<String, Object>> review(@Valid @RequestBody Review b, @AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        long id = DistributedId.next();
        jdbc.update(
                "INSERT INTO product_review(id,order_item_id,user_id,merchant_id,score,content,anonymous,review_status,created_at,updated_at) VALUES(?,?,?,?,?,?,?,'PENDING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                id, b.orderItemId(), p.userId(), b.merchantId(), b.score(), b.content(), b.anonymous());
        return ok(Map.of("reviewId", id, "status", "PENDING"), r);
    }

    Map<String, Object> receiveWarehouse(String no, WarehouseReceiveRequest req) {
        return tx.execute(status -> {
            var items = jdbc.queryForList("SELECT order_item_id FROM aftersale_order WHERE aftersale_no=?", Long.class, no);
            if (items.isEmpty()) throw new BusinessException("AS40401", "售后单不存在");
            lockOrderItem(items.getFirst());
            Map<String, Object> row = lockedCase(no);
            long aftersaleId = ((Number) row.get("id")).longValue();
            long aftersaleMerchantId = ((Number) row.get("merchant_id")).longValue();
            String aftersaleOrderNo = String.valueOf(row.get("order_no"));
            long aftersaleOrderItemId = ((Number) row.get("order_item_id")).longValue();
            int aftersaleQty = ((Number) row.get("quantity")).intValue();

            if (!Long.valueOf(aftersaleMerchantId).equals(req.merchantId())) {
                logger.warn("warehouse_receive_rejected code=AS40311 aftersaleNo={} fulfillmentNo={} expectedMerchantId={} requestMerchantId={}",
                        no, req.fulfillmentNo(), aftersaleMerchantId, req.merchantId());
                throw new BusinessException("AS40311", "仓审入库归属商家不匹配");
            }
            if (!aftersaleOrderNo.equals(req.orderNo())) {
                logger.warn("warehouse_receive_rejected code=AS40312 aftersaleNo={} fulfillmentNo={} expectedOrderNo={} requestOrderNo={}",
                        no, req.fulfillmentNo(), aftersaleOrderNo, req.orderNo());
                throw new BusinessException("AS40312", "仓审入库订单号不匹配");
            }
            if (AftersaleWorkflow.current(row) && !req.fulfillmentNo().equals(row.get("original_fulfillment_no"))) {
                throw new BusinessException("AS40314", "仓审入库履约单不匹配");
            }
            WarehouseReceiveItem matchedItem = req.items().stream()
                    .filter(item -> Long.valueOf(aftersaleOrderItemId).equals(item.orderItemId()))
                    .findFirst()
                    .orElse(null);
            if (matchedItem == null || (AftersaleWorkflow.current(row) && !matchedItem.skuId().equals(row.get("sku_id")))) {
                logger.warn("warehouse_receive_rejected code=AS40313 aftersaleNo={} fulfillmentNo={} expectedOrderItemId={} itemCount={}",
                        no, req.fulfillmentNo(), aftersaleOrderItemId, req.items().size());
                throw new BusinessException("AS40313", "仓审入库履约明细不包含该售后订单行");
            }

            List<Integer> otherReceived = jdbc.queryForList(
                    """
                    SELECT quantity FROM aftersale_order WHERE order_item_id=? AND id<>? AND
                        (status IN ('RECEIVED','REFUNDING','COMPLETED') OR workflow_stage IN
                         ('RECEIVED','REPLACEMENT_PENDING','REPLACEMENT_READY','REPAIR_IN_PROGRESS','REPAIR_READY',
                          'RETURN_ORIGINAL_READY','OUTBOUND_SHIPPED'))
                    FOR UPDATE
                    """,
                    Integer.class, aftersaleOrderItemId, aftersaleId);
            int alreadyReceivedQty = otherReceived.stream().mapToInt(Integer::intValue).sum();
            int maxShippedQty = Math.max(matchedItem.shippedQty(), matchedItem.merchantTotalShippedQty());
            if (matchedItem.shippedQty() <= 0 || alreadyReceivedQty + aftersaleQty > maxShippedQty
                    || (AftersaleWorkflow.current(row) && aftersaleQty > matchedItem.shippedQty())) {
                logger.warn("warehouse_receive_rejected code=AS40911 aftersaleNo={} fulfillmentNo={} orderItemId={} shippedQty={} merchantTotalShippedQty={} alreadyReceivedQty={} aftersaleQty={}",
                        no, req.fulfillmentNo(), aftersaleOrderItemId, matchedItem.shippedQty(),
                        matchedItem.merchantTotalShippedQty(), alreadyReceivedQty, aftersaleQty);
                throw new BusinessException("AS40911", "仓审入库数量超过该订单行已发货可退数量");
            }

            if (AftersaleWorkflow.current(row)) {
                workflow.received(row, req.operatorId());
                return detail(no, 0, true);
            }
            return completeWarehouseReceive(row, no, "WAREHOUSE", req.operatorId());
        });
    }

    private Map<String, Object> completeWarehouseReceive(Map<String, Object> row, String no, String operatorType, long operatorId) {
        String status = String.valueOf(row.get("status"));
        if ("RECEIVED".equals(status) || "REFUNDING".equals(status) || "COMPLETED".equals(status)) {
            return detail(no, 0, true);
        }
        if (AftersaleWorkflow.stage(row) == AftersaleWorkflow.Stage.LEGACY_PENDING
                && ("EXCHANGING".equals(status) || "REPAIRING".equals(status))) {
            workflow.complete(row, operatorType, operatorId);
            return detail(no, 0, true);
        }
        transition(row, "RECEIVED", operatorType, operatorId, "仓库验收通过");
        if ("RETURN_REFUND".equals(row.get("type"))) {
            update(row, "REFUNDING", "SYSTEM", 0, null);
        } else if (AftersaleWorkflow.applies(row.get("type"))) {
            workflow.complete(row, "SYSTEM", 0);
        }
        return detail(no, 0, true);
    }

    Map<String, Object> outboundDelivered(String no, AftersaleWorkflow.Delivery body) {
        return tx.execute(status -> workflow.delivered(lockedCase(no), body, Instant.now()));
    }

    private Map<String, Object> lockedCase(String no) {
        var rows = jdbc.queryForList("SELECT * FROM aftersale_order WHERE aftersale_no=? FOR UPDATE", no);
        if (rows.isEmpty()) throw new BusinessException("AS40401", "售后单不存在");
        return rows.getFirst();
    }

    Lookup lookup(long buyerId, String orderNo, String aftersaleNo) {
        if (buyerId <= 0 || (orderNo == null && aftersaleNo == null)
                || (orderNo != null && (orderNo.isBlank() || orderNo.length() > 64))
                || (aftersaleNo != null && (aftersaleNo.isBlank() || aftersaleNo.length() > 64))) {
            throw new BusinessException("AS40013", "请提供买家以及订单号或售后单号");
        }
        String sql = """
                SELECT order_no,aftersale_no,sub_order_no,merchant_id,type,status,workflow_stage
                FROM aftersale_order WHERE user_id=? AND
                """ + (aftersaleNo != null ? "aftersale_no=?" : "order_no=?") + " ORDER BY id LIMIT 51";
        var rows = jdbc.query(sql, (rs, i) -> new LookupRow(rs.getString("order_no"),
                new LookupCase(rs.getString("aftersale_no"), rs.getString("sub_order_no"), rs.getLong("merchant_id"),
                        rs.getString("type"), rs.getString("status"), rs.getString("workflow_stage"))),
                buyerId, aftersaleNo != null ? aftersaleNo : orderNo).stream().filter(row ->
                aftersaleNo != null ? aftersaleNo.equals(row.item().aftersaleNo()) : orderNo.equals(row.orderNo())).toList();
        if (rows.isEmpty()) throw new BusinessException("AS40412", "售后单不存在");
        if (orderNo != null && !orderNo.equals(rows.getFirst().orderNo())) {
            throw new BusinessException("AS40914", "订单号与售后单号不匹配");
        }
        return new Lookup(rows.getFirst().orderNo(), buyerId, rows.stream().limit(50).map(LookupRow::item).toList(),
                rows.size() > 50);
    }

    record Lookup(String orderNo, long buyerId, List<LookupCase> cases, boolean truncated) {}
    record LookupCase(String aftersaleNo, String subOrderNo, long merchantId, String type, String status,
                      String workflowStage) {}
    private record LookupRow(String orderNo, LookupCase item) {}

    private void lockOrderItem(long orderItemId) {
        jdbc.update("""
                INSERT INTO aftersale_order_item_lock(order_item_id) VALUES(?)
                ON DUPLICATE KEY UPDATE order_item_id=order_item_id
                """, orderItemId);
        jdbc.queryForList("SELECT order_item_id FROM aftersale_order_item_lock WHERE order_item_id=? FOR UPDATE", orderItemId);
    }

    private ItemLedger computeItemLedger(long orderItemId, Long excludeAftersaleId, int purchasedQty, BigDecimal payableAmount, boolean lock) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, type, quantity, status, requested_amount, approved_amount, actual_refund_amount
                FROM aftersale_order
                WHERE order_item_id=? AND status NOT IN ('CANCELLED','REJECTED')
                """ + (lock ? " FOR UPDATE" : ""), orderItemId);
        int usedQty = 0;
        BigDecimal committedAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            if (excludeAftersaleId != null && excludeAftersaleId == id) {
                continue;
            }
            usedQty += ((Number) r.get("quantity")).intValue();
            BigDecimal actual = asMoney(r.get("actual_refund_amount"));
            if (actual != null) {
                committedAmount = committedAmount.add(actual);
                continue;
            }
            String t = String.valueOf(r.get("type"));
            if (REFUND_TYPES.contains(t)) {
                BigDecimal approved = asMoney(r.get("approved_amount"));
                BigDecimal requested = asMoney(r.get("requested_amount"));
                if (approved != null && approved.signum() > 0) {
                    committedAmount = committedAmount.add(approved);
                } else if (requested != null && requested.signum() > 0) {
                    committedAmount = committedAmount.add(requested);
                }
            }
        }
        int remainingQty = Math.max(0, purchasedQty - usedQty);
        BigDecimal remainingAmount = payableAmount.subtract(committedAmount)
                .max(BigDecimal.ZERO)
                .setScale(2, RoundingMode.HALF_UP);
        return new ItemLedger(usedQty, remainingQty, committedAmount, remainingAmount);
    }

    private static BigDecimal prorateEstimatedAmount(String type, int applyQty, int remainingQty, BigDecimal remainingRefundable) {
        if (!REFUND_TYPES.contains(type) || applyQty <= 0 || remainingQty <= 0 || remainingRefundable.signum() <= 0) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        if (applyQty >= remainingQty) {
            return remainingRefundable.setScale(2, RoundingMode.HALF_UP);
        }
        return remainingRefundable
                .multiply(BigDecimal.valueOf(applyQty))
                .divide(BigDecimal.valueOf(remainingQty), 2, RoundingMode.DOWN);
    }

    private ItemSnapshot resolveItemSnapshot(Map<String, Object> row) {
        ItemSnapshot fromSnap = parseSnapshot(row.get("snapshot_json"));
        if (fromSnap != null) {
            return fromSnap;
        }
        Map<String, Object> owned = tradeOrders.requireOwnedPaidItem(
                ((Number) row.get("user_id")).longValue(),
                String.valueOf(row.get("order_no")),
                ((Number) row.get("order_item_id")).longValue(),
                ((Number) row.get("merchant_id")).longValue(),
                ((Number) row.get("quantity")).intValue());
        int purchasedQty = owned.get("quantity") instanceof Number n ? n.intValue() : ((Number) row.get("quantity")).intValue();
        BigDecimal payable = asMoney(owned.get("payableAmount"));
        return new ItemSnapshot(purchasedQty, payable == null ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : payable);
    }

    private ItemSnapshot parseSnapshot(Object snapshotObj) {
        if (snapshotObj == null) return null;
        String raw = snapshotObj instanceof byte[] bytes
                ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(snapshotObj);
        if (raw.isBlank()) return null;
        try {
            JsonNode node = mapper.readTree(raw);
            if (node.isTextual()) node = mapper.readTree(node.asText());
            if (node.hasNonNull("purchasedQuantity") && node.hasNonNull("payableAmount")) {
                int qty = node.path("purchasedQuantity").asInt();
                BigDecimal payable = new BigDecimal(node.path("payableAmount").asText("0")).setScale(2, RoundingMode.HALF_UP);
                return new ItemSnapshot(qty, payable);
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private Map<String, Object> toListView(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("aftersaleNo", row.get("aftersale_no"));
        out.put("orderNo", row.get("order_no"));
        out.put("orderItemId", row.get("order_item_id"));
        out.put("type", row.get("type"));
        out.put("quantity", row.get("quantity"));
        out.put("status", row.get("status"));
        out.put("workflowStage", row.get("workflow_stage"));
        out.put("subOrderNo", row.get("sub_order_no"));
        out.put("requestedAmount", row.get("requested_amount"));
        out.put("estimatedAmount", row.get("estimated_amount"));
        out.put("approvedAmount", row.get("approved_amount"));
        out.put("approveReason", row.get("approve_reason"));
        out.put("actualRefundAmount", row.get("actual_refund_amount"));
        out.put("createdAt", row.get("created_at"));
        ItemSnapshot snap = parseSnapshot(row.get("snapshot_json"));
        if (snap != null && row.get("order_item_id") instanceof Number n) {
            ItemLedger ledger = computeItemLedger(n.longValue(), null, snap.purchasedQty(), snap.payableAmount(), false);
            out.put("remainingRefundableQty", ledger.remainingQty());
            out.put("remainingRefundableAmount", ledger.remainingAmount());
        }
        return out;
    }

    private void transition(String no, String target, String who, long operator, String reason, boolean merchant) {
        Map<String, Object> row = merchant ? merchant(no) : owned(no, operator);
        transition(row, target, who, operator, reason);
    }

    private void transition(Map<String, Object> row, String target, String who, long operator, String reason) {
        AftersaleStateMachine.require(String.valueOf(row.get("status")), target);
        update(row, target, who, operator, reason);
    }

    private void update(Map<String, Object> row, String target, String who, long operator, String reason) {
        String from = String.valueOf(row.get("status"));
        jdbc.update("UPDATE aftersale_order SET status=?,updated_at=CURRENT_TIMESTAMP WHERE id=?", target, row.get("id"));
        log(((Number) row.get("id")).longValue(), from, target, who, operator, reason);
        row.put("status", target);
    }

    private Map<String, Object> owned(String no, long user) {
        var rows = jdbc.queryForList("SELECT * FROM aftersale_order WHERE aftersale_no=? AND user_id=? FOR UPDATE", no, user);
        if (rows.isEmpty()) throw new BusinessException("AS40401", "售后单不存在");
        return rows.getFirst();
    }

    private Map<String, Object> merchant(String no) {
        long merchant = TenantContext.requireMerchantId();
        var rows = jdbc.queryForList("SELECT * FROM aftersale_order WHERE aftersale_no=? AND merchant_id=? FOR UPDATE", no, merchant);
        if (rows.isEmpty()) throw new BusinessException("AS40401", "售后单不存在");
        return rows.getFirst();
    }

    private Map<String, Object> detail(String no, long user, boolean staff) {
        var rows = jdbc.queryForList(
                """
                SELECT * FROM aftersale_order WHERE aftersale_no=?
                """ + (staff ? "" : " AND user_id=?"),
                staff ? new Object[]{no} : new Object[]{no, user});
        if (rows.isEmpty()) throw new BusinessException("AS40401", "售后单不存在");
        Map<String, Object> raw = rows.getFirst();
        long id = ((Number) raw.get("id")).longValue();
        long orderItemId = ((Number) raw.get("order_item_id")).longValue();

        Map<String, Object> d = new LinkedHashMap<>();
        d.put("aftersaleNo", raw.get("aftersale_no"));
        d.put("orderNo", raw.get("order_no"));
        d.put("orderItemId", orderItemId);
        d.put("type", raw.get("type"));
        d.put("quantity", raw.get("quantity"));
        d.put("reason", raw.get("reason"));
        d.putAll(AftersaleWorkflow.view(raw));
        d.put("subOrderNo", raw.get("sub_order_no"));
        d.put("originalFulfillmentNo", raw.get("original_fulfillment_no"));
        d.put("originalWarehouseId", raw.get("original_warehouse_id"));
        d.put("requestedAmount", raw.get("requested_amount"));
        d.put("estimatedAmount", raw.get("estimated_amount"));
        d.put("approvedAmount", raw.get("approved_amount"));
        d.put("approveReason", raw.get("approve_reason"));
        d.put("actualRefundAmount", raw.get("actual_refund_amount"));
        d.put("createdAt", raw.get("created_at"));
        d.put("updatedAt", raw.get("updated_at"));

        ItemSnapshot snap = parseSnapshot(raw.get("snapshot_json"));
        if (snap != null) {
            ItemLedger ledger = computeItemLedger(orderItemId, null, snap.purchasedQty(), snap.payableAmount(), false);
            d.put("remainingRefundableQty", ledger.remainingQty());
            d.put("remainingRefundableAmount", ledger.remainingAmount());
        }

        List<Map<String, Object>> logRows = jdbc.queryForList(
                "SELECT from_status,to_status,operator_type,reason,created_at FROM aftersale_log WHERE aftersale_id=? ORDER BY created_at, id",
                id);
        List<Map<String, Object>> logs = new ArrayList<>(logRows.size());
        for (Map<String, Object> lr : logRows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("fromStatus", lr.get("from_status"));
            item.put("toStatus", lr.get("to_status"));
            item.put("operatorType", lr.get("operator_type"));
            item.put("reason", lr.get("reason"));
            item.put("createdAt", lr.get("created_at"));
            logs.add(item);
        }
        d.put("logs", logs);
        return d;
    }

    private void log(long id, String f, String t, String who, long op, String reason) {
        jdbc.update(
                "INSERT INTO aftersale_log(id,aftersale_id,from_status,to_status,operator_type,operator_id,reason,created_at) VALUES(?,?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                DistributedId.next(), id, f, t, who, op, reason);
    }

    private static void validateAmountScale(BigDecimal amount) {
        if (amount.stripTrailingZeros().scale() > 2) {
            throw new BusinessException("AS40001", "退款金额精度最多两位小数");
        }
    }

    private static BigDecimal asMoney(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal bd) return bd.setScale(2, RoundingMode.HALF_UP);
        return new BigDecimal(String.valueOf(v)).setScale(2, RoundingMode.HALF_UP);
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        if (b != null && !b.isBlank()) return b.trim();
        return null;
    }

    private String json(Object v) {
        try {
            return mapper.writeValueAsString(v);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> ApiResponse<T> ok(T d, HttpServletRequest r) {
        return ApiResponse.success(d, String.valueOf(r.getAttribute("requestId")));
    }

    private record ItemSnapshot(int purchasedQty, BigDecimal payableAmount) {}
    private record ItemLedger(int usedQty, int remainingQty, BigDecimal committedAmount, BigDecimal remainingAmount) {}

    record Apply(@NotBlank @Size(max = 64) String orderNo, @NotNull Long orderItemId, @NotNull Long merchantId,
                 @NotBlank @Pattern(regexp = "REFUND_ONLY|RETURN_REFUND|EXCHANGE|REPAIR") String type,
                 @Min(1) int quantity, @NotBlank @Size(max = 500) String reason, BigDecimal amount,
                 @Size(max = 64) String fulfillmentNo) {}

    record Review(@NotNull Long orderItemId, @NotNull Long merchantId, @Min(1) @Max(5) int score,
                  @NotBlank String content, boolean anonymous) {}
}
