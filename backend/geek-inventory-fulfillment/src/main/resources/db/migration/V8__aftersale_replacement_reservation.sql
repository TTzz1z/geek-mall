CREATE TABLE inventory_replacement_reservation (
    aftersale_no VARCHAR(64) NOT NULL PRIMARY KEY,
    fulfillment_no VARCHAR(64) NOT NULL,
    order_item_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    warehouse_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    quantity INT NOT NULL CHECK (quantity > 0),
    status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'RESERVED', 'DEDUCTED', 'RELEASED')),
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
);
