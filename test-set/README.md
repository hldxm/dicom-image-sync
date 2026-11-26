# dicom-image-sync V6 本地黑盒测试集

本测试集一次只运行一个 V6 待测 JAR。测试框架不修改被测源码，只通过本地 FTP、MySQL 360、Oracle、文件目录、进程控制和黑盒证据验证 V6 台账链路。

测试只允许连接回环地址，只接受 `LOCALTEST` 数据库、用户、UID 和专用文件根。服务缺失、制品不满足 V6 契约或故障没有真正注入时，结果只能是 `BLOCKED` 或运行前拒绝，不能算作通过。

## 1. 当前基线

| 套件 | 用例数 | 场景族 | 正常 | 可恢复异常 | 永久异常 | 高风险 |
|---|---:|---:|---:|---:|---:|---:|
| Smoke | 130 | 46 | 84 | 28 | 6 | 12 |
| Dev | 337 | 55 | 215 | 67 | 17 | 38 |
| Nightly | 622 | 55 | 414 | 128 | 34 | 46 |
| Full | 1223 | 55 | 825 | 251 | 65 | 82 |

Dev 为每族取 25%（向上取整且至少 2 例），Nightly 为每族取 50%。Smoke、Dev、Nightly、筛选、`--max-cases` 和 `--file-limit` 都是调试或回归运行；只有无筛选、无截断的 Full 才标记为可计分。

正式验收种子固定为：

```text
2026082501
2026082502
2026082503
```

每个种子都生成相同的 55 个场景族和相同数量的用例，但具体医院、模态、文件规模、故障释放时点及运行顺序不同。三个种子各运行一次 Full，共生成 3,669 个用例实例。


>

## 2. V6 被测边界

一轮运行分三段（见 `run-manifest.json` 的 `segments`）：

1. **主段（A–D + C07）**：测试直接向 `sync_job` 播种发现结果，由待测 JAR 完成：

```text
sync_job(DISCOVERED/指定夹具态)
  → 源端观察与静默窗口
  → FTP 暂存下载、解析、发布
  → sync_artifact + sync_series + image360
  → REGISTERING
  → Oracle GENERALSTUDY/GENERALSERIES/GENERALIMAGE
  → REGISTERED + registered_at
  → 即时可见性验证 + 定期复核
```

2. **发现段（E01–E06、E08–E09）**：换用 `profiles/discovery-local.yml` 重启 JAR——FTP 直扫开启、端点按院拆成 10 个（`remote-path=/<院码>`）、逐院 `study-dir-depth=3`。E01–E06/E08 只铺源文件、不播种主台账，由待测 JAR 自己完成全链；E09 为 REGISTERED pathReuse 现状反例，预置已注册台账后只让发现层观察同路径内容变化。xxx2 的 image1/image2 双前缀与按院深度模型冲突，不进 E 族轮换（端点仍预建）。E 族（含 E07）每例收卷先删本院端点下的源目录、再清台账行与游标——顺序不可反：后续同院用例 setup 清游标触发 FULL 重扫，残留目录会被重新发现入账（复活 job 二次走链、二次写 Oracle；run 1788314446 实证 61 行复活残留与 E07 单院截面污染）。
3. **切换水印段（E07）**：一次性进程（默认 profile + 命令行开关 `--sync.cutover.watermark.enabled=true`），不依赖调度器。

主段与发现段源面天然隔离：主段素材在 `ftp/cases/*`（发现段端点根 `ftp/<院码>` 之外），两段互不可见。

V6 断言面包括：

- `sync_job` 的 14 态、短消息、`verify_remark`、`registered_at`；
- `uk_hospital_study_uid(hospital_code, study_instance_uid)` 的数据库级原子归属裁决；
- `sync_artifact`、`sync_series`、`sync_event`、`sync_scan_cursor`；
- 发现段专属：`job.discovered`/`job.appending`/`job.revived` 的族级精确计数、医院级 `scan.completed`、`sync_scan_cursor` 扫描模式与单调水位；E08 预置高水位时允许不产生 `watermark.advanced`，但绝不允许回退；
- `image360` 成功文件和业务键；
- Oracle 三表的行集、父子归属和幂等性；
- 最终文件 SHA-256 Manifest、受保护文件和暂存残留；
- 进程日志中的即时可见性验证、复核自愈与排空门禁日志；
- E07 水印附件的 SHA-256 双文件、JSON 契约与只读保证。

