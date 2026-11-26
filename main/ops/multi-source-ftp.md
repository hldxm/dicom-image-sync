# 同院多个 FTP：配置与上线说明

## 行为

本次改动用于台账扫描、下载、发布和注册链（`FtpScanService` / `LedgerDownloadService`）。

- 一家医院可配置多个 FTP，分别保存游标、扫描块、目录任务和文件副本状态。
- `sync_image_identity` 保存逻辑文件，`sync_artifact.image_identity_id` 关联各 FTP 的物理副本。
- DICOM 按医院、SOP UID 定位逻辑影像，再校验 Study、Series、患者归属及成品 SHA-256。
- 同一影像的副本沿用首次确认的正式路径和 image360 身份；Oracle 继续按既有 UID 执行幂等注册。不会因为来源不同而重复保存正式文件、重复新增业务影像。
- 不同 SOP 恰好映射到同一文件名时，后到的逻辑影像使用完整逻辑键加原扩展名保存；路径预留和正式发布共用路径锁，重试沿用预留结果。已有正式文件保持原样。
- `sync_series` 保留解析得到的原始 Series UID。注册和可见性验证通过已发布的逻辑身份查找 image360 记录，支持旧记录使用不同 Series、不同 FTP/来源目录以及数字 `file_type` 的无扩展名 DICOM。
- 例如第一来源有 100 张，第二来源重合 80 张且独有 20 张，最终得到 120 张逻辑影像。第二来源的 80 张记为 `REUSED`，20 张记为 `PUBLISHED`。
- 附件按 Study、Series、检查内相对路径建立身份，并核对内容。无检查归属的纯附件保留原有等待/人工处置流程；不按内容哈希跨患者合并附件。
- 来源任务完成后继续参与扫描；以后新增的路径仍进入追加链。某个 FTP 失败时，其余来源继续扫描，失败来源至少等待 60 秒再尝试。
- 不使用“一个月”作为排除条件，三个来源的独有文件都可被发现。主来源优先，附加来源按配置顺序扫描。
- 相同 UID 但内容或归属不同仍按冲突处理。已有 `QUARANTINED` / `CANCELLED` 任务不会自动复活。

## 性能边界

第一次遇到一个新的 FTP 副本，仍需下载并核验，不能只凭同名或同大小认定重复。
同一来源已验证的文件，在追加轮中若远端大小、修改时间与记录一致且正式文件 SHA-256 正确，可从本地暂存处理，省去再次 FTP 传输。
该本地复用限于不重写 DICOM 的医院（xxx1 默认符合）；需重写的医院继续传输，避免重复规范化。

沿用现有“已入账路径不可改投”契约：若源端用相同路径、相同大小、相同修改时间替换内容，FTP LIST 无法证明这种变化；此类改投须按现有人工复核流程处理。
来源首次重复核验主要节省正式存储与重复注册，不承诺减少首次下载流量。

## xxx1 配置

**保留当前 `discovery` 块原样**。它代表已有台账来源，内部 `source_id` 固定为空字符串。
不能为了调整优先级，把这块的 FTP 改成另一台服务器，否则旧台账会指向错误来源。

如果现有主来源是 `XXX1FTP_NEW`（10002），新增以下块，与 `discovery` 同级：

```yaml
sync:
  hospitals:
    xxx1:
      # discovery: 保留当前所有配置
      additional-sources:
        - source-id: old-10004
          ftp-code: XXX1FTP_OLD
          scan-mode: FULL
          study-dir-depth: 5
          chunk-depth: 3
          scan-concurrency: 1
        - source-id: archive-50009
          ftp-code: XXX1FTP_50009
          scan-mode: FULL
          study-dir-depth: 5
          chunk-depth: 3
          scan-concurrency: 1
```

上面的深度值仅适用于检查目录形如 `模态/年/月/日/检查` 的五层树；按实际 FTP 根目录和树形填写。
若 FTP 根目录已进入模态或日期层，需要相应减小深度。`discovery-root`、`top-dir-include` 等原有发现配置也可逐来源填写，各来源独立生效、不会继承主来源的发现参数。
`FULL` 便于新来源首次覆盖；程序仍会分块并按既有刷新策略持续扫描。
若现有主来源不是 10002，就保留其身份，并把另外两个来源写入 `additional-sources`。

