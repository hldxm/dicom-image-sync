# 影子模式制品与差异比对（待确认 #20 冻结口径）

## 冻结口径（2026-08-26 项目组确认，代码设计 v2.11 §21 #20 附注）

1. **落点**：配置项 `sync.shadow.root`，不写死。
   - 开发环境：仓库外 `local-run/shadow/`
   - 生产环境：`/data/shadow-sync/<runId>/`
   - 与 FileStore 最终根、日志目录互斥；`FileShadowIntentSink` 启动时双向路径重叠校验，`RuntimeSafetyGuard` 生产指纹门禁生效为前置。
2. **脱敏**：JSONL 仅含 UID / 相对路径 / SHA-256 / 标志 / 状态码 / 计数 / 时间；
   患者姓名、患者 ID 等直接标识字段写 `sha256:` 前 16 位哈希（同源两侧可判等值，差异审计不损）；
   普通日志仅 runId / traceId / 数量 / 哈希。
3. **访问者**：指定名单（仓库负责人 + 运维）；目录 750 / 文件 640。
4. **保留**：90 天或随切换发布附件归档孰早；清理责任 = 运维指定人；清理脚本 PR-8 交付。
5. **校验和**：单一 `manifest.sha256`（`"<hex>  shadow-intent.jsonl\n"` 格式，与 sha256sum 兼容）。

## 使用

```yaml
# application.yml（生产 / 开发均通过配置注入，不写死路径）
sync:
  roles:
    download:
      enabled: true
      mode: SHADOW          # ACTIVE 才会写库；SHADOW 零业务表写入
  shadow:
    root: /data/shadow-sync   # 开发用 local-run/shadow
    retention-days: 90
```

影子轮次结束后制品结构：

```
<sync.shadow.root>/<runId>/
  shadow-intent.jsonl    # 每行一条意图记录（FILE_PUBLISH_PLAN / IMAGE360_INTENT / ORACLE_INTENT）
  manifest.sha256        # 单一校验和
```

## 旧链路导出（legacy-export.sql）

在旧链路仍在运行期间，用 `legacy-export.sql` 从 image360 库导出同口径 JSONL
（字段名与影子制品 payload 对齐；直接标识字段同样以 sha256 前 16 位哈希导出）。

## 差异比对

```bash
java -cp <app-jar> com.ykys.dicomparser.tools.ShadowDiffReportTool \
  legacy-export.jsonl <runId>/shadow-intent.jsonl
```

输出三类差异（仅在旧 / 仅在新 / 同键字段不同），退出码 0 = 一致、1 = 有差异、2 = 用法错误。
工具只读两个输入文件，不连数据库。

## 差异处置原则（代码设计 18.4）

- 差异先报告、后归因，未经项目组确认不改变生产行为；
- 归因结论记录在切换评审材料中，影子验证通过是 ACTIVE 上线前置条件之一。
