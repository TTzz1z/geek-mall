package com.geekmall.inventory;

import com.geekmall.common.api.BusinessException;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.regex.Pattern;

@Service
class ReplacementReservationService {
    private static final Pattern CASE_NUMBER = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private final JdbcTemplate jdbc;
    private final InventoryService inventory;

    ReplacementReservationService(JdbcTemplate jdbc, InventoryService inventory) {
        this.jdbc = jdbc;
        this.inventory = inventory;
    }

    @Transactional
    Result reserve(String aftersaleNo, Scope scope) {
        Status existing = lockReservation(aftersaleNo, scope);
        if (existing == Status.RESERVED || existing == Status.DEDUCTED) {
            return new Result(aftersaleNo, existing, scope.quantity(), true);
        }
        if (existing == Status.RELEASED) {
            throw new BusinessException("IV40906", "换货预占已关闭");
        }

        int updated = jdbc.update("""
                UPDATE inventory_sku_stock
                SET locked_qty=locked_qty+?, version=version+1, updated_at=CURRENT_TIMESTAMP
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                  AND physical_qty-locked_qty-defective_qty>=?
                  AND EXISTS (SELECT 1 FROM inventory_warehouse WHERE id=? AND status='ENABLED')
                """, scope.quantity(), scope.merchantId(), scope.warehouseId(), scope.skuId(),
                scope.quantity(), scope.warehouseId());
        if (updated != 1) {
            throw new BusinessException("IV40901", "原履约仓的可用换货库存不足");
        }
        return recordChange(aftersaleNo, scope, Status.RESERVED, "AFTERSALE_REPLACEMENT_RESERVE", 0, scope.quantity());
    }

    @Transactional
    Result deduct(String aftersaleNo, Scope scope) {
        Status existing = lockReservation(aftersaleNo, scope);
        if (existing == Status.DEDUCTED) {
            return new Result(aftersaleNo, existing, scope.quantity(), true);
        }
        if (existing != Status.RESERVED) {
            throw new BusinessException("IV40906", "换货预占不可扣减");
        }
        return closeHold(aftersaleNo, scope, Status.DEDUCTED, "AFTERSALE_REPLACEMENT_DEDUCT", scope.quantity());
    }

    @Transactional
    Result release(String aftersaleNo, Scope scope) {
        return switch (lockReservation(aftersaleNo, scope)) {
            case RELEASED -> new Result(aftersaleNo, Status.RELEASED, scope.quantity(), true);
            case DEDUCTED -> throw new BusinessException("IV40906", "换货预占已扣减");
            case RESERVED -> closeHold(aftersaleNo, scope, Status.RELEASED, "AFTERSALE_REPLACEMENT_RELEASE", 0);
            // A cancellation can arrive before a delayed reserve command.
            case PENDING -> updateStatus(aftersaleNo, scope, Status.RELEASED);
        };
    }

    private Status lockReservation(String aftersaleNo, Scope scope) {
        if (!CASE_NUMBER.matcher(aftersaleNo).matches()) {
            throw new BusinessException("IV40006", "售后单号格式无效");
        }
        jdbc.update("""
                INSERT INTO inventory_replacement_reservation
                    (aftersale_no, fulfillment_no, order_item_id, merchant_id, warehouse_id, sku_id, quantity, status)
                VALUES (?,?,?,?,?,?,?,'PENDING')
                ON DUPLICATE KEY UPDATE aftersale_no=aftersale_no
                """, aftersaleNo, scope.fulfillmentNo(), scope.orderItemId(), scope.merchantId(),
                scope.warehouseId(), scope.skuId(), scope.quantity());
        Reservation row = jdbc.queryForObject("""
                SELECT aftersale_no, fulfillment_no, order_item_id, merchant_id, warehouse_id, sku_id, quantity, status
                FROM inventory_replacement_reservation WHERE aftersale_no=? FOR UPDATE
                """, (rs, i) -> new Reservation(rs.getString("aftersale_no"), new Scope(rs.getString("fulfillment_no"),
                rs.getLong("order_item_id"), rs.getLong("merchant_id"), rs.getLong("warehouse_id"),
                rs.getLong("sku_id"), rs.getInt("quantity")), Status.valueOf(rs.getString("status"))), aftersaleNo);
        if (!aftersaleNo.equals(row.aftersaleNo()) || !scope.equals(row.scope())) {
            throw new BusinessException("IV40906", "换货预占范围与原申请不一致");
        }
        if (row.status() == Status.PENDING) {
            verifyFulfillment(scope);
        }
        return row.status();
    }

    private void verifyFulfillment(Scope scope) {
        var shipped = jdbc.queryForList("""
                SELECT i.shipped_qty
                FROM inventory_fulfillment f
                JOIN inventory_fulfillment_item i ON i.fulfillment_id=f.id
                WHERE f.fulfillment_no=? AND f.merchant_id=? AND f.warehouse_id=?
                  AND i.order_item_id=? AND i.sku_id=?
                """, Integer.class, scope.fulfillmentNo(), scope.merchantId(), scope.warehouseId(),
                scope.orderItemId(), scope.skuId());
        if (shipped.isEmpty()) {
            throw new BusinessException("IV40406", "原履约明细不在指定商家及仓库范围内");
        }
        if (scope.quantity() < 1 || scope.quantity() > shipped.getFirst()) {
            throw new BusinessException("IV40906", "换货批准数量超出原履约明细已发货数量");
        }
    }

    private Result closeHold(String aftersaleNo, Scope scope, Status status, String type, int physicalDeduction) {
        int updated = jdbc.update("""
                UPDATE inventory_sku_stock
                SET physical_qty=physical_qty-?, locked_qty=locked_qty-?, version=version+1, updated_at=CURRENT_TIMESTAMP
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=? AND physical_qty>=? AND locked_qty>=?
                """, physicalDeduction, scope.quantity(), scope.merchantId(), scope.warehouseId(),
                scope.skuId(), physicalDeduction, scope.quantity());
        if (updated != 1) {
            throw new BusinessException("IV40906", "换货库存预占状态不一致");
        }
        return recordChange(aftersaleNo, scope, status, type, -physicalDeduction, -scope.quantity());
    }

    private Result recordChange(String aftersaleNo, Scope scope, Status status, String type, int physical, int locked) {
        inventory.stockLog(scope.merchantId(), scope.warehouseId(), scope.skuId(), type, aftersaleNo, physical, locked);
        return updateStatus(aftersaleNo, scope, status);
    }

    private Result updateStatus(String aftersaleNo, Scope scope, Status status) {
        jdbc.update("""
                UPDATE inventory_replacement_reservation SET status=?, updated_at=CURRENT_TIMESTAMP WHERE aftersale_no=?
                """, status.name(), aftersaleNo);
        return new Result(aftersaleNo, status, scope.quantity(), false);
    }

    // The trusted aftersale caller supplies its approved quantity and original fulfillment scope on every command.
    record Scope(@NotBlank @Size(max = 64) String fulfillmentNo, @Positive long orderItemId,
                 @Positive long merchantId, @Positive long warehouseId, @Positive long skuId,
                 @Positive int quantity) {}

    record Result(String aftersaleNo, Status status, int quantity, boolean idempotentReplay) {}

    enum Status { PENDING, RESERVED, DEDUCTED, RELEASED }

    private record Reservation(String aftersaleNo, Scope scope, Status status) {}
}