`ftp-config.ftps` 中每个 `ftp-code` 必须恰好对应一条端点配置。以下为示例端点：

| FTP 编码 | 地址 | 端口 |
| --- | --- | --- |
| XXX1FTP_NEW | 192.0.2.23 | 10002 |
| XXX1FTP_OLD | 192.0.2.23 | 10004 |
| XXX1FTP_50009 | 192.0.2.23 | 50009 |

认证信息只在现有受保护配置中维护，不写入本说明或提交。
TCP / FTP 欢迎语可达不等于账号、根路径、目录深度已经验证；新增来源启用前需确认这些配置。

`source-id` 为 1–32 位小写字母、数字、下划线或短横线，须在同院唯一，入账后保持不变。
同院不能重复配置同一个 `ftp-code`。下载检查并发继续共享医院的 `max-concurrent-exams`；扫描来源在同一轮并行执行，每来源的块并发由其 `scan-concurrency` 控制。来源之间仍分别维护 cursor、块表和台账作用域；单个归档源失败只对该来源退避。
下载限速沿用端点桶：每个来源都应用医院的限速配置，多个端点的总流量可能高于单端点限额。

## 数据库与部署

继续使用项目现有的**单写实例**部署方式。Study 发布与注册互斥是进程内保护，不能据此启动多个写实例。

1. 在隔离的 MySQL 5.7 测试库验证迁移、权限和配置。
2. 运维在主工程停写后，备份并依次执行尚未执行的 `ops/sql/ledger-alter-v6d.sql`、`ops/sql/ledger-alter-v6e.sql`、`ops/sql/ledger-alter-v6f.sql`，再启动新包。v6f 新建副本字节事实表，不再 ALTER `sync_artifact`。
3. 新库使用已更新的 `ops/sql/ledger-schema-v6.sql`，不要再叠加执行 v6d/v6e/v6f。
4. 即便不启用附加来源，新代码的查询也依赖新增列，必须先完成迁移。该迁移不会由应用自动执行。
5. 为主工程数据库账号配置 `sync_image_identity`、`sync_artifact_reuse` 的 SELECT / INSERT / UPDATE 权限；monitor 对 `sync_artifact_reuse` 只需 SELECT。来源下线采用配置排除，不需要增加业务库 DELETE 权限。

迁移保留现有任务、正式文件和 `uk_hospital_study_uid`。主任务持有唯一 Study UID；来源任务通过 `canonical_job_id` / `linked_study_uid` 关联，读取时使用有效 Study UID。
逻辑身份先保留选定的正式路径，`published=0` 表示尚未确认发布；image360 事务成功才将其及来源工件一起标记完成。失败重试继续使用同一路径。
已有成功记录的接管需要读取正式文件头和 SHA-256；缺失或内容不一致不能直接宣告复用。

没有内容核验映射的单来源旧链成功行，仅允许原 Series 或配置变换得到的 Series；任意第三种键在发布预检时按归属冲突处理，避免交接后无限等待注册。

不要在已有附加来源数据后直接恢复旧的唯一索引或运行旧主包；旧代码不能正确解释来源任务。
来源停用前必须处理其在途任务，并同步调整 monitor 的启用来源集合，步骤见下文。来源 ID 不得改投另一端点。

## 观察

`sync_job`、扫描块及现有 monitor 的任务计数现在包含各来源目录任务，并非去重后的业务检查数。
monitor 的医院扫描心跳按最久未尝试的来源聚合，未有尝试记录的来源仍显示异常；具体来源故障需看 `scan.failed` 事件和下面的查询。

