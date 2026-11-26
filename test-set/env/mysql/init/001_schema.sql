CREATE DATABASE IF NOT EXISTS localtest_360 CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
GRANT ALL PRIVILEGES ON localtest_360.* TO 'localtest'@'%';

USE localtest_360;

CREATE TABLE IF NOT EXISTS image360 (
  common_image_id BIGINT NOT NULL AUTO_INCREMENT,
  common_series_id BIGINT,
  series_instance_uid VARCHAR(128),
  instance_number INT,
  sop_instance_uid VARCHAR(128),
  patient_orientation VARCHAR(128),
  image_type VARCHAR(255),
  instance_creation_date DATETIME,
  instance_creation_time VARCHAR(64),
  acquisition_number VARCHAR(64),
  acquisition_date DATETIME,
  acquisition_time VARCHAR(64),
  image_comments VARCHAR(512),
  storage_id INT,
  document_path VARCHAR(1024),
  document_name VARCHAR(512),
  image_position VARCHAR(255),
  receive_time DATETIME,
  modality VARCHAR(32),
  sop_class_uid VARCHAR(128),
  image_height INT,
  image_width INT,
  bits_allocated INT,
  bits_stored INT,
  image_orientation VARCHAR(255),
  transport_status INT,
  parse_status INT,
  file_type VARCHAR(32),
  domain_id VARCHAR(128),
  source_document_path VARCHAR(1024),
  ftp_code VARCHAR(128),
  PRIMARY KEY (common_image_id),
  KEY idx_image_series (domain_id, series_instance_uid),
  KEY idx_image_sop (domain_id, series_instance_uid, sop_instance_uid),
  KEY idx_image_path (domain_id, document_path(255), document_name(255)),
  -- 存量接管批（20260921）部署前置：接管分岔按 source_document_path 前缀
  -- + ftp_code 双作用域查 image360，缺此索引查询全表扫（runbook §7.8 步骤2）。
  KEY idx_image360_sdp (source_document_path(700), ftp_code(64))
) ENGINE=InnoDB;
