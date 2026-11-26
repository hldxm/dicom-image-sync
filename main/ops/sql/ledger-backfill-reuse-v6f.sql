-- 仅适用于已经运行旧版多来源、已有 REUSED 的库。由 DBA 在主工程和 monitor 停写窗口执行。
-- 全新启用多来源不需要回填。先建 v6f 表；不要在新版 monitor 已入账后补事实。
-- 示例为一批 (0, 1000000]。每批核对成功后将边界推进到下一批，直至维护窗口 MAX(id)。
-- 范围内主键扫描，不使用无索引的全表 state 筛选。回填事实不改业务文件、任务或工件。
SET @reuse_from = 0;
SET @reuse_to = 1000000;

INSERT INTO sync_artifact_reuse (artifact_id, hospital_code, original_size)
SELECT a.id, j.hospital_code, COALESCE(a.file_size, 0)
FROM sync_artifact a JOIN sync_job j ON j.id = a.job_id
WHERE a.id > @reuse_from AND a.id <= @reuse_to AND a.state = 'REUSED'
ON DUPLICATE KEY UPDATE artifact_id = VALUES(artifact_id);

-- 回填完毕之后再启用新版采样/基线。旧 artifact_daily/artifact_total 保留；禁止复制到 v2 表。
