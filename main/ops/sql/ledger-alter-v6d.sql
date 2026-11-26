-- Multi-source FTP support, MySQL 5.7. Apply once, with the main writer stopped.
-- Deploy this migration before starting the new binary (also for single-source hospitals).
-- Existing rows retain source_id=''; never change the meaning of an established source id.
-- This file is delivered for operator execution. Development does not execute it on servers.
-- Budget the sync_artifact rebuild before execution: ops/multi-source-ftp.md, "v6d 大表迁移预算".
-- MySQL 5.7 ADD COLUMN rebuilds the table even with INPLACE. Check data/tmp volumes separately.

ALTER TABLE sync_job
    ADD COLUMN source_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    ADD COLUMN canonical_job_id BIGINT NULL,
    ADD COLUMN linked_study_uid VARCHAR(128) NULL,
    DROP INDEX uk_hospital_root,
    ADD UNIQUE KEY uk_hospital_root (hospital_code, source_id, remote_study_root),
    ADD KEY idx_canonical_job (canonical_job_id);

ALTER TABLE sync_scan_cursor
    ADD COLUMN source_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    DROP INDEX uk_hospital,
    ADD UNIQUE KEY uk_hospital (hospital_code, source_id);

ALTER TABLE sync_scan_chunk
    ADD COLUMN source_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    DROP INDEX uk_hospital_chunk,
    ADD UNIQUE KEY uk_hospital_chunk (hospital_code, source_id, chunk_path);

ALTER TABLE sync_artifact
    ADD COLUMN image_identity_id BIGINT NULL,
    ADD KEY idx_image_identity (image_identity_id),
    ALGORITHM=INPLACE, LOCK=NONE;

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
    KEY idx_identity_study (hospital_code, study_uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='Logical file identity; physical source copies link through sync_artifact';

-- Keep uk_hospital_study_uid: the canonical job owns the unique Study UID.
-- Source jobs expose COALESCE(study_instance_uid, linked_study_uid) to the application.
-- Do not revert these indexes while secondary-source rows exist: paths can now repeat.
