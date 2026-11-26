# DICOM 影像同步与注册

从多个 FTP 发现检查目录，将影像下载、校验并发布到文件存储，再注册到 Oracle 影像库。MySQL 台账记录每一次状态转移，监控页面展示各来源的进度、失败原因和存储水位。

![监控总览，使用内置模拟数据](monitor/docs/overview.png)

## 运行监控演示

需要 JDK 8、Maven 和 Node.js。默认的 mock 模式自带演示数据。打开两个终端，均从仓库根目录开始。

**终端一 · 后端**

```sh
cd monitor
mvn spring-boot:run
```

**终端二 · 前端**

```sh
cd monitor/frontend
npm ci
npm run dev
```

在浏览器打开 <http://localhost:5173>。可从总览进入医院详情，查看积压趋势，也可以在失败明细中按医院或原因筛选。

## 同步过程中的三个问题

- **两个来源提供同一张影像。** 服务按医院和 SOP Instance UID 查找逻辑影像，校验归属和内容摘要后复用已发布的文件。每个 FTP 副本继续保留独立的处理记录。[多来源同步设计](main/ops/multi-source-ftp.md)
- **一次检查的文件分批到达。** 首批进入静默窗口后才注册。后续扫描发现新文件时，已注册的检查进入追加流程。下载和注册分别领取台账任务，租约与令牌约束写入。[主服务架构](main/README.md)
- **如何验证重试确实恢复。** 黑盒测试使用合成 DICOM 文件、本地 FTP、MySQL 和 Oracle，对照源文件、发布结果、数据库状态与事件。完整用例目录包含 55 个场景族、1,223 个用例实例。[测试集与运行方法](test-set/README.md)

## 工程目录

| 目录 | 用途 | 技术 |
|---|---|---|
| [main](main/) | FTP 发现、校验发布、Oracle 注册和可见性验证 | Java 8、Spring Boot、MyBatis、dcm4che |
| [monitor](monitor/) | 模拟演示与实时监控 | Spring Boot、Vue 3、Element Plus、ECharts |
| [test-set](test-set/) | 主服务 JAR 的端到端测试 | Python、Docker Compose、MySQL、Oracle XE |

## 构建与验证

在 `main/` 下执行 `mvn clean package`，运行单元测试并生成 `target/dicom-parser.jar`。需要开发库的两项测试由显式开关控制。

在 `test-set/` 下创建并激活 Python 3.10+ 虚拟环境，执行 `python -m pip install -r requirements.txt` 和 `python -m sync_testset selftest` 可验证测试框架。连接数据库并验证主服务的步骤见 [端到端测试说明](test-set/README.md)。

仓库中的机构名称、主机示例及演示数据用于本地展示。监控截图来自 mock 模式，测试影像由测试程序生成。