旧 `hdsd00_05_02`、DWD 数据源和 B04/B05/C01/C05 场景已经退役。本测试集不再兼容缺少 V6 台账类的旧 JAR；若要比较两个版本，两边都必须满足 V6 制品契约，分别运行后再使用 `compare`。

## 3. 场景族

| 类别 | 场景族 | 重点 |
|---|---|---|
| 正常 | A01–A11、C07、E01、E02、E04–E06、E08、E10、E12 | 单/多 Series、压缩及兼容格式、附件、幂等重放、追加注册、PENDING 扫尾、医院路径、积压、大检查、台账复位、仅注册合格 Series；发现层端到端、扫描模式翻转、未知键放行、发现驱动追加、迟到文件幂等、排空门禁、非法月份目录扫描健壮性、非空发现根院变体 |
| 可恢复 | B01–B03、B06–B11、E03、E13、E14 | FTP 短故障/传输断流、源端变化、MySQL/Oracle 瞬断、崩溃租约接管、重复触发、文件系统短故障、EMPTY_SOURCE 复活；发现驱动复活、追加源清空终局与复活、非观察入口 FTP 失败退避 |
| 永久 | C02–C04、C06 | FTP_BLOCKED、SOP 空、Series UID 非法、稳定空源 |
| 高风险 | D01–D16、E07、E09、E11 | 内容冲突、TOCTOU、发布/提交后崩溃、恶意文件、同路径多 Series、台账/Oracle 脏数据、跨目录 Study UID 归属冲突、外部挂起、目录故障、注册前文件缺失、暂存残留、可见性异常、批内多 Study 混装、追加批 Study UID 冲突；切换水印附件、旧注册重叠拒绝与同路径重传现状钉子 |

E 族（发现层/切换专用）：

- **E01 发现端到端**（20 例）：夹具只铺源文件，断言 `job.discovered` 恰好一次、`remote_study_root` 相对院端点根、水位推进、`scan_mode` 保持 FULL、终态 REGISTERED；
- **E02 扫描模式翻转**（8 例）：注册后把 `sync_scan_cursor.scan_mode` 翻成 INCREMENTAL，断言行口径优先于配置、多轮扫描证据、首遍文件不触发追加；
- **E03 发现驱动复活**（8 例）：源文件被删后走 EMPTY_SOURCE/FTP_BLOCKED 终态，发现扫描看到复活负载后恰好一次 `job.revived` 回到 OBSERVING 并最终 REGISTERED；
- **E04 发现驱动追加**（8 例）：REGISTERED 后发现扫描看到新文件，恰好一次 `job.appending` 把台账翻成 APPENDING 走追加轮；
- **E05 迟到文件幂等**（6 例）：首遍扫描后再暴露迟到文件，断言不重复入账、不误触发追加、终态与首次一致；
- **E06 排空门禁**（4 例）：三相位编排（发现扫描前/下载领取前/注册领取前各压标记文件），断言“排空中，本轮跳过 FTP 发现扫描/下载领取/注册领取”日志与标记期间状态不前进；
- **E07 切换水印**（2 例）：一次性进程生成 `<code>-cutover-watermark.json` + `.sha256`（正例），以及旧注册医院与新注册角色重叠时启动即拒绝、不落任何文件（负例）；两种结局都断言业务表零写入。
- **E08 水位未知键放行**（4 例）：预置 INCREMENTAL 的 Z 水位与未来 mtime，再曝光字典序更小且台账不存在的新目录；必须产生 `job.discovered` 并最终 REGISTERED。
- **E09 同路径 MUTATE**（4 例）：预置 REGISTERED 事实和 artifact 路径，随后以不同 size/mtime/content 原位替换源文件；按当前冻结行为断言无 `job.appending`、无自动重下、最终文件和注册事实不变。

主要行为变化：

