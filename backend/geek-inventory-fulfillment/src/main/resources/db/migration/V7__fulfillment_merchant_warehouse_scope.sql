ALTER TABLE inventory_fulfillment
    DROP INDEX uk_fulfillment_order_warehouse,
    ADD UNIQUE KEY uk_fulfillment_order_merchant_warehouse (order_no, merchant_id, warehouse_id);
