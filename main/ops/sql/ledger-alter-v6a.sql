-- =====================================================================
-- 台账增量 ALTER（PR-V6a，配合 ledger-schema-v6.sql 使用）
-- 适用：已按 PR-V1/v4a 建了 sync_job 的库；全新建库直接跑
--       ledger-schema-v6.sql（已含本索引），不要跑本文件。
-- 内容：① sync_job 加同院 Study UID 唯一键（代码设计 §21 #26）
-- 幂等性：ADD INDEX 无 IF NOT EXISTS——重复执行报 Duplicate key
--       名字冲突但不产生半改状态；执行前可先查：
--       SHOW INDEX FROM sync_job WHERE Key_name = 'uk_hospital_study_uid';
-- 前置检查：若历史数据已有同院同 Study UID 的多行（理论上旧链
--       不产生，因为 v6 台账尚未投产），唯一索引会创建失败——
--       失败即暴露脏数据，先人工裁决归属再重建索引：
--       SELECT hospital_code, study_instance_uid, COUNT(*)
--       FROM sync_job WHERE study_instance_uid IS NOT NULL
--       GROUP BY hospital_code, study_instance_uid HAVING COUNT(*) > 1;
-- =====================================================================

-- 同院一个 Study UID 只允许一条台账血缘；未绑定 job（NULL）互不冲突
ALTER TABLE sync_job
    ADD UNIQUE KEY uk_hospital_study_uid (hospital_code, study_instance_uid);
