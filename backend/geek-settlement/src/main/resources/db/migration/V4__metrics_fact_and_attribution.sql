ALTER TABLE settlement_pending_item
    ADD COLUMN user_id BIGINT NULL AFTER merchant_id,
    ADD COLUMN metric_date DATE NULL AFTER status,
    ADD COLUMN data_source VARCHAR(16) NOT NULL DEFAULT 'LIVE' AFTER metric_date;

CREATE INDEX idx_pending_metric_date_source
    ON settlement_pending_item (metric_date, data_source, merchant_id);

UPDATE settlement_pending_item
SET metric_date = DATE(created_at),
    data_source = CASE
        WHEN id IN (93001, 93002, 93003, 93004, 93005) THEN 'SEED'
        ELSE 'LIVE'
    END
WHERE metric_date IS NULL;

ALTER TABLE settlement_refund_application
    ADD COLUMN metric_date DATE NULL AFTER aftersale_no,
    ADD COLUMN data_source VARCHAR(16) NOT NULL DEFAULT 'LIVE' AFTER metric_date;

CREATE INDEX idx_refund_metric_date_source
    ON settlement_refund_application (metric_date, data_source);

UPDATE settlement_refund_application
SET metric_date = DATE(created_at),
    data_source = 'LIVE'
WHERE metric_date IS NULL;

ALTER TABLE analytics_metric_daily
    ADD COLUMN data_source VARCHAR(16) NOT NULL DEFAULT 'LIVE' AFTER dimension;

ALTER TABLE analytics_metric_daily
    DROP INDEX uk_metric,
    ADD UNIQUE KEY uk_metric (metric_date, metric_code, dimension, data_source);

UPDATE analytics_metric_daily
SET data_source = 'SEED'
WHERE metric_date IS NOT NULL
  AND (id % 100) BETWEEN 1 AND 8
  AND id = (TO_DAYS(metric_date) * 100 + (id % 100));
