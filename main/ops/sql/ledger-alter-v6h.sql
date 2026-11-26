
CREATE TABLE IF NOT EXISTS sync_parked_path_claim (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    path_key       CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
                   COMMENT 'final_path 的 SHA-256 hex（=MySQL sha2(final_path,256)，等值点查主键）',
    final_path     VARCHAR(1024) NOT NULL COMMENT '镜像最终路径（停放落款同值）',
    job_id         BIGINT       NOT NULL,
    remote_path    VARCHAR(512) NOT NULL COMMENT '相对检查根（与 sync_artifact 同口径）',
    product_size   BIGINT       NULL COMMENT '发布成品字节数（停放时取证；NULL=存量回填行，回查时受控补证）',
    product_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '发布成品摘要（停放时随暂存 SHA 取证）',
    released_at    DATETIME(3)  NULL COMMENT '软释放时刻（落款摘除时置位；NULL=在册。账号无 DELETE 权限，清理走 UPDATE；再停放由 ODKU 复活置回 NULL）',
    created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_claim_path_key (path_key),
    KEY idx_claim_job (job_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT = '停放落款路径认领（残骸吸收防删点查＋停放镜像成品证据）';

INSERT INTO sync_parked_path_claim (path_key, final_path, job_id, remote_path)
SELECT sha2(a.final_path, 256), a.final_path, a.job_id, a.remote_path
FROM sync_artifact a
WHERE a.final_path IS NOT NULL
ON DUPLICATE KEY UPDATE path_key = path_key;
