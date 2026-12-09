ALTER TABLE search_reconcile_log ADD COLUMN deleted_stale_count INT NOT NULL DEFAULT 0;
ALTER TABLE search_reconcile_log ADD COLUMN missing_count INT NOT NULL DEFAULT 0;
ALTER TABLE search_reconcile_log ADD COLUMN stale_count INT NOT NULL DEFAULT 0;
ALTER TABLE search_reconcile_log ADD COLUMN mismatch_count INT NOT NULL DEFAULT 0;
ALTER TABLE search_reconcile_log ADD COLUMN index_count INT NOT NULL DEFAULT 0;