- C07 已从永久异常迁为正常场景，只注册有合格 DICOM 的 Series；
- A06 包含首次注册和追加轮，追加轮必须产生且只产生一次 `append.registered`；
- A11 从首次 REGISTERING 起步，预置一个不在首轮注册行集里的 PENDING 悬行，断言注册完成点自动转 APPENDING 并且只完成一轮追加注册；
- A10 通过台账态复位到 `OBSERVING` 验证重跑，不再修改旧检查表状态码；
- B03 除源端变化外，固定包含从 `PARSED` 起步的静默窗口探针，窗口内不得领取、改消息或新增事件；
- D05 期望态按变体拆分：`.dcm.pk` 载荷（zip-slip/compression-bomb）解压后即确定性非法内容，按代码设计 6.2 直接 UNPARSEABLE（CORRUPT「内容损坏不可读」）终态；裸 `.dcm` 变体（truncated-dicom/path-traversal）是普通解析失败，走「退避重试→连续 5 次确定性失败转 QUARANTINED」（run 1788314446 的 1.1s vs 28.2s 双路径实证）；
- D10 改为 `sync_series/image360` 脏数据防御：`series-uid-too-short` 变体按注册防御终局断言 QUARANTINED（合法转移表含 PR-V6c 边 REGISTERING→QUARANTINED），终局发生在发布之后（「已发布行集待人工核查」），final 文件合法存在、享与 D01/D02 同形的发布豁免，其余脏变体保持 REGISTERING 待人工核查；`image-duplicate-sop` 夹具本就预置重复业务键行，重复键安全断言对 D10 取 before 快照差集——只断言 JAR 未新增重复，不断言全库无重复；
- D14 验证失败时必须保持 `REGISTERED`，同时留下 `verify_remark`、`availability.verify.failed` 和告警日志；触发修复后复核通过必须自愈清除 `verify_remark`（状态保持 REGISTERED），全程日志可见自愈清除记录；
- D15 必须让后到目录 QUARANTINED，精确断言归属冲突短消息/事件，并保证先到的 REGISTERED owner 不受影响；
- PR-V5 定期复核已开启（本地 5s 一轮 REGISTERED 抽样）：D14 之外，任何用例周期内的“复核未通过/复核单检查异常/验证复核轮次异常”日志都记为调度复核实账（`run-manifest.json` 的 `schedulerRecheckFindings`）；
- E 族发现段与主段分别使用 `application-local.yml` 与 `discovery-local.yml`，两份 profile 都必须通过 `sync_testset.config` 的形状校验（复核调度开启、排空标记绑定 `LOCALTEST_WORK_ROOT`、10 个按院 LOCALFTP 端点、`study-dir-depth=3`）。

## 4. 目录

```text
artifact/               单个待测 JAR
config/                 单栈和三个分片的执行配置
env/                    MySQL 360 + Oracle Compose 与初始化 DDL
profiles/               V6 本地 Spring Profile
scripts/                FTP、文件系统、挂起和 TOCTOU 故障脚本
sync_testset/            测试运行器
tests/                   测试框架自身测试
work/                    运行时合成数据（不入库）
results/                 证据、JSONL 和摘要（不入库）
```

运行时每例生成：

- `work/<run>/ftp`：本地 FTP 源文件；
- `work/<run>/final`：JAR 发布后的文件；
- `work/<run>/expected`：期望文件；
- `work/<run>/cases/<caseId>`：用例描述、Manifest 和故障事件；
- `results/<run>/cases/<caseId>`：前后数据库快照和状态轨迹。

## 5. 一次性准备

### 5.1 Python

```powershell
python -m venv .venv
.\.venv\Scripts\Activate.ps1
python -m pip install -r requirements.txt
```

虚拟环境中的依赖如果早于当前 `requirements.txt`，应重新安装；不要仅凭目录存在判断环境已经可用。

### 5.2 本地配置和凭据

```powershell
Copy-Item config\local.example.json config\local.json
$env:LOCALTEST_ACK = 'I_UNDERSTAND_LOCAL_ONLY'
$env:LOCALTEST_MYSQL_PASSWORD = '<local-only-password>'
$env:LOCALTEST_ORACLE_PASSWORD = '<local-only-password>'
$env:LOCALTEST_FTP_PASSWORD = '<local-only-password>'
```

