ALTER TABLE ai_turn ADD COLUMN analytics_session_key CHAR(36) NULL;

CREATE TABLE ai_turn_outbox (
    id BIGINT PRIMARY KEY,
    event_id VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    payload_json JSON NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMP(3) NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    published_at TIMESTAMP(3) NULL,
    UNIQUE KEY uk_ai_turn_event_id (event_id),
    UNIQUE KEY uk_ai_turn_completion (aggregate_id,event_type),
    KEY idx_ai_turn_outbox_due (status,next_retry_at)
);
