
-- 检查级台账：身份键 = 医院 + FTP 检查目录
CREATE TABLE sync_job (
    id                      BIGINT       NOT NULL AUTO_INCREMENT,
    hospital_code           VARCHAR(32)  NOT NULL,
    remote_study_root       VARCHAR(512) NOT NULL COMMENT 'FTP 检查目录（相对医院根，口径逐院冻结）',
    study_instance_uid      VARCHAR(128) NULL COMMENT '首个文件解析成功后绑定',
    state                   VARCHAR(32)  NOT NULL COMMENT '14 态，见 9.1',
    stable_since            DATETIME(3)  NULL COMMENT '静默窗口锚点：最后一次确认源端无新增文件',
    next_eligible_at        DATETIME(3)  NULL COMMENT '重试退避结束时间',
    claim_token             VARCHAR(64)  NULL,
    claim_expires_at        DATETIME(3)  NULL COMMENT '租约心跳；过期可被重新领取',
    message                 VARCHAR(512) NULL COMMENT 'keepAndExplain 短消息',
    observe_count           INT          NOT NULL DEFAULT 0,
    ftp_failure_count       INT          NOT NULL DEFAULT 0,
    empty_observation_count INT          NOT NULL DEFAULT 0,
    parse_failure_count     INT          NOT NULL DEFAULT 0,
    source_missing_count    INT          NOT NULL DEFAULT 0,
    source_missing_fingerprint VARCHAR(64) NULL COMMENT '源删防抖缺失集合指纹（排序路径 SHA-256 hex；同集连续计数，集合变化重置）',
    verify_remark           VARCHAR(512) NULL COMMENT '注册后只读验证备注；复核通过自动清除',
    -- ===== 检查级 DICOM 元数据（PR-V4：Oracle GENERALSTUDY 血缘，4.7）=====
    -- 解析段聚合（检查内首文件值，冲突即归属冲突）、发布事务内落库；
    -- 注册计划工厂只读台账+image360，不再有 DWD Study 中转。
    patient_id              VARCHAR(64)  NULL COMMENT '(0010,0020)',
    patient_name            VARCHAR(128) NULL COMMENT '(0010,0010)；null 注册时按旧契约时间戳占位',
    patient_birth_date      DATETIME(3)  NULL COMMENT '(0010,0030)',
    patient_sex             VARCHAR(16)  NULL COMMENT '(0010,0040)',
    patient_age             VARCHAR(32)  NULL COMMENT '(0010,1010)',
    study_date              DATETIME(3)  NULL COMMENT '(0008,0020)',
    study_time              VARCHAR(16)  NULL COMMENT '(0008,0030)；null 注册时按旧契约写 00:00:00',
    accession_number        VARCHAR(64)  NULL COMMENT '(0008,0050)',
    referring_physicians_name VARCHAR(128) NULL COMMENT '(0008,0090)',
    study_description       VARCHAR(256) NULL COMMENT '(0008,1030)',
    study_id                VARCHAR(64)  NULL COMMENT '(0020,0010)',
    first_seen_at           DATETIME(3)  NOT NULL,
    last_state_changed_at   DATETIME(3)  NOT NULL,
    registered_at           DATETIME(3)  NULL,
    created_at              DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at              DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    source_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    canonical_job_id BIGINT NULL,
    linked_study_uid VARCHAR(128) NULL,
    KEY idx_canonical_job (canonical_job_id),
    PRIMARY KEY (id),
    UNIQUE KEY uk_hospital_root (hospital_code, source_id, remote_study_root),
    -- 同院一个 Study UID 只允许一条台账血缘（PR-V6a，代码设计 §21 #26）：
    -- 数据库级原子挡跨 job 重复绑定，DuplicateKey → CROSS_JOB_CONFLICT → QUARANTINED；
    -- MySQL 唯一索引允许多 NULL，未绑定 job（study_instance_uid IS NULL）互不冲突。
    UNIQUE KEY uk_hospital_study_uid (hospital_code, study_instance_uid),
    KEY idx_state_stable (state, stable_since),
    KEY idx_study_uid (study_instance_uid),
    -- 监控查询索引（ledger-alter-monitor-idx.sql，2026-10-08）：状态分布/最老在途/积压
    KEY idx_job_hosp_state_first (hospital_code, state, first_seen_at),
    -- 每日吞吐·发现侧与新增检查（详情页 30 天 / overview 24h）
    KEY idx_job_hosp_first_seen (hospital_code, first_seen_at),
    -- 每日吞吐·完成侧（详情页 30 天 registered_at）
    KEY idx_job_hosp_registered (hospital_code, registered_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT = '检查级同步台账';

-- 文件级台账：检查内每个远端文件的处置事实
CREATE TABLE sync_artifact (
    id              BIGINT        NOT NULL AUTO_INCREMENT,
    job_id          BIGINT        NOT NULL,
    remote_path     VARCHAR(512)  NOT NULL COMMENT '相对检查目录的路径+文件名',
    state           VARCHAR(32)   NOT NULL COMMENT 'PENDING/DOWNLOADED/VERIFIED/PUBLISHED/REUSED/FAILED',
    source_mtime    DATETIME(3)   NULL,
    file_size       BIGINT        NULL,
    sha256          CHAR(64)      NULL,
    final_path      VARCHAR(1024) NULL,
    error_class     VARCHAR(64)   NULL COMMENT '内部异常名，仅日志/排查用',
    created_at      DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    image_identity_id BIGINT NULL,
    KEY idx_image_identity (image_identity_id),
    PRIMARY KEY (id),
    UNIQUE KEY uk_job_path (job_id, remote_path),
    KEY idx_job_state (job_id, state),
    KEY idx_state (state)   -- v6b（2026-09-16 监控深审 P1-b）：state-only 过滤走此索引；存量环境迁移见 ledger-alter-v6b.sql
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT = '文件级同步台账';

-- Series 级元数据（PR-V4：Oracle GENERALSERIES 血缘，4.7）
-- 解析段按文件内实际 Series UID 聚合（同 UID 字段冲突即归属冲突），
-- 发布事务内随 image360 同库写入；只增不改（uk 幂等，首写为准）。
-- 注册计划只为有可注册影像的 Series 组装 Oracle 行（4.7 行集差异）。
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
    operators_name            VARCHAR(128) NULL COMMENT '(0008,1070)',
    body_part_examined        VARCHAR(64)  NULL COMMENT '(0018,0015)',
    laterality                VARCHAR(8)   NULL COMMENT '(0020,0060)',
    slices_spacing            VARCHAR(32)  NULL COMMENT '(0018,0088) SpacingBetweenSlices',
    institution_name          VARCHAR(128) NULL COMMENT '(0008,0080)',
    created_at                DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_job_series (job_id, series_instance_uid),
    KEY idx_series_uid (series_instance_uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT = 'Series 级元数据（解析段聚合，注册行集血缘）';

-- 只追加时间线：scan/claim/transition/append/revive/verify 全事件
CREATE TABLE sync_event (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    job_id          BIGINT       NULL COMMENT '医院级事件（scan.completed 等）为空',
    hospital_code   VARCHAR(32)  NOT NULL,
    event_type      VARCHAR(64)  NOT NULL,
    detail          VARCHAR(1024) NULL COMMENT '脱敏摘要：计数/水位/UID 哈希',
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_job_id (job_id, id),
    KEY idx_type_time (event_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT = '同步事件时间线（只追加）';

-- 每院扫描水位与模式
CREATE TABLE sync_scan_cursor (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    hospital_code   VARCHAR(32)  NOT NULL,
    scan_mode       VARCHAR(16)  NOT NULL COMMENT 'INCREMENTAL | FULL',
    watermark_path  VARCHAR(1024) NULL COMMENT '已处理到的最大路径（字典序）',
    watermark_mtime DATETIME(3)  NULL COMMENT '与水位路径绑定的最大可信 mtime',
    last_scan_at    DATETIME(3)  NULL,
    last_success_at DATETIME(3)  NULL,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    source_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    PRIMARY KEY (id),
    UNIQUE KEY uk_hospital (hospital_code, source_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT = 'FTP 扫描水位（path + mtime 双高水位，条件推进）';

CREATE TABLE sync_scan_chunk (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    hospital_code   VARCHAR(32)  NOT NULL,
    chunk_path      VARCHAR(700) NOT NULL COMMENT '相对发现根、无前后斜杠（如 CC/2026/09）',
    chunk_depth     INT          NOT NULL COMMENT '块目录在发现根下的层数（1 起；SPLIT 劈深后为更深层）',
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING | SPLIT | FAILED',
    entry_count     INT          NULL COMMENT '最近一次成功扫描条目数（预算估算）',
    last_scan_at    DATETIME(3)  NULL,
    last_success_at DATETIME(3)  NULL,
    fail_count      INT          NOT NULL DEFAULT 0,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    source_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    PRIMARY KEY (id),
    UNIQUE KEY uk_hospital_chunk (hospital_code, source_id, chunk_path)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT = '分块扫描块状态（块级成功水位/劈分/失败计数）';

CREATE TABLE sync_image_identity (
    id BIGINT NOT NULL AUTO_INCREMENT,
    hospital_code VARCHAR(32) NOT NULL,
    image_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    study_uid VARCHAR(128) NOT NULL,
    series_uid VARCHAR(128) NOT NULL,
    sop_uid VARCHAR(128) NULL,
    patient_id VARCHAR(128) NULL,
    canonical_job_id BIGINT NOT NULL,
    sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    file_size BIGINT NOT NULL,
    final_path VARCHAR(1024) NOT NULL,
    record_series_uid VARCHAR(128) NOT NULL,
    source_document_path VARCHAR(1024) NOT NULL,
    ftp_code VARCHAR(128) NOT NULL,
    storage_id INT NULL,
    published TINYINT(1) NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_hospital_image (hospital_code, image_key),
    KEY idx_hospital_series (hospital_code, series_uid),
    KEY idx_identity_study (hospital_code, study_uid),
    KEY idx_identity_final_path (final_path(191))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='Logical file identity; physical source copies link through sync_artifact';

-- 多来源副本字节修正事实（v6f）
CREATE TABLE IF NOT EXISTS sync_artifact_reuse (
  artifact_id BIGINT NOT NULL,
  hospital_code VARCHAR(32) NOT NULL,
  original_size BIGINT NOT NULL,
  PRIMARY KEY (artifact_id),
  KEY idx_reuse_hospital_bytes (hospital_code, artifact_id, original_size)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
