CREATE DATABASE IF NOT EXISTS sync_monitor DEFAULT CHARSET utf8mb4;
USE sync_monitor;

-- 各院在途积压，小时级采样（积压曲线数据源）
CREATE TABLE IF NOT EXISTS backlog_sample (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  ts DATETIME NOT NULL,
  hospital_code VARCHAR(32) NOT NULL,
  pending INT NOT NULL,
  KEY idx_hosp_ts (hospital_code, ts)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 文件系统已用量，小时级采样（存储外推数据源）
CREATE TABLE IF NOT EXISTS fs_sample (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  ts DATETIME NOT NULL,
  mount VARCHAR(255) NOT NULL,
  total_gb DOUBLE NOT NULL,
  used_gb DOUBLE NOT NULL,
  KEY idx_mount_ts (mount, ts)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS artifact_daily_v2 (
  day DATE NOT NULL,
  hospital_code VARCHAR(32) NOT NULL DEFAULT '',
  files BIGINT NOT NULL,
  bytes BIGINT NOT NULL,
  last_id BIGINT NOT NULL,
  first_id BIGINT NULL COMMENT '不可变日初书签，旧行无记录时保持 NULL',
  PRIMARY KEY (day, hospital_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS artifact_total_v2 (
  hospital_code VARCHAR(32) NOT NULL PRIMARY KEY,
  files BIGINT NOT NULL,
  bytes BIGINT NOT NULL,
  settled_through DATE NOT NULL,
  KEY idx_settled (settled_through)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 今日同步量整点重算（20260923 口径切换；全局行 hospital_code=''，按院行为展示 code）
CREATE TABLE IF NOT EXISTS download_daily (
  day DATE NOT NULL,
  hospital_code VARCHAR(32) NOT NULL DEFAULT '',
  files BIGINT NOT NULL,
  bytes BIGINT NOT NULL,
  PRIMARY KEY (day, hospital_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 吞吐趋势（20260922 夜窗实验）：10 秒采样原始表（raw 14 天）+ 分钟桶 avg/max（180 天）
CREATE TABLE IF NOT EXISTS throughput_sample (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  ts DATETIME NOT NULL,
  net_rx_bps DOUBLE NOT NULL,
  net_tx_bps DOUBLE NOT NULL,
  disk_read_bps DOUBLE NOT NULL,
  disk_write_bps DOUBLE NOT NULL,
  KEY idx_ts (ts)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS throughput_minute (
  minute DATETIME NOT NULL PRIMARY KEY,
  net_rx_avg DOUBLE NOT NULL, net_rx_max DOUBLE NOT NULL,
  net_tx_avg DOUBLE NOT NULL, net_tx_max DOUBLE NOT NULL,
  disk_read_avg DOUBLE NOT NULL, disk_read_max DOUBLE NOT NULL,
  disk_write_avg DOUBLE NOT NULL, disk_write_max DOUBLE NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 监控自身累计运行时长（20260924）：单行 id=1；first_boot_at 首次落行定格，
-- accumulated_seconds 每快照周期检查点回写（跨重启/换包累加、停机不计）
CREATE TABLE IF NOT EXISTS monitor_runtime (
  id TINYINT UNSIGNED NOT NULL PRIMARY KEY,
  first_boot_at DATETIME NOT NULL,
  accumulated_seconds BIGINT NOT NULL,
  updated_at DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 主服务累计运行时长（20260930）：单行 id=1；accumulated_seconds 不含当前跟踪中的
-- 这轮，current_run_start_ms 为该轮进程启动时刻（null=检查点时服务未运行），
-- updated_at 兼作最后确认存活时刻；first_seen_at 首次落行定格
CREATE TABLE IF NOT EXISTS service_runtime (
  id TINYINT UNSIGNED NOT NULL PRIMARY KEY,
  first_seen_at DATETIME NOT NULL,
  accumulated_seconds BIGINT NOT NULL,
  current_run_start_ms BIGINT NULL,
  current_run_identity VARCHAR(128) NULL,
  updated_at DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- v2 从新日界建立 first_id；旧表历史值不自动转换，禁止直接拷贝旧累计。
-- 授权模板（只读 360_db 台账表及副本事实 + 读写 sync_monitor）：
-- CREATE USER 'sync_monitor'@'%' IDENTIFIED BY '<密码>';
-- GRANT SELECT ON 360_db.sync_job        TO 'sync_monitor'@'%';
-- GRANT SELECT ON 360_db.sync_artifact   TO 'sync_monitor'@'%';
-- GRANT SELECT ON 360_db.sync_series     TO 'sync_monitor'@'%';
-- GRANT SELECT ON 360_db.sync_event      TO 'sync_monitor'@'%';
-- GRANT SELECT ON 360_db.sync_scan_cursor TO 'sync_monitor'@'%';
-- GRANT SELECT ON 360_db.sync_scan_chunk TO 'sync_monitor'@'%';
-- GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER ON sync_monitor.* TO 'sync_monitor'@'%';

-- v2: 旧版 artifact_daily/artifact_total 保留为历史快照，不能直接复制为去重口径。
CREATE TABLE IF NOT EXISTS artifact_byte_window (
  day DATE NOT NULL,
  kind CHAR(1) NOT NULL,
  hospital_code VARCHAR(32) NOT NULL,
  first_id BIGINT NOT NULL,
  last_id BIGINT NOT NULL,
  excluded_bytes BIGINT NOT NULL,
  PRIMARY KEY (hospital_code, kind, day, first_id),
  KEY idx_window_end (hospital_code, kind, day, last_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- GRANT SELECT ON 360_db.sync_artifact_reuse TO 'sync_monitor'@'%';
