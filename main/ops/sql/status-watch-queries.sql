-- =====================================================================
-- 状态关注查询（标准只读 SQL，代码设计 13.2 / 18.8 交付件；v6 台账口径）
-- 适用库：360 MySQL（sync_job / sync_series / sync_event / image360）
-- 用途：积压、失败、长期重试人工关注原因的日常巡检与验收取证。
-- 约定：全部只读；<HOSPITAL_CODE> 为医院 code 占位（xxx2/xxx3/...，
--       见契约医院目录）；本文件语句与 CutoverWatermarkWriter /
--       VerificationScheduler / 指标快照同口径。
-- v6：断言面从 hsd_exam 状态码迁移到台账 14 态 + sync_event；
--     负码退役（-11/-40 随 DWD 消失、-21/-41 并入 FTP_BLOCKED/EMPTY_SOURCE）。
-- =====================================================================

-- 1. 单医院各状态数量与最老时间（积压与处理年龄，13.2 一期核心项）
SELECT state,
       COUNT(*)             AS cnt,
       MIN(first_seen_at)   AS oldest_first_seen_at
FROM sync_job
WHERE hospital_code = '<HOSPITAL_CODE>'
GROUP BY state;

-- 2. 全部医院在途段积压总览（切换前后对账基线；与水印 W2 同口径）
SELECT hospital_code,
       SUM(state IN ('DISCOVERED','OBSERVING','READY','TRANSFERRING','STAGED')) AS pending_download,
       SUM(state = 'REGISTERING')                                              AS pending_register,
       SUM(state = 'REGISTERED')                                               AS registered_total,
       MIN(CASE WHEN state IN ('DISCOVERED','OBSERVING','READY','TRANSFERRING',
               'STAGED','APPENDING','PARSED','REGISTERING') THEN first_seen_at END) AS oldest_in_flight
FROM sync_job
GROUP BY hospital_code;

-- 3. 停靠失败态明细（近 7 天：FTP_BLOCKED / EMPTY_SOURCE / UNPARSEABLE / QUARANTINED）
SELECT id, hospital_code, remote_study_root, state, message,
       ftp_failure_count, parse_failure_count, first_seen_at, last_state_changed_at
FROM sync_job
WHERE state IN ('FTP_BLOCKED','EMPTY_SOURCE','UNPARSEABLE','QUARANTINED')
  AND last_state_changed_at >= DATE_SUB(NOW(), INTERVAL 7 DAY)
ORDER BY hospital_code, last_state_changed_at DESC;

-- 4. 长期停留在途段的检查（疑似死信：非终态超过 48 小时未迁移）
SELECT id, hospital_code, remote_study_root, state, message, claim_token,
       claim_expires_at, first_seen_at, last_state_changed_at
FROM sync_job
WHERE state IN ('DISCOVERED','OBSERVING','READY','TRANSFERRING','STAGED',
                'PARSED','REGISTERING','APPENDING')
  AND last_state_changed_at < DATE_SUB(NOW(), INTERVAL 48 HOUR)
ORDER BY last_state_changed_at ASC
LIMIT 200;

-- 5. 消息反复关注：同消息长期重试（人工关注原因，13.2）
SELECT hospital_code, state, message, COUNT(*) AS cnt
FROM sync_job
WHERE state IN ('READY','TRANSFERRING','STAGED','PARSED','REGISTERING','APPENDING')
GROUP BY hospital_code, state, message
HAVING cnt >= 5
ORDER BY cnt DESC;

-- 6. image360 传输/解析失败行（按医院域作用域；合格口径=成功 dcm，大小写不敏感）
SELECT domain_id,
       SUM(transport_status <> 1) AS transport_failed,
       SUM(parse_status <> 1)     AS parse_failed,
       SUM(LOWER(file_type) = 'dcm' AND transport_status = 1 AND parse_status = 1) AS registerable_dcm
FROM image360
GROUP BY domain_id;

-- 7. PARSED/REGISTERING 但台账无 Series 行集（注册链路等待原因排查；
--    合格行判定在应用侧，此查询只看"行集是否存在"这一层）
SELECT j.id, j.hospital_code, j.remote_study_root, j.state, j.message,
       j.study_instance_uid, j.first_seen_at
FROM sync_job j
WHERE j.state IN ('PARSED','REGISTERING')
  AND j.hospital_code = '<HOSPITAL_CODE>'
  AND NOT EXISTS (SELECT 1 FROM sync_series s WHERE s.job_id = j.id)
LIMIT 100;

