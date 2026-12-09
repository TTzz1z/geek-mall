ALTER TABLE ab_assignment ADD COLUMN assigned_utc_date DATE NULL;

CREATE INDEX idx_assignment_utc_date ON ab_assignment (assigned_utc_date, experiment_id, variant_code);

CREATE TABLE ab_rendered_exposure (
    exposure_id VARCHAR(36) PRIMARY KEY,
    assignment_id BIGINT NOT NULL,
    experiment_code VARCHAR(64) NOT NULL,
    variant_code VARCHAR(32) NOT NULL,
    page_code VARCHAR(64) NOT NULL,
    page_version VARCHAR(32) NOT NULL,
    actor_key VARCHAR(64) NOT NULL,
    actor_kind VARCHAR(8) NOT NULL,
    session_key VARCHAR(36) NULL,
    recorded_at TIMESTAMP(3) NOT NULL,
    UNIQUE KEY uk_rendered_assignment (assignment_id),
    CONSTRAINT fk_rendered_assignment FOREIGN KEY (assignment_id) REFERENCES ab_assignment(id)
);
