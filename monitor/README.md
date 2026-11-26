# 影像同步监控

总览展示医院卡片、检查积压与告警。医院详情可追踪发现、下载和注册进度，失败明细、存储水位与服务状态页面用于进一步定位问题。

![演示环境中的同步总览](docs/overview.png)

## 运行演示

在本目录执行 `mvn spring-boot:run`，后端默认以 mock 模式监听 18090。在另一个终端进入 `frontend/`，执行 `npm ci` 和 `npm run dev`，浏览器打开 <http://localhost:5173>。Vite 将 API 请求转发到本地后端。

后端测试使用 `mvn test`。保持 mock 服务运行，在 `frontend/` 执行 `npm run test:ui` 可检查五个页面、筛选、分页、图表与请求超时处理。

## 打包

在 `frontend/` 执行 `npm ci` 和 `npm run build`，再回到本目录执行 `mvn package`。前端静态资源会一起打入 `target/sync-monitor.jar`。Windows 也可运行 `build.bat`。使用 `java -jar target/sync-monitor.jar` 启动后，直接打开 <http://localhost:18090>。

## 实时采集

`SYNC_MONITOR_MODE=live` 启用实时采集。服务从业务台账读取统计，将历史趋势保存在独立的监控库。接口返回最近的采集快照，数据源不可用时页面显示采集警告。可选的存储探针会在配置的挂载点专用目录写入并清理探测文件。

部署时将 [环境变量模板](ops/deploy/monitor.env.example) 复制为同目录的 `monitor.env`，填入两个数据库的连接参数，并在 [应用配置](src/main/resources/application.yml) 中设置医院范围。live 接口按受控内网访问设计。公开展示请使用 mock 模式。

## 接口

| 端点 | 返回 |
|---|---|
| `/api/meta` | 运行模式、快照周期、医院清单 |
| `/api/overview` | 告警条、KPI、每院卡片（同步/积压双灯 + 今日同步量/累计同步量 + 迷你趋势） |
| `/api/hospitals/{code}` | 四类分布、14 态计数（链路时序定序）、积压曲线、吞吐、失败原因、失败文件存量、扫描进度 |
| `/api/failures?hospital=&reason=&page=&size=` | 失败文件分页清单 + 全院存量 `hospitalCounts` + 当前医院范围的原因存量 `reasonCounts` |
| `/api/storage` | 文件系统水位、各院占用、趋势外推、写入探针最近一轮结果 |
| `/api/system` | 主服务进程状态、依赖健康（SELECT 1 / 集群状态）、监控自身、主机资源（/proc 只读） |
| `/api/throughput` | 服务端时钟预热的三档吞吐载荷 `{generatedAt, tiers: {raw/minute/hour: {span, points}}}`，points = [ts, 网收, 网发, 盘读, 盘写]（B/s）；无请求线程回退路径（与其他端点的 TTL 降级刻意不同），预热未完成返回空壳 |