```sql
-- 各来源扫描情况
SELECT hospital_code, source_id, last_scan_at, last_success_at, watermark_path
FROM sync_scan_cursor WHERE hospital_code = 'xxx1';

-- 来源任务分布
SELECT source_id, state, COUNT(*) AS source_jobs
FROM sync_job WHERE hospital_code = 'xxx1' GROUP BY source_id, state;

-- 已发布逻辑影像，以及重复副本数
SELECT COUNT(*) AS published_logical_files
FROM sync_image_identity WHERE hospital_code = 'xxx1' AND published = 1;
SELECT j.source_id, a.state, COUNT(*) AS replicas
FROM sync_artifact a JOIN sync_job j ON j.id = a.job_id
WHERE j.hospital_code = 'xxx1' AND a.image_identity_id IS NOT NULL
GROUP BY j.source_id, a.state;
```

## monitor 字节口径与升级

- `download_daily` 的文件数仍是成功侧任务内非 FAILED 的**来源文件记录数**，包含 REUSED；字节排除 REUSED。任务按最近状态推进日归属，注册/追加可能让同一任务在不同活动日出现，不能当作首次 FTP 下载流量。
- `artifact_daily_v2` / `artifact_total_v2` 的文件数仍是台账来源记录数，包含在途和失败记录；字节是扣除已确认 REUSED 的台账近似量。存储占比和累计卡片读取同一份累计字节。文件数不表示去重后的逻辑文件数。
- PENDING 期间尚不知是否重复，字节可以暂时计入；确认 REUSED 后，下一轮小时采样扣回对应日行及已结算累计。主工程发布事务同时写不可变的 `sync_artifact_reuse.original_size`，保留此前入账大小，不改变用于来源指纹核对的 `sync_artifact.file_size`。
- `artifact_byte_window` 保存实际入账区间与已扣字节；普通小时累加、日结算缺口补账和首次基线都有对应区间。字节修正和扣除检查点同事务提交；重跑不重复扣，基线与历史日行交叠也不双扣。
- 后台修正只按主键范围汇总副本窄表，不反复扫描 `sync_artifact` 全历史，不在页面请求时计算。相邻小时区间合并，按日保留。副本窄表仍随重复文件数增长，应观察采样耗时和业务库 I/O；单条查询上限 600 秒，失败保留检查点后重试。
- 这仍是台账字节口径：尚未落盘的文件、规范化前后大小差异和纯附件未建身份等均可能造成近似误差。实际磁盘水位继续使用 df，不按台账反推。

旧统计没有保存完整入账区间，且历史缺口可能被归入下一日，不能安全地用 `first_id..last_id` 猜测并扣款。因此新版使用独立的 v2 表；原 `artifact_daily` / `artifact_total` 保留为历史快照，不自动删除、搬移或套用新口径。新版每日字节曲线从升级日起积累；旧日曲线可查旧表，不能直接复制到 v2。累计/存储占比在新版基线成功前为空。

部署顺序：

1. 先完成 v6d/v6e/v6f 和权限。若之前已经启用旧多来源并产生 REUSED，在维护窗口使用 `ops/sql/ledger-backfill-reuse-v6f.sql` 按主键分批回填；全新启用不需要回填。回填必须完成后再启动新版 monitor，避免已入账后补写不同大小的旧事实。
2. 启动新版 monitor，默认 `sync-monitor.trend-baseline-v2-enabled: false`。旧 `trend-baseline-enabled` / `SYNC_MONITOR_TREND_BASELINE_ENABLED` 不会授权新基线，防止换包意外触发全量读取。
3. 在评估过 I/O 的维护窗口，显式设置 `SYNC_MONITOR_TREND_BASELINE_V2_ENABLED=true`，使每日 00:23 结算建立新基线。它会读取全历史至当日日初锚点，按医院与全局分别聚合，并非轻量元数据查询；单条仍受 600 秒预算约束。若超时，不留下半份基线，排查/实测后再安排窗口，不能凭空承诺分钟级完成。
4. 核对 `artifact_total_v2` 的全局、各院行及 `artifact_byte_window` 的 T 类基线区间成套出现后关闭上述开关。已建立基线只做日增量和副本扣回。备份/恢复时，v2 日表、总表和区间表应作为同一组保持一致，不能单独清理区间表。

