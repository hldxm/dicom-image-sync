-- =====================================================================
-- 台账增量 ALTER（PR-V4 段，配合 ledger-schema-v6.sql 使用）
-- 适用：已按 PR-V1 建了四表（sync_job / sync_artifact / sync_event /
--       sync_scan_cursor）的库——dev 203.0.113.68 已满足；
--       全新建库直接跑 ledger-schema-v6.sql，不要跑本文件。
-- 内容：① sync_series 新表（Series 行集血缘，代码设计 4.7）
--       ② sync_job 追加检查级 DICOM 元数据 11 列（GENERALSTUDY 血缘）
-- 幂等性：MySQL 的 ADD COLUMN 无 IF NOT EXISTS——重复执行会报
--       Duplicate column 错误但不产生半改状态；执行前可先查：
--       SHOW COLUMNS FROM sync_job LIKE 'patient_id';
-- 只加列/建表，不动既有列与索引；执行者：用户（DBeaver 只读约束
-- 除外——此脚本在 dev 库手工执行，生产切换时另行走变更流程）。
-- =====================================================================

-- ① Series 级元数据：解析段按文件内实际 Series UID 聚合（uk 幂等、
--    首写为准、只增不改）；注册计划只为有可注册影像的 Series 组装 Oracle 行
CREATE TABLE sync_series (
    id                        BIGINT       NOT NULL AUTO_INCREMENT,
    job_id                    BIGINT       NOT NULL,
    series_instance_uid       VARCHAR(128) NOT NULL COMMENT '(0020,000E)，文件内实际值',
    ftp_code                  VARCHAR(32)  NULL COMMENT '归属判定的端点码（发现层配置）',
    modality                  VARCHAR(16)  NULL COMMENT '(0008,0060)',
    series_number             VARCHAR(32)  NULL COMMENT '(0020,0011)',
    series_date               DATETIME(3)  NULL COMMENT '(0008,0021)',
    series_time               VARCHAR(16)  NULL COMMENT '(0008,0031)',
    series_description        VARCHAR(256) NULL COMMENT '(0008,103E)',
    patient_position          VARCHAR(16)  NULL COMMENT '(0018,5100)',
    protocol_name             VARCHAR(64)  NULL COMMENT '(0018,1030)',
    performing_physicians_name VARCHAR(128) NULL COMMENT '(0008,1050)',
    operators_name            VARCHAR(128) NULL COMMENT '(0008,1072)',
    body_part_examined        VARCHAR(64)  NULL COMMENT '(0018,0015)',
    laterality                VARCHAR(8)   NULL COMMENT '(0020,0060)',
    slices_spacing            VARCHAR(32)  NULL COMMENT '(0018,0088) SpacingBetweenSlices',
    institution_name          VARCHAR(128) NULL COMMENT '(0008,0080)',
    created_at                DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_job_series (job_id, series_instance_uid),
    KEY idx_series_uid (series_instance_uid)
) COMMENT = 'Series 级元数据（解析段聚合，注册行集血缘）';

-- ② sync_job 检查级 DICOM 元数据（列顺序与 ledger-schema-v6.sql 对齐：
--    全部 AFTER verify_remark 依次追加，NULL 不覆盖既有值）
ALTER TABLE sync_job
    ADD COLUMN patient_id                VARCHAR(64)  NULL COMMENT '(0010,0020)' AFTER verify_remark,
    ADD COLUMN patient_name              VARCHAR(128) NULL COMMENT '(0010,0010)；null 注册时按旧契约时间戳占位' AFTER patient_id,
    ADD COLUMN patient_birth_date        DATETIME(3)  NULL COMMENT '(0010,0030)' AFTER patient_name,
    ADD COLUMN patient_sex               VARCHAR(16)  NULL COMMENT '(0010,0040)' AFTER patient_birth_date,
    ADD COLUMN patient_age               VARCHAR(32)  NULL COMMENT '(0010,1010)' AFTER patient_sex,
    ADD COLUMN study_date                DATETIME(3)  NULL COMMENT '(0008,0020)' AFTER patient_age,
    ADD COLUMN study_time                VARCHAR(16)  NULL COMMENT '(0008,0030)；null 注册时按旧契约写 00:00:00' AFTER study_date,
    ADD COLUMN accession_number          VARCHAR(64)  NULL COMMENT '(0008,0050)' AFTER study_time,
    ADD COLUMN referring_physicians_name VARCHAR(128) NULL COMMENT '(0008,0090)' AFTER accession_number,
    ADD COLUMN study_description         VARCHAR(256) NULL COMMENT '(0008,1030)' AFTER referring_physicians_name,
    ADD COLUMN study_id                  VARCHAR(64)  NULL COMMENT '(0020,0010)' AFTER study_description;

-- 执行后核对（应各返回 1 行 / 11 行）：
-- SHOW TABLES LIKE 'sync_series';
-- SHOW COLUMNS FROM sync_job LIKE 'patient_%';  -- patient_id/name/birth_date/sex/age = 5
-- SHOW COLUMNS FROM sync_job LIKE 'study_%';    -- study_date/time/description/id = 4
-- SHOW COLUMNS FROM sync_job LIKE 'accession_number';
-- SHOW COLUMNS FROM sync_job LIKE 'referring_physicians_name';
