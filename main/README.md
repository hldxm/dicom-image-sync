# main — 影像文件同步与注册服务（主工程）

定时直扫各医院 FTP，把影像文件（DICOM 等）下载到本地存储，解析后注册到影像库
（Oracle 三表），使其可以在 360 调阅影像系统上预览。

> 本工程在生产旧链路的基础上按 **v6 解耦版方案**重建：FTP 直扫发现 + MySQL 自有台账驱动，
> 旧任务链与介质三表（`hdsd00_05_02` + DWD 两表）退役，旧链路仅保留为回滚通道。
>
> **脱敏说明**：仓库内的医院编码与名称（`xxx1`…、`医院1`…）、账号密码（`xxx_user` / `xxx_password`）、
> 主机地址（RFC 5737 文档保留地址段）与机构 OID 均为占位值，不对应任何真实环境。

仓库里另有两个平级目录：`monitor/`（只读监控平台）和 `test-set/`（针对本工程产物的黑盒测试集）。

## 技术栈

- Java 8 / Spring Boot 2.2.5 / MyBatis / dynamic-datasource（master=Oracle、360=MySQL 双数据源）
- dcm4che-core 3.3.8（DICOM 解析）、ojdbc6（Oracle JDBC）、commons-net（FTP）

## 业务架构（v6）

```
ScanScheduler（FTP 直扫，逐院快照）
    └─ diff × 台账 → upsert DISCOVERED / 刷新静默锚点 / REGISTERED 新文件 → APPENDING
台账 sync_job（14 态状态机 + 租约围栏）
    ├─ DownloadDispatcher：领取 → 下载/暂存/校验 → 解析 → image360 发布（同事务落 sync_series / 检查级 DICOM 头）
    └─ RegistrationScheduler：静默窗口到期领取 → 注册计划（台账行集血缘）→ Oracle 三表事务 → REGISTERED
AvailabilityVerificationService：注册后立即异步验证 + VerificationScheduler 定期抽样复核
    └─ 失败只告警 + verify_remark 备注（复核通过自愈），绝不回退 REGISTERED
```

| 入口（`job/` 包） | 调度键（缺省） | 说明 |
|---|---|---|
| `ScanScheduler` | `sync.discovery.scheduler-cron`（5min） | FTP 直扫发现，`sync.discovery.enabled` 默认 false（影子期逐院开闸） |
| `DownloadScheduler` | `sync.scheduler.download-cron`（2min） | 下载领取，角色 `sync.roles.download` |
| `RegistrationScheduler` | `sync.scheduler.registration-cron`（3min） | 注册领取，角色 `sync.roles.registration` |
| `VerificationScheduler` | `sync.verification.scheduler-cron`（30min 错峰） | REGISTERED 抽样复核，`sync.verification.scheduler-enabled` 默认 false |
| `StagingRetentionCleaner` / `MetricsReporter` | — | 暂存清理 / 指标输出 |

四个调度入口都受排空门禁约束（`sync.drain.marker-file` 标记文件即停领取，在途自然收尾）。

### 数据面

| 表 | 库 | 角色 |
|---|---|---|
| `sync_job` / `sync_series` / `sync_artifact` / `sync_event` / `sync_scan_cursor` | 360 MySQL | **自有台账**（DDL 见 `ops/sql/ledger-schema-v6.sql`；PR-V4 起增量见 `ledger-alter-v4a.sql`） |
| `image360` | 360 MySQL | 冻结契约（写入口径与旧链路一致） |
| `GENERALSTUDY` / `GENERALSERIES` / `GENERALIMAGE` | Oracle | 冻结契约（注册目标） |
| `hdsd00_05_02` + DWD 两表 | 360/DWD | **退役不删**：仅供回滚通道与审计，新链路不读写 |

状态语义：14 态状态机（`SyncJobState`）替代旧 `dcm_parse_status` 数字码。

### 医院目录（`FrozenHospitalCatalog` 冻结）

医院目录在代码内冻结：10 家医院，每院一个 code 和一个数据域 ID。其中一家医院的 FTP
按模态分账号，拆成 4 个通道码（`xxx5_ct` / `xxx5_dr` / `xxx5_mri` / `xxx5_pet`）——
发现与下载按通道码各跑各的，医院级边界（注册串行、写者互斥、监控聚合）经
`canonicalCode` 归并到医院本体码。

逐院差异（最终目录布局、FTP 端点、静默窗口、验证等级等）全部走
`HospitalProfileProperties`（`sync.hospitals.<code>.*`）配置旋钮，不改代码。

## 目录说明

```
├── ops/
│   ├── sql/                   台账 DDL、增量 ALTER、巡检与切换水印 SQL
│   └── config/                上线用的医院配置片段
├── scripts/                   影子比对导出 SQL
└── src/main/java/.../dicomparser/
    ├── job/                   调度入口（扫描/下载/注册/复核/清理/指标）
    ├── application/           业务编排（发现/下载/发布/注册/验证/切换水印）
    ├── domain/                领域模型与状态机策略
    ├── port/ + adapter/       仓储端口与 Oracle/MySQL/FTP/文件系统实现
    ├── mapper/ + dto/         MyBatis 面（360 台账 / Oracle 三表 / image360）
    ├── contract/              冻结契约（医院目录/四表白名单）
    └── hospital/              逐院最终路径适配
```

## 构建与测试

```bash
mvn clean package   # 产物 target/dicom-parser.jar
mvn clean test      # 全量单测（dev 库门控契约测试自动 skip）
```

首次构建需联网拉依赖：Oracle JDBC 驱动取自 Maven 中央仓库，dcm4che 3.3.x 取自其官方仓库
（pom 中已声明）。

监控端的构建步骤见 [监控平台](../monitor/README.md)。通过本地 FTP 和数据库验证 JAR，见 [黑盒测试](../test-set/README.md)。

仓库内的 `application.yml` 为配置模板。本地运行请使用测试集的回环配置。


切换水印工具通过 `sync.cutover.watermark.enabled=true` 启动，生成 JSON+sha256
附件后进程退出。

## 注意事项

- **排空/回滚**：`sync.drain.marker-file` 建标记即停领取；旧链路保留为回滚通道，可重启。
- 个别医院 FTP 数据滞后，靠静默窗口 + 追加语义（APPENDING）接住迟到文件，
  不再有"延迟三天"的硬编码。
- `sync_event.detail` / `sync_job.message` 只放脱敏短文本（计数/水位/UID 尾码），
  不进患者数据。
