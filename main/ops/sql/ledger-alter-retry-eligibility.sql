-- Existing databases only: apply once if sync_job has no next_eligible_at column.
-- New installations already include this column in ledger-schema-v6.sql.
ALTER TABLE sync_job ADD COLUMN next_eligible_at DATETIME(3) NULL;
