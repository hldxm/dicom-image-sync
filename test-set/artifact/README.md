# 被测制品目录

将本次要测试的单个 JAR 复制到本目录，并命名为：

```text
app-under-test.jar
```

测试框架不依赖人工填写“原工程/重建工程”身份，只按同一套 V6 黑盒契约检查这个 JAR。JAR 必须具备 V6 台账状态机、Mapper、调度器和医院配置能力，否则会在启动前的制品门禁被拒绝。

日常部署新包不必手工复制：从 `test-set/` 执行 [deploy-jar.ps1](../deploy-jar.ps1)，脚本会把 `../main/target/` 下最新的 JAR复制为 `app-under-test.jar`（也可 `-JarPath` 显式指定），把上一份滚入 `backup\`（保留最近 5 份），并把来源、构建时间和 SHA-256 写入 `deployed.json` 部署档案。事后核对某轮结果测的是哪个包，以 `deployed.json` 为准。

需要比较两个版本时，可把另一份**同样满足 V6 制品契约**的 JAR 以独立文件名放在本目录，分别运行并使用 `compare` 汇总。已经退役、仍依赖 `hdsd00_05_02`/DWD 的旧 JAR 不能运行这套 V6 测试；不要用它顶替 `app-under-test.jar`。
