-- v6d/v6e 后执行；仅新增窄表，不再次 ALTER 亿级 sync_artifact。
-- 发布事务记录首次转为 REUSED 前的台账字节，供 monitor 撤销已入账的副本字节。
CREATE TABLE IF NOT EXISTS sync_artifact_reuse (
  artifact_id BIGINT NOT NULL,
  hospital_code VARCHAR(32) NOT NULL,
  original_size BIGINT NOT NULL,
  PRIMARY KEY (artifact_id),
  KEY idx_reuse_hospital_bytes (hospital_code, artifact_id, original_size)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 主工程需 SELECT, INSERT, UPDATE；monitor 仅需 SELECT。
-- 全新启用多来源时此表为空。若旧多来源版本已经产生 REUSED，须在停写窗口
-- 按 artifact 主键分批回填并重建 monitor 字节基线，详见 ops/multi-source-ftp.md。
