-- v6f 后执行；仅新增窄表（uk 认领台账，v3.68 uk 认领证据批），不 ALTER 既有表。
-- 发布撞 image360 idx_uid 认领跳过（MySQL）与事务 claimed-elsewhere 跳过（Oracle）
-- 两类认领的持久化映射：注册 no-op 出口按 SOP 验证 Oracle 对手资产在场、
-- 可见性验证/周期复核按认领口径核对（认领行不进本检查期望面）。
CREATE TABLE IF NOT EXISTS sync_uk_claim (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  job_id BIGINT NOT NULL,
  document_path VARCHAR(768) NOT NULL,
  sop_instance_uid VARCHAR(128) NOT NULL,
  opponent_ref VARCHAR(160),
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_job_sop (job_id, sop_instance_uid),
  KEY idx_sop (sop_instance_uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 主工程需 SELECT, INSERT, UPDATE（最小授权=仅 id 列的 UPDATE：认账语句
-- INSERT ... ON DUPLICATE KEY UPDATE id = id，MySQL 5.7 对 DUP_UPDATE 引用列
-- 在解析层收 UPDATE_ACL，id=id 值不变不豁免）；无 DELETE（认领事实只增；
-- 源端同路径重新发现的复位走 sync_artifact ODKU，认领行保留为历史审计）。
-- 全新部署即跑；存量部署在换含 v3.68 的包之前执行（先建表无副作用，
-- 空表不改变任何行为）。