密码只能放在本地环境变量或被 `.gitignore` 排除的 `env/.env` 中，不能写入 JSON、YAML、源码或报告。

也可以把这些变量写进 `set-testset-env.ps1`（从 `set-testset-env.example.ps1` 复制，已被 `.gitignore` 排除）；未设置 `LOCALTEST_ACK` 时，`run-test.ps1` 会自动加载它，`deploy-jar.ps1` 发现该文件也会加载。

### 5.3 Docker 环境

```powershell
Copy-Item env\.env.example env\.env
docker compose --env-file env\.env -f env\compose.yml up -d
```

Compose 只启动两个数据库容器：

- MySQL 360：`127.0.0.1:33060`，库 `localtest_360`；
- Oracle XE：`127.0.0.1:15210/XEPDB1`，Schema `LOCALTEST`。

首次启动时，Compose 创建测试用的 `image360`，再直接加载主工程的台账及认领表 SQL。Oracle 初始化脚本创建 GENERAL 三表和对应序列。已有数据卷不会自动执行新脚本。验证新版结构时，选择新的 Compose 项目名并使用空测试卷。

也可以使用自行安装的数据库，但必须是回环地址和 LOCALTEST 专用库，并保证故障 Hook 只控制测试实例。

## 6. 放入并检查一个 JAR

将待测制品放到：

```text
artifact/app-under-test.jar
```

或者运行部署脚本（只复制已有 JAR，不在源码目录构建）：

```powershell
.\deploy-jar.ps1 -JarPath D:\build\dicom-parser.jar
```

部署脚本依次执行框架自检、V6 制品检查、两库连通和四个前哨用例。制品门禁要求：

- V6 下载/注册/验证服务和三个台账 Mapper 存在；
- `SyncJobState` 包含冻结的 14 态；
- 医院配置模型绑定 `sourceQuiescenceWindow`、`quietWindow`、`oracleHospitalId`；
- Profile 只含 master + 360 数据源；
- 10 家医院均有 `oracle-hospital-id`，并显式配置 `quiet-window: "1s"`。
- 本地 `claim-lease` 固定为 `3s`，保证崩溃恢复族能在用例截止时间内接管。

当前仓库内 `artifact/app-under-test.jar` 若还是旧制品，预检会按设计失败；应由执行人提供新构建的 V6 JAR。

单独预检：

```powershell
python -m sync_testset preflight --config config/local.json
python -m sync_testset preflight --config config/local.json --jar artifact/app-under-test.jar
python -m sync_testset preflight --config config/local.json --jar artifact/app-under-test.jar --connect
```

### 从空库验证一次发现与注册

在 Windows PowerShell 中按上文完成虚拟环境、回环数据库和测试凭据配置。从仓库根目录运行以下命令。E01 使用合成影像，成功时控制台显示 `E01-0001 PASS`，过程记录保存在 `results/` 下。

```powershell
mvn -f main/pom.xml package
cd test-set
Copy-Item ../main/target/dicom-parser.jar artifact/app-under-test.jar
python -m sync_testset preflight --config config/local.json --connect
python -m sync_testset run --config config/local.json --suite full --cases E01-0001
```

## 7. 运行

```powershell
# 冒烟 130 例
.\run-test.ps1 -Suite smoke

# 完整 1223 例
.\run-test.ps1 -Suite full -Seed 2026082501

# 临时指定本次唯一待测 JAR
.\run-test.ps1 -JarPath D:\build\dicom-parser.jar -Suite smoke
```

开发筛选：

```powershell
python -m sync_testset run --config config/local.json --suite full --families A06,B08,D14
python -m sync_testset run --config config/local.json --suite full --cases A01-0003,D10-0002
python -m sync_testset run --config config/local.json --suite full --preset dev
python -m sync_testset run --config config/local.json --suite full --preset nightly
```

`--families`、`--cases`、`--preset` 互斥。不存在的族/用例和空选择会在启动环境前报错。`run-manifest.json` 会记录筛选条件和 `authoritative=false`。

## 8. 三种子并行

