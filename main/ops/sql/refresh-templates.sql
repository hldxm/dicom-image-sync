-- =====================================================================
-- 状态重刷标准模板（代码设计 18.8 交付件：现有状态查询/重刷标准脚本）
-- 适用库：360 MySQL（hdsd00_05_02）
--
-- ★ 使用规程（缺一不可）：
--   1) 重刷是业务操作：先按审批流程取得确认（工单/变更单号），
--      并与交付（影像平台）确认该检查可重抽；
--   2) 先执行 SELECT（模板 A）核对目标行与当前状态/消息；
--   3) UPDATE（模板 B/C）必须带 pk + domain_id + 当前状态守卫——
--      状态不符时 0 行受影响，不得去掉守卫强行覆盖；
--   4) 在事务中执行并复核受影响行数 = 预期值；消息列同步写入重刷原因；
--   5) 重刷置 0 会触发整批重下（最终文件按 SHA-256 幂等复用，不覆盖）；
--      重刷置 2 直接进入注册（DWD/image360 已完整的行适用）。
-- =====================================================================

-- ---------- 模板 A：重刷前核对（必做，只读） ----------
SELECT pk, report_id, domain_id, dcm_parse_status, dcm_parse_msg, write_time
FROM hdsd00_05_02
WHERE pk IN (<PK列表>)
  AND domain_id = '<DOMAIN_ID>';

-- ---------- 模板 B：置 0 全量重刷（负状态/异常终态 → 重新下载解析注册） ----------
-- 守卫：只允许从负状态重刷回 0（-11/-21/-22/-31/-40/-41/-1/-3/-4）
UPDATE hdsd00_05_02
SET dcm_parse_status = 0,
    dcm_parse_msg    = '重刷-全量:<审批单号>:<原因简述>'
WHERE pk IN (<PK列表>)
  AND domain_id = '<DOMAIN_ID>'
  AND dcm_parse_status < 0;
-- 受影响行数应等于模板 A 中负状态行数；不符立即 ROLLBACK 并人工核查。

-- ---------- 模板 C：置 2 重注册（image360 已完整、仅注册失败的检查） ----------
-- 守卫：只允许从负状态或 0 → 2（0 需先确认 image360 成功行齐全，见
--       status-watch-queries.sql 第 6/7 条）
UPDATE hdsd00_05_02
SET dcm_parse_status = 2,
    dcm_parse_msg    = '重刷-重注册:<审批单号>:<原因简述>'
WHERE pk IN (<PK列表>)
  AND domain_id = '<DOMAIN_ID>'
  AND dcm_parse_status < 0;
-- 如需 0 → 2 的场景，复制本模板并把守卫改为 AND dcm_parse_status = 0，
-- 并在执行前逐检查核对 image360 成功行齐全（避免空注册循环）。

-- ---------- 模板 D：批量审读（重刷前后状态分布对比） ----------
SELECT dcm_parse_status, COUNT(*) AS cnt
FROM hdsd00_05_02
WHERE domain_id = '<DOMAIN_ID>'
GROUP BY dcm_parse_status;

-- ---------- 备注 ----------
-- * 本文件不提供任何 DELETE；image360 历史重复行修复走审批后专项方案。
-- * 新程序对状态 0/2 的领取按 write_time 最老优先 + 业务时区窗口；
--   重刷不修改 write_time，被重刷行会按其原始时间参与排队。
-- * 旧进程仍在写同一医院时禁止重刷该医院（双写者风险，见代码设计 10.4）。
