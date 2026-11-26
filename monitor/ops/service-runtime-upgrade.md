# 主服务累计时长修复

monitor 将 `boot ID + 进程启动 tick` 保存到 `service_runtime.current_run_identity`，与累计值及启动锚点在同一条 UPSERT 中提交。monitor 重启后用这个身份识别当前进程，墙钟校准或启动时间估计抖动不会再次累计整段历史。

boot ID 暂时不可读时保留已知身份。旧检查点没有身份时，如果新启动估计仍落在已确认存活区间内，采用保守续算；可能少计一次无法确认的重启，但不会把重叠历史重复相加。进程消失时仍只结算到最后确认存活的检查点。

## 趋势库升级

应用启动时的 `TrendSampler.ensureTables()` 会按现有升级机制补充这一列，已存在则跳过。若应用账号没有 ALTER 权限，运维须在更新 monitor 前自行执行一次：

```sql
ALTER TABLE service_runtime ADD COLUMN current_run_identity VARCHAR(128) NULL;
```

新库建表脚本已包含该列。该修复不自动改写历史累计值；过去已被错误放大的数值需根据可信运行记录单独校正，不能仅凭当前进程启动时间清零。本次开发没有执行服务器或生产数据库操作。