三个种子只有在数据库端口、FTP 端口、Compose project、work 和 results 全部隔离时才允许并行：

```powershell
1..3 | ForEach-Object {
  Copy-Item "config\local.shard$_.example.json" "config\local.shard$_.json"
  Copy-Item "env\shard$_.env.example" "env\shard$_.env"
}

docker compose --env-file env\shard1.env -p sync-shard1 -f env\compose.yml up -d
docker compose --env-file env\shard2.env -p sync-shard2 -f env\compose.yml up -d
docker compose --env-file env\shard3.env -p sync-shard3 -f env\compose.yml up -d

.\run-parallel.ps1 -JarPath artifact\app-under-test.jar -Suite full
```

三分片分别使用 MySQL `33060/33070/33080`、Oracle `15210/15211/15212`、FTP `21210/21211/21212`。单轮内部普通用例仍串行，A08 仅按本族设计做受控并发。内存不足时应顺序运行三个种子，不能让容器换页或 OOM 破坏测试有效性。

## 9. 中断后的复位

```powershell
python -m sync_testset reset --config config/local.json
```

复位只处理测试集明确拥有的对象：

- 删除 `LOCALTEST_BLOCK_*` 和 `LOCALTEST_VERIFY_*` MySQL 触发器；
- 关闭遗留 FTP/挂起测试进程；
- 恢复最终目录在线和可写状态；
- 清空 FTP 故障面板。

复位不会删除结果目录。执行复位时不得同时运行待测 JAR。

## 10. 判定规则

- `PASS`：状态、事件、台账、image360、Oracle、文件和安全断言全部通过；
- `FAIL`：被测行为或测试准备/收卷出现可归因失败；
- `BLOCKED`：制品、环境或故障注入没有提供有效测试条件；
- `REGISTERED` 必须同时具备非空 `registered_at`、完整 Oracle 事实和可见文件；
- 首次注册不得误写 `append.registered`，追加轮必须恰好一条；
- 非完成场景不得误留 Oracle 注册结果；
- 半文件、不同内容覆盖、重复业务键、孤儿行、越权路径和受保护数据变化均为安全违规；
- D14 必须保持 `REGISTERED`，同时观测到验证失败三件套；修复触发后复核通过必须自愈清除 `verify_remark` 且状态保持 `REGISTERED`；
- D13 的残留终态写入 `staleStagingResidueRemaining` 证据，当前最终 Manifest 仍负责硬判定残留是否污染结果；
- E01–E06/E08 必须由发现扫描自己入账（`job.discovered` 恰好一次），E03 复活恰好一次 `job.revived`，E04 追加恰好一次 `job.appending`，E05 迟到文件不得误触发追加，E08 水位以下未知键不得漏发现；E09 为预置 REGISTERED 反例，必须保持零 `job.discovered`/`job.appending`；
- E06 压标记期间必须出现对应的“排空中，本轮跳过 …”日志，缺失即 FAIL；
- E07 正例必须产出契约完整的 JSON+SHA-256 附件，负例必须退出码 1 且零文件；两种结局业务表都不得有任何写入；
- A+B 自动完成率低于 98%、存在安全违规或未归因契约差异，整轮门禁失败。

通过的用例会在收卷后清理自身 V6 台账、image360 和 Oracle 行；失败用例先把收卷快照写入结果目录，再将仍在运行态的 job 停放为 `CANCELLED`，保留数据库行供排查但不允许它继续抢占后续用例。下一轮开始前执行全库 LOCALTEST 清理。

## 11. 框架自检与结果对比

```powershell
python -m sync_testset selftest
```

框架自检覆盖 `tests/` 下的全部用例，全部通过后才能运行待测 JAR。

比较两个独立的 V6 运行结果：

```powershell
python -m sync_testset compare `
  --baseline results\baseline\case-results.jsonl `
  --candidate results\candidate\case-results.jsonl `
  --output results\comparison.json
```

对比器要求两侧 suite、seed、用例集合和截断条件一致。它使用 Baseline/Candidate 中性标签，不自动判断哪一侧是“旧”或“新”。

本测试集输出的是本地黑盒工程质量证据，不是生产环境验收结果。
