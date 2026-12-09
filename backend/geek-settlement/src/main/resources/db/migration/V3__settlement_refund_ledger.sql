ALTER TABLE settlement_refund_application
    ADD COLUMN aftersale_no VARCHAR(64) NULL;

CREATE UNIQUE INDEX uk_settlement_refund_aftersale_item
    ON settlement_refund_application (aftersale_no, order_item_id);

CREATE UNIQUE INDEX uk_statement_item_source
    ON settlement_statement_item (source_type, source_id);
