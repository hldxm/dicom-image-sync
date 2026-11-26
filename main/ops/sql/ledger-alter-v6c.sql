
ALTER TABLE sync_job
    ADD COLUMN source_missing_count INT NOT NULL DEFAULT 0
        AFTER parse_failure_count,
    ADD COLUMN source_missing_fingerprint VARCHAR(64) NULL
        COMMENT '源删防抖缺失集合指纹（排序路径 SHA-256 hex；同集连续计数，集合变化重置）'
        AFTER source_missing_count,
    ALGORITHM=INPLACE,
    LOCK=NONE;
