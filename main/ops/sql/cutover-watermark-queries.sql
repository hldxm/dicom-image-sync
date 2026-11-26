-- =====================================================================
-- 切换水印工具同款 SQL（代码设计 10.4 / 18.8 交付归档；v6 台账口径）
-- CutoverWatermarkWriter（PR-V5 重建）生成附件时执行的只读查询与此处语句一一对应；
-- 切换流程或审计复核可手工执行同款 SQL 与附件数值比对。
-- 绝不改写任何业务表；回滚读取同一附件并重新核对状态与在途任务。
-- v6：W1/W2 从 hsd00_05_02 状态码迁到 sync_job 14 态；W3 在途核对从
--     "状态 2 查 Oracle" 迁到 "REGISTERING + Study UID 已绑定"；
--     旧排他上界 exclusiveUpperBound 随 lag-days 退役删除（FTP 直扫是全量
--     行集，截面即生成时刻，artifactVersion=2 标记口径变更）。
-- =====================================================================

-- [W0] 单医院 FTP 扫描水位（ScanCursorMapper → 附件 watermarkPath/watermarkMtime）
--      回滚后旧链路/工具A 的接管边界参考（审计截面，不是领取点）
SELECT hospital_code, scan_mode, watermark_path, watermark_mtime,
       last_scan_at, last_success_at
FROM sync_scan_cursor
WHERE hospital_code = '<HOSPITAL_CODE>';

-- [W1] 单医院台账锚点（SyncJobMapper.selectMaxAnchor → maxJobId/maxRegisteredAt）
SELECT MAX(id)            AS max_job_id,
       MAX(registered_at) AS max_registered_at
FROM sync_job
WHERE hospital_code = '<HOSPITAL_CODE>';

-- [W2] 单医院状态截面（SyncJobMapper.selectStateCounts → stateCountsAndOldestTimes）
--      附件摘要：downloadInFlight = 六下载态合计，registrationInFlight = REGISTERING
SELECT state,
       COUNT(*)           AS cnt,
       MIN(first_seen_at) AS oldest_first_seen_at
FROM sync_job
WHERE hospital_code = '<HOSPITAL_CODE>'
GROUP BY state;

-- （W2 摘要的手工等价展开：与新程序 SyncJobStateNames.DOWNLOAD_IN_FLIGHT 同口径）
SELECT SUM(state IN ('DISCOVERED','OBSERVING','READY','TRANSFERRING','STAGED','APPENDING')) AS download_in_flight,
       SUM(state = 'REGISTERING')                                                        AS registration_in_flight,
       MIN(CASE WHEN state IN ('DISCOVERED','OBSERVING','READY','TRANSFERRING','STAGED',
               'APPENDING','REGISTERING') THEN first_seen_at END)                        AS oldest_in_flight
FROM sync_job
WHERE hospital_code = '<HOSPITAL_CODE>';

-- [W3] 在途核对抽样（SyncJobMapper.selectRegisteringForReconciliation，limit=100）
--      REGISTERING + Study UID 已绑定，最老优先；7 天回看过滤在进程内执行
--      （老旧行视为人积压另行处理，不混入附件 committedButRegistering），
--      手工复核时按 first_seen_at 同窗口过滤。
SELECT id, hospital_code, remote_study_root, study_instance_uid,
       state, message, first_seen_at
FROM sync_job
WHERE hospital_code = '<HOSPITAL_CODE>'
  AND state = 'REGISTERING'
  AND study_instance_uid IS NOT NULL
  AND first_seen_at >= DATE_SUB(NOW(), INTERVAL 7 DAY)
ORDER BY first_seen_at ASC, id ASC
LIMIT 100;

-- [W4] 在途核对 Oracle 侧（对 W3 每行执行，Oracle 库；
--      OracleRegistrationRepository.findStudiesByInstanceUid）
--      非空 = Oracle 已提交但台账仍 REGISTERING（D04 崩溃恢复候选，
--      附件 ReconciliationSnapshot.committedButRegistering）
SELECT COMMONSTUDYID, STUDYINSTANCEUID
FROM GENERALSTUDY
WHERE STUDYINSTANCEUID = '<STUDY_INSTANCE_UID>';

-- [W5] 配置快照哈希输入（新程序进程内 sync.* 属性，无法用 SQL 复现）：
--      附件 configurationSha256 = SHA-256(全部 sync.* 生效属性按键字典序 k=v\n 拼接)。
--      人工复核时以附件 JSON 中的角色集合与部署配置比对。

-- [W6] 旧介质表排空核对（手工执行，360 库只读；归档结果进发布记录）
--      切换序（10.4）：接管该院的先决条件 = 状态 0（下载中）与 2（注册中）
--      在该院介质表域下均为 0 行。新程序代码不读介质表（设计约束），
--      此核对由切换流程人工执行并留存截图/导出，不进入水印附件。
--      <DOMAIN_ID> 为该院 image360/介质表共用的域 ID（契约医院目录）。
SELECT dcm_parse_status,
       COUNT(*)      AS cnt,
       MAX(pk)       AS max_pk,
       MAX(write_time) AS last_write_time
FROM hdsd00_05_02
WHERE domain_id = '<DOMAIN_ID>'
GROUP BY dcm_parse_status;

-- [W6b] 旧注册排空细看（仅当 W6 中状态 2 非零时执行）：
--       逐行与 Oracle 提交边界比对，旧事务结束后重跑 W6 至 0。
SELECT pk, report_id, dcm_parse_status, dcm_parse_msg,
       inspect_type_code AS study_instance_uid, write_time
FROM hsd00_05_02
WHERE domain_id = '<DOMAIN_ID>'
  AND dcm_parse_status IN (0, 2)
ORDER BY write_time ASC;

-- ---------- 使用注意 ----------
-- * 截面即生成时刻：v6 无排他上界（旧业务日+lag-days 窗口已随 lag-days 退役）。
-- * 附件校验：<医院code>-cutover-watermark.json + 同名 .sha256；
--   sha256sum -c 校验通过后方可作为发布记录归档；artifactVersion=2 即台账口径。
-- * 新旧医院集合重叠时工具拒绝生成（10.4 双写者防护）：
--   sync.cutover.watermark.legacy-registration-hospitals ∩ 新注册覆盖非空即退出。
--   手工执行 W1-W4 亦应先确认旧注册进程已排除该医院。
-- * 运行方式：sync.cutover.watermark.enabled=true 启动一次性生成后进程退出，
--   不与常驻服务并存。
