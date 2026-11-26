-- Apply once after ledger-alter-v6d.sql, while the main writer is stopped.
-- Exact path comparisons use this prefix index; no existing identity or formal file is changed.
ALTER TABLE sync_image_identity ADD KEY idx_identity_final_path (final_path(191));
