ALTER TABLE settlement_statement
    ADD COLUMN revision BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN data_source VARCHAR(16) NOT NULL DEFAULT 'REVIEW_REQUIRED',
    ADD KEY idx_statement_source_balance (merchant_id, data_source, status);

ALTER TABLE settlement_pending_item
    ADD KEY idx_pending_source_generate (merchant_id, data_source, status, created_at);

UPDATE settlement_statement s
LEFT JOIN (
    SELECT i.statement_id, MIN(p.data_source) AS known_source, MAX(p.data_source) AS max_source,
           MIN(p.merchant_id) AS first_merchant, MAX(p.merchant_id) AS last_merchant,
           COUNT(*) AS item_count, COUNT(p.id) AS matched_count
    FROM settlement_statement_item i
    LEFT JOIN settlement_pending_item p
        ON CAST(p.order_item_id AS CHAR) COLLATE utf8mb4_unicode_ci = i.source_id COLLATE utf8mb4_unicode_ci
    WHERE i.source_type='ORDER_ITEM'
    GROUP BY i.statement_id
) provenance ON provenance.statement_id=s.id
SET s.data_source = CASE
        WHEN provenance.first_merchant=s.merchant_id AND provenance.last_merchant=s.merchant_id
            AND provenance.item_count=provenance.matched_count
            AND provenance.known_source=provenance.max_source
            AND provenance.known_source IN ('LIVE','SEED') THEN provenance.known_source
        ELSE 'REVIEW_REQUIRED' END,
    s.status = CASE
        WHEN provenance.first_merchant=s.merchant_id AND provenance.last_merchant=s.merchant_id
            AND provenance.item_count=provenance.matched_count
            AND provenance.known_source=provenance.max_source
            AND provenance.known_source IN ('LIVE','SEED') THEN s.status
        ELSE 'REVIEW_REQUIRED' END;

CREATE INDEX idx_statement_export_lines ON settlement_statement_item (statement_id, id);

CREATE TABLE behavioral_event_receipt (
    event_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PRIMARY KEY
);

CREATE TABLE behavioral_ai_turn (
    turn_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PRIMARY KEY,
    actor_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_key VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    cohort_date DATE NOT NULL,
    occurred_sec DECIMAL(22,9) NOT NULL,
    received_ms BIGINT NOT NULL,
    closes_ms BIGINT NOT NULL,
    KEY idx_turn_cohort (cohort_date)
);

CREATE TABLE behavioral_ab_exposure (
    exposure_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PRIMARY KEY,
    assignment_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    experiment_code VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    variant_code VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    actor_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_kind VARCHAR(8) NOT NULL,
    session_key VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    cohort_date DATE NOT NULL,
    occurred_sec DECIMAL(22,9) NOT NULL,
    received_ms BIGINT NOT NULL,
    closes_ms BIGINT NOT NULL,
    UNIQUE KEY uk_behavioral_assignment (assignment_id),
    KEY idx_exposure_cohort (cohort_date, experiment_code),
    KEY idx_exposure_first (experiment_code, actor_key, occurred_sec, exposure_id)
);

CREATE TABLE behavioral_checkout_preview (
    preview_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PRIMARY KEY,
    actor_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_key VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ai_turn_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
    exposure_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
    occurred_sec DECIMAL(22,9) NOT NULL,
    received_ms BIGINT NOT NULL,
    KEY idx_preview_turn (ai_turn_id),
    KEY idx_preview_exposure (exposure_id)
);

CREATE TABLE behavioral_payment (
    order_no VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PRIMARY KEY,
    payment_no VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    preview_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
    actor_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    session_key VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ai_turn_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
    exposure_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
    occurred_sec DECIMAL(22,9) NOT NULL,
    received_ms BIGINT NOT NULL,
    UNIQUE KEY uk_behavioral_payment (payment_no),
    KEY idx_payment_preview (preview_id)
);

ALTER TABLE invoice_application
    ADD COLUMN sub_order_no VARCHAR(64) NULL,
    ADD COLUMN merchant_id BIGINT NULL,
    ADD COLUMN currency CHAR(3) NOT NULL DEFAULT 'CNY',
    ADD COLUMN legacy BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN title_snapshot JSON NULL,
    ADD COLUMN idempotency_key VARBINARY(128) NULL,
    ADD COLUMN request_sub_order_no VARCHAR(64) NULL,
    ADD COLUMN asserted_amount DECIMAL(18,2) NULL,
    ADD COLUMN fenced_sub_order_no VARCHAR(64) NULL,
    ADD COLUMN remaining_amount DECIMAL(18,2) NULL,
    ADD COLUMN failure_code VARCHAR(32) NULL,
    ADD COLUMN failure_message VARCHAR(255) NULL,

    ADD UNIQUE KEY uk_invoice_buyer_idempotency (user_id, idempotency_key),
    ADD UNIQUE KEY uk_invoice_sub_order_fence (fenced_sub_order_no),
    ADD KEY idx_invoice_legacy_order (order_no, legacy),
    ADD KEY idx_invoice_queue (created_at, id);

CREATE TABLE invoice_adjustment (
    refund_no VARCHAR(64) PRIMARY KEY,
    application_no VARCHAR(64) NOT NULL,
    sub_order_no VARCHAR(64) NOT NULL,
    refund_amount DECIMAL(18,2) NOT NULL,
    remaining_amount DECIMAL(18,2) NOT NULL,
    currency CHAR(3) NOT NULL,
    occurred_at TIMESTAMP(3) NOT NULL,
    applied_at TIMESTAMP(3) NULL,
    KEY idx_invoice_pending_adjustment (application_no, sub_order_no, applied_at)
);

CREATE TABLE invoice_application_lock (
    application_no VARCHAR(64) PRIMARY KEY
);
