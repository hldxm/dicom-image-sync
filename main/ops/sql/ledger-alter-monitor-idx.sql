
-- -----------------------------------------------------------------------------
-- 预检 1：现状索引与规模（information_schema，不打 COUNT(*)）
-- -----------------------------------------------------------------------------
SHOW INDEX FROM sync_job;

SELECT table_rows, ROUND(data_length / 1024 / 1024) AS data_mb,
       ROUND(index_length / 1024 / 1024) AS index_mb
FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_name = 'sync_job';

-- -----------------------------------------------------------------------------
-- 预检 2：改前执行计划（应见 type=ALL 全表扫；EXPLAIN 本身不吃锁）
-- 状态分布（overview 全院）
EXPLAIN SELECT hospital_code, state, COUNT(*) cnt FROM sync_job GROUP BY hospital_code, state;
-- 最老在途（在途七态同 LiveCollector.SyncStates.IN_FLIGHT）
EXPLAIN SELECT hospital_code, MIN(first_seen_at) FROM sync_job
WHERE state IN ('DISCOVERED','OBSERVING','READY','TRANSFERRING','STAGED','REGISTERING','APPENDING')
GROUP BY hospital_code;
-- 新增检查（24h）
EXPLAIN SELECT hospital_code, COUNT(*) FROM sync_job
WHERE first_seen_at >= DATE_SUB(NOW(), INTERVAL 24 HOUR) GROUP BY hospital_code;
-- 每日吞吐·发现侧 / 完成侧（详情页形状，IN 按院配 ledger codes 替换）
EXPLAIN SELECT DATE_FORMAT(first_seen_at, '%Y-%m-%d') d, COUNT(*) cnt FROM sync_job
WHERE hospital_code IN ('xxx5','xxx5_ct','xxx5_dr','xxx5_mri')
  AND first_seen_at >= DATE_SUB(NOW(), INTERVAL 30 DAY) GROUP BY d;
EXPLAIN SELECT DATE_FORMAT(registered_at, '%Y-%m-%d') d, COUNT(*) cnt FROM sync_job
WHERE hospital_code IN ('xxx5','xxx5_ct','xxx5_dr','xxx5_mri') AND registered_at IS NOT NULL
  AND registered_at >= DATE_SUB(NOW(), INTERVAL 30 DAY) GROUP BY d;

-- -----------------------------------------------------------------------------
-- 执行（逐条；任一失败即停，不退 COPY）
-- -----------------------------------------------------------------------------
ALTER TABLE sync_job
    ADD KEY idx_job_hosp_state_first (hospital_code, state, first_seen_at),
    ALGORITHM=INPLACE, LOCK=NONE;

ALTER TABLE sync_job
    ADD KEY idx_job_hosp_first_seen (hospital_code, first_seen_at),
    ALGORITHM=INPLACE, LOCK=NONE;

ALTER TABLE sync_job
    ADD KEY idx_job_hosp_registered (hospital_code, registered_at),
    ALGORITHM=INPLACE, LOCK=NONE;

-- -----------------------------------------------------------------------------
-- 验证：重跑预检 2 的五条 EXPLAIN——状态分布应见 Using index（覆盖扫），
-- 其余应见 key=idx_job_hosp_* 与 type=range/ref；再抽 monitor 页面一只医院详情确认无黄条
-- -----------------------------------------------------------------------------