## 来源停用与心跳

主工程 yml 与 monitor yml 是两份配置。monitor 的 `active-sources` 按**实际台账医院 code**列出应当扫描的来源，空字符串是原主来源：

```yaml
sync-monitor:
  hospitals:
    - code: xxx1
      # 保留原 name/final-root 等字段
      active-sources:
        xxx1: ["", "old-10004", "archive-50009"]
```

停用 old-10004 的步骤：

1. 查询该来源 `sync_job` 状态分布，等待在途任务结束；失败/扣押任务按现有人工流程处理。摘掉配置不会自动取消任务，未配置来源的在途任务会被拒绝处理。
2. 在计划的配置变更窗口从主工程 `additional-sources` 移除 `old-10004`；同步把 monitor 上面一行改为 `xxx1: ["", "archive-50009"]`，按部署流程使两边配置生效。
3. 保留 `sync_scan_cursor`、`sync_scan_chunk` 和来源任务，便于将来按原 ID 恢复。残留 cursor 不再参与心跳；历史任务与字节仍保留统计。无需 DBA 删除游标，也无需给应用追加 DELETE 权限。
4. 显式列出的来源如果缺 cursor 或 `last_scan_at IS NULL`，仍按 9999 分钟异常处理，避免用其他来源的健康记录掩盖它。未配置 `active-sources` 的医院保持“所有已存在来源取最差”的兼容行为。空来源集合非法，主来源要明确写 `""`。

`last_scan_at` 在进入一次来源扫描时、FTP LIST 之前更新，不必等待该轮完成；`last_success_at` 才是成功完成标记。因此“首轮没完成就一直 NULL”并不准确。真实 NULL 通常是游标刚建立尚未尝试，或该来源一直没得到调度。

启用来源仍取最久未尝试值，超过 60 分钟黄、超过 120 分钟红。各来源顺序执行，长时间归档扫描可能使自己和后续来源的尝试间隔超过两小时；红灯表达尝试间隔超限，不能单凭它判断进程停止。首次追赶时同时观察各来源 `last_scan_at`、`last_success_at`、扫描块推进和 `scan.failed` 事件。不要改成取最新来源来掩盖停扫；大轮次持续超阈值时，应进一步调整块/发现范围并核实 I/O。

## v6d 大表迁移预算

