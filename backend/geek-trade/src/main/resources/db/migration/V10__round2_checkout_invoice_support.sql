ALTER TABLE trade_checkout_snapshot
    ADD COLUMN preview_id VARCHAR(36) NULL,
    ADD COLUMN actor_key VARCHAR(46) NULL,
    ADD COLUMN session_key VARCHAR(36) NULL,
    ADD COLUMN ai_turn_id VARCHAR(255) NULL,
    ADD COLUMN exposure_id VARCHAR(255) NULL,
    ADD UNIQUE KEY uk_checkout_preview_id (preview_id);

ALTER TABLE trade_order
    ADD COLUMN preview_id VARCHAR(36) NULL,
    ADD COLUMN actor_key VARCHAR(46) NULL,
    ADD COLUMN session_key VARCHAR(36) NULL,
    ADD COLUMN ai_turn_id VARCHAR(255) NULL,
    ADD COLUMN exposure_id VARCHAR(255) NULL;

CREATE TABLE trade_invoice_claim (
    application_no VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    sub_order_id BIGINT NOT NULL,
    order_no VARCHAR(64) NOT NULL,
    sub_order_no VARCHAR(64) NOT NULL,
    buyer_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    amount DECIMAL(18,2) NOT NULL,
    created_at TIMESTAMP(3) NOT NULL,
    UNIQUE KEY uk_invoice_claim_sub_order (sub_order_id)
);
