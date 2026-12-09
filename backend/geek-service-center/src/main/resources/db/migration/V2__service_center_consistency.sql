ALTER TABLE service_agent ADD COLUMN active_sessions INT NOT NULL DEFAULT 0 AFTER max_sessions;

UPDATE service_agent a
SET a.active_sessions = (
  SELECT COUNT(*) FROM service_session s
  WHERE s.agent_id = a.id AND s.status IN ('ASSIGNED', 'ACTIVE')
);

ALTER TABLE service_session ADD COLUMN order_no VARCHAR(64) NULL AFTER skill_group_id;
ALTER TABLE service_session ADD COLUMN aftersale_no VARCHAR(64) NULL AFTER order_no;
ALTER TABLE service_session ADD COLUMN reopen_count INT NOT NULL DEFAULT 0 AFTER queue_position;
ALTER TABLE service_session ADD COLUMN idempotency_key VARCHAR(128) NULL AFTER reopen_count;
CREATE UNIQUE INDEX uk_session_idemp ON service_session(user_id, idempotency_key);
CREATE INDEX idx_session_order ON service_session(order_no);
CREATE INDEX idx_session_aftersale ON service_session(aftersale_no);

ALTER TABLE service_ticket ADD COLUMN order_no VARCHAR(64) NULL AFTER merchant_id;
ALTER TABLE service_ticket ADD COLUMN aftersale_no VARCHAR(64) NULL AFTER order_no;
ALTER TABLE service_ticket ADD COLUMN reopen_count INT NOT NULL DEFAULT 0 AFTER status;
ALTER TABLE service_ticket ADD COLUMN sla_breached TINYINT(1) NOT NULL DEFAULT 0 AFTER sla_due_at;
ALTER TABLE service_ticket ADD COLUMN sla_breached_at TIMESTAMP(3) NULL AFTER sla_breached;
ALTER TABLE service_ticket ADD COLUMN closed_at TIMESTAMP(3) NULL AFTER resolved_at;
ALTER TABLE service_ticket ADD COLUMN idempotency_key VARCHAR(128) NULL AFTER closed_at;
CREATE UNIQUE INDEX uk_ticket_idemp ON service_ticket(user_id, idempotency_key);
CREATE INDEX idx_ticket_order ON service_ticket(order_no);
CREATE INDEX idx_ticket_aftersale ON service_ticket(aftersale_no);

CREATE TABLE service_sla_breach (
  id BIGINT PRIMARY KEY,
  ticket_id BIGINT NOT NULL,
  ticket_no VARCHAR(64) NOT NULL,
  order_no VARCHAR(64) NULL,
  aftersale_no VARCHAR(64) NULL,
  priority VARCHAR(32) NOT NULL,
  ticket_status VARCHAR(32) NOT NULL,
  sla_due_at TIMESTAMP(3) NOT NULL,
  breached_at TIMESTAMP(3) NOT NULL,
  overdue_seconds BIGINT NOT NULL DEFAULT 0,
  resolved_at TIMESTAMP(3) NULL,
  trace_status VARCHAR(32) NOT NULL,
  detail VARCHAR(500) NULL,
  created_at TIMESTAMP(3) NOT NULL,
  updated_at TIMESTAMP(3) NOT NULL,
  UNIQUE KEY uk_sla_breach_ticket_due (ticket_id, sla_due_at),
  KEY idx_sla_breach_ticket (ticket_no),
  KEY idx_sla_breach_order (order_no),
  KEY idx_sla_breach_aftersale (aftersale_no),
  KEY idx_sla_breach_status (trace_status, breached_at)
);

CREATE TABLE service_idempotency_record (
  id BIGINT PRIMARY KEY,
  resource_type VARCHAR(32) NOT NULL,
  resource_no VARCHAR(64) NOT NULL,
  action VARCHAR(32) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  response_status VARCHAR(32) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL,
  UNIQUE KEY uk_service_idemp (resource_type, resource_no, action, idempotency_key)
);

CREATE TABLE service_aftersale_stage (
  id BIGINT PRIMARY KEY,
  order_no VARCHAR(64) NOT NULL,
  aftersale_no VARCHAR(64) NULL,
  user_id BIGINT NULL,
  merchant_id BIGINT NULL,
  order_status VARCHAR(32) NULL,
  aftersale_stage VARCHAR(32) NOT NULL,
  source VARCHAR(32) NOT NULL,
  detail VARCHAR(500) NULL,
  synced_at TIMESTAMP(3) NOT NULL,
  updated_at TIMESTAMP(3) NOT NULL,
  UNIQUE KEY uk_stage_aftersale (aftersale_no),
  KEY idx_stage_order (order_no)
);
