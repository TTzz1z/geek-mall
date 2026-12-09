ALTER TABLE aftersale_order
    ADD COLUMN estimated_amount DECIMAL(18,2) NULL,
    ADD COLUMN approve_reason VARCHAR(500) NULL,
    ADD COLUMN actual_refund_amount DECIMAL(18,2) NULL;

CREATE INDEX idx_aftersale_order_item_status ON aftersale_order (order_item_id, status);

CREATE TABLE aftersale_order_item_lock (
    order_item_id BIGINT PRIMARY KEY
);
