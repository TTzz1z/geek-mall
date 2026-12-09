ALTER TABLE aftersale_order ADD COLUMN workflow_stage VARCHAR(32) NULL;
ALTER TABLE aftersale_order ADD COLUMN sub_order_no VARCHAR(64) NULL;
ALTER TABLE aftersale_order ADD COLUMN sku_id BIGINT NULL;
ALTER TABLE aftersale_order ADD COLUMN original_fulfillment_no VARCHAR(64) NULL;
ALTER TABLE aftersale_order ADD COLUMN original_warehouse_id BIGINT NULL;
ALTER TABLE aftersale_order ADD COLUMN return_carrier_code VARCHAR(64) NULL;
ALTER TABLE aftersale_order ADD COLUMN return_tracking_no VARCHAR(128) NULL;
ALTER TABLE aftersale_order ADD COLUMN workflow_reason VARCHAR(500) NULL;
ALTER TABLE aftersale_order ADD COLUMN outbound_carrier_code VARCHAR(64) NULL;
ALTER TABLE aftersale_order ADD COLUMN outbound_tracking_no VARCHAR(128) NULL;
ALTER TABLE aftersale_order ADD COLUMN outbound_outcome VARCHAR(32) NULL;
ALTER TABLE aftersale_order ADD COLUMN outbound_shipped_at TIMESTAMP(3) NULL;
ALTER TABLE aftersale_order ADD COLUMN outbound_delivered_at TIMESTAMP(3) NULL;

UPDATE aftersale_order
SET workflow_stage = CASE WHEN status='COMPLETED' THEN 'COMPLETED' ELSE 'LEGACY_PENDING' END
WHERE type IN ('EXCHANGE','REPAIR') AND status<>'CANCELLED';

CREATE INDEX idx_aftersale_lookup ON aftersale_order(user_id, order_no, id);
CREATE INDEX idx_aftersale_auto_close ON aftersale_order(workflow_stage, outbound_delivered_at);

CREATE TABLE aftersale_workflow_request (
  aftersale_id BIGINT NOT NULL,
  operation VARCHAR(32) NOT NULL,
  key_digest CHAR(64) NOT NULL,
  request_body TEXT NOT NULL,
  response_body TEXT NOT NULL,
  PRIMARY KEY(aftersale_id, operation, key_digest)
);

CREATE TABLE aftersale_inventory_command (
  aftersale_id BIGINT NOT NULL,
  command_type VARCHAR(16) NOT NULL,
  next_attempt_at TIMESTAMP(3) NOT NULL,
  deadline_at TIMESTAMP(3) NULL,
  attempts INT NOT NULL DEFAULT 0,
  done BOOLEAN NOT NULL DEFAULT FALSE,
  PRIMARY KEY(aftersale_id, command_type)
);
CREATE INDEX idx_aftersale_inventory_due ON aftersale_inventory_command(done, next_attempt_at);