-- 8. 可见性验证失败后的定向核查（12 章：按告警中的 job id 定位）
SELECT id, hospital_code, remote_study_root, state, verify_remark,
       registered_at, last_state_changed_at
FROM sync_job
WHERE id = <JOB_ID>;

-- 9. 复核抽样口径（与 VerificationScheduler.selectRegisteredForRecheck 一致：
--    REGISTERED 近 24h 最新优先限量，样本=20）
SELECT id, hospital_code, remote_study_root, verify_remark,
       registered_at, last_state_changed_at
FROM sync_job
WHERE hospital_code = '<HOSPITAL_CODE>'
  AND state = 'REGISTERED'
  AND registered_at >= DATE_SUB(NOW(), INTERVAL 24 HOUR)
ORDER BY registered_at DESC, id DESC
LIMIT 20;

-- 10. 可见性验证未通过扫描（代码设计 12 章：写 REGISTERED 后验证失败且未自愈名单）
--     备注由验证组件写 sync_job.verify_remark（REGISTERED 守卫、仅此一列），
--     复核通过自动清除；命中行用 #8 按 id 定位，log 以告警行 reportId/traceId 检索。
SELECT hospital_code, verify_remark, COUNT(*) AS cnt,
       MIN(registered_at) AS oldest_registered_at
FROM sync_job
WHERE state = 'REGISTERED'
  AND verify_remark LIKE '可见性验证未通过%'
GROUP BY hospital_code, verify_remark
ORDER BY cnt DESC;

-- 11. 锚点饿死排查（v6 新增）：非终态且 stable_since 长期为 NULL——
--     源端持续变化（正常追加）或锚定轮异常（需人工看 scan 日志）。
SELECT id, hospital_code, remote_study_root, state, first_seen_at, last_state_changed_at
FROM sync_job
WHERE state IN ('DISCOVERED','OBSERVING','PARSED')
  AND stable_since IS NULL
  AND first_seen_at < DATE_SUB(NOW(), INTERVAL 2 HOUR)
ORDER BY first_seen_at ASC
LIMIT 100;

-- 12. 租约过期仍持令牌的在途行（崩溃恢复候选；正常应被下轮同态接管）
SELECT id, hospital_code, remote_study_root, state, claim_token,
       claim_expires_at, first_seen_at, last_state_changed_at
FROM sync_job
WHERE claim_expires_at IS NOT NULL
  AND claim_expires_at < NOW(3)
  AND state IN ('TRANSFERRING','STAGED','REGISTERING','APPENDING')
ORDER BY claim_expires_at ASC
LIMIT 100;

-- 13. 退避计数堆积（失败投影长期重试：高于阈值需人工看 FTP/解析日志）
SELECT id, hospital_code, remote_study_root, state, message,
       ftp_failure_count, parse_failure_count, first_seen_at
FROM sync_job
WHERE ftp_failure_count >= 10
   OR parse_failure_count >= 10
ORDER BY GREATEST(ftp_failure_count, parse_failure_count) DESC
LIMIT 100;

-- 14. 近期失败事件流（sync_event 时间线；append/verify 失败与挂死加固事件运维可见面）
SELECT job_id, hospital_code, event_type, detail, created_at
FROM sync_event
WHERE event_type IN ('availability.verify.failed',
                     'download.dispatch-stalled', 'job.guard-preempted')
   OR detail LIKE '%失败%'
ORDER BY created_at DESC
LIMIT 100;

-- 15. 每日状态面（对照旧 hdsd00_05_02"查看每日下载状态"：按天分状态码；
--     影子期 = 首扫发现进度趋势，ACTIVE 后 = 当日处理动态）
SELECT DATE(first_seen_at) AS day,
       state,
       COUNT(*)            AS cnt
FROM sync_job
WHERE hospital_code = '<HOSPITAL_CODE>'
  AND first_seen_at >= DATE_SUB(NOW(), INTERVAL 30 DAY)
GROUP BY DATE(first_seen_at), state
ORDER BY day DESC, state;

-- 16. 每日注册增量（对照旧 comm.pacs_status"每日影像增量"状态 3；ACTIVE 后有效。
--     分时口径（旧按小时看）：把 DATE() 换成 DATE_FORMAT(registered_at, '%m-%d %H')）
SELECT DATE(registered_at) AS day,
       COUNT(*)            AS registered_cnt
FROM sync_job
WHERE hospital_code = '<HOSPITAL_CODE>'
  AND registered_at IS NOT NULL
  AND registered_at >= DATE_SUB(NOW(), INTERVAL 30 DAY)
GROUP BY DATE(registered_at)
ORDER BY day DESC;