MySQL 5.7 的 ADD COLUMN 会重建 InnoDB 表；`ALGORITHM=INPLACE` 仍会搬动数据。v6d 将列和索引放在同一次 ALTER，并显式指定 `INPLACE, LOCK=NONE`；不支持时失败，不能默默退到 COPY。在线 DDL 仍有元数据锁阶段，不能承诺无等待。[MySQL 5.7 DDL 操作说明](https://docs.oracle.com/cd/E17952_01/mysql-5.7-en/innodb-online-ddl-operations.html)

由运维在维护前收集以下只读数据，避免使用 `COUNT(*)` 全表数行来估磁盘：

```sql
SELECT TABLE_NAME, TABLE_ROWS, DATA_LENGTH, INDEX_LENGTH,
       DATA_LENGTH + INDEX_LENGTH AS allocated_bytes
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = '360_db'
  AND TABLE_NAME IN ('sync_artifact', 'sync_job', 'sync_scan_chunk', 'sync_scan_cursor');
SHOW VARIABLES WHERE Variable_name IN
  ('datadir', 'tmpdir', 'innodb_tmpdir', 'innodb_file_per_table', 'innodb_online_alter_log_max_size');
```

对实际 datadir、tmpdir、innodb_tmpdir 和备份目录分别用 `df -h <实际路径>` 核对真实挂载盘。旧 runbook 的 `idx_image360_sdp` 是单加二级索引，不能把其“新增索引空间/时长”直接套给这次加列重建。

空间由旧表、重建中间表、排序临时文件及日志共同占用；排序空间与中间表可能位于不同盘。官方指出排序临时空间可达到表数据和索引大小，中间表也可能达到原表大小。[MySQL 5.7 DDL 空间说明](https://docs.oracle.com/cd/E17952_01/mysql-5.7-en/innodb-online-ddl-space-requirements.html)

- 令 `S = DATA_LENGTH + INDEX_LENGTH`，`N` 为隔离库按真实行宽/索引测得的新列与索引增量。同盘初步预算可取**额外空闲空间 ≥ 1.2 × (2S + N)**，再加同盘备份和维护期间其他写入增长；这是规划余量，不是 MySQL 的精确上界。不同盘必须分别满足中间表与排序需求，不能相加剩余空间蒙混过关。
- 示例：假定 S=200 GiB、N=8 GiB，先为迁移保留约 490 GiB 空闲；若同盘还要留一份约 200 GiB 备份，约需 690 GiB 空闲。以上是假设例子，不是当前服务器测量。
- 时间按隔离副本演练外推。粗略例子取总有效 I/O 工作量 3S，S=200 GiB 时为 600 GiB；持续有效 20/60 MiB/s 分别约 8.5/2.8 小时，另加索引排序、锁等待、校验和恢复服务时间。首次应准备覆盖最慢演练值及余量的小时级窗口，不能按行数给出固定 ETA。
- 运维按现有流程安排停写、备份和隔离恢复演练；长事务/空间不足时先延后维护。执行前核对 `SHOW CREATE TABLE` / `SHOW INDEX`，完成后核对新列与索引。DDL 与归档追赶、monitor 新基线全量读取分别安排窗口，避免叠加磁盘负载。

## 归档首次追赶预算与错峰

这次语义去重并不跳过第一次跨 FTP 下载。设新来源待处理 B TiB、重复比例 r：首次 FTP 流量仍约 B；最终新增正式数据约 `(1-r)B`，忽略压缩/规范化差异。对已存在的正式文件，准备、发布计划和发布复核会读取 SHA-256，典型复用路径至少约 `3rB` 的正式文件读取，另有暂存写入、暂存读取/解析、LIST 和数据库开销。

只计持续有效网络带宽的下限（1 TiB = 1,048,576 MiB）：

| 新来源数据 | 20 MiB/s | 50 MiB/s | 100 MiB/s |
| --- | --- | --- | --- |
| 1 TiB | 约 14.6 小时 | 约 5.8 小时 | 约 2.9 小时 |
| 5 TiB | 约 72.8 小时 | 约 29.1 小时 | 约 14.6 小时 |

例如 1 TiB、80% 重复，仍需约 1 TiB 网络传输和至少约 2.4 TiB 正式文件读取。两处归档叠加按各自 B 求和；网络表是理想下限，不能作为整体完成承诺。

首次只启用一个附加来源，保留主来源优先顺序，归档 `scan-concurrency: 1` 起步；先用一小段日期范围测得实际吞吐、SHA 读取、暂存峰值及业务延迟，再扩大范围。日期限制只用于分阶段导入，最终需覆盖历史全集。下载并发由医院 `max-concurrent-exams` 共享，应按新片时效留出预算；每 FTP 各有限速桶，不能把医院配置值当成三源总上限。不要在未经端点并发实测前加大并发。

安排在业务低峰，避免与 v6d 重建、新基线、备份同窗。观察源端磁盘/网络、目标盘读写等待、当前检查延迟、失败率和暂存空间。追赶完一个归档再开下一个；如需临时停用，先按上面的来源停用流程处置在途任务，不改来源 ID，不绕过 SHA 校验，也不直接修改已完成副本状态。

## 纯附件冲突边界

未归属 Study/Series 的纯附件不建跨来源身份，这是设计限制；不按全库内容哈希合并不明归属的文件。相同正式路径且同字节可复用，异字节应保留原文件并报内容冲突。

此次核实的实际漏洞是：停放超过 48 小时、尚无 image360 成功行的附件，可能被残留文件清理当作“无主”删除。已禁止对附件和无 Series 文件执行这种清理，包括后来有 Series 的附件重试。异内容不会因为年久就自动覆盖；冲突任务仍需人工核对来源和归属。
