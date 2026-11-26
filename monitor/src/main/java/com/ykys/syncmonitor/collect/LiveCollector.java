package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.FailuresData;
import com.ykys.syncmonitor.collect.model.HospitalDetailData;
import com.ykys.syncmonitor.collect.model.NameValue;
import com.ykys.syncmonitor.collect.model.OverviewData;
import com.ykys.syncmonitor.collect.model.SeaweedData;
import com.ykys.syncmonitor.collect.model.StorageData;
import com.ykys.syncmonitor.collect.model.SystemData;
import com.ykys.syncmonitor.collect.model.ThroughputData;
import com.ykys.syncmonitor.collect.model.WriteProbeData;
import com.ykys.syncmonitor.config.MonitorProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 真实采集器（sync-monitor.mode=live）：只读查询 360_db 台账六表 + FileStore。
 *
 * <p>口径与 ops/sql/status-watch-queries.sql 一致；查询失败降级为空数据并记入
 * warnings，页面照常渲染（部分 SQL 字段名以生产联调为准，均已标注 TODO）。
 * 连接类失败与查询超时触发 2 分钟熔断：库故障/负载尖峰期间请求不再陪等，零值秒回 +
 * 黄条按异常类别如实标注（连接失败/查询超时，不把超时误报成断连）。
 */
@Component
@ConditionalOnProperty(prefix = "sync-monitor", name = "mode", havingValue = "live")
public class LiveCollector implements Collector {

    private static final Logger log = LoggerFactory.getLogger(LiveCollector.class);

    /** 台账状态口径（14 态标签 / 在途七态）单一定源：{@link SyncStates} */

    /** 失败明细页缺省分页（与前端 FailuresView 一致）：调度器按此预热默认视图 */
    private static final int DEFAULT_FAILURE_PAGE_SIZE = 20;

    private final MonitorProperties properties;
    private final JdbcTemplate db360;
    private final JdbcTemplate dbMon;
    private final SeaweedClient seaweed;
    /** 存储写入探针最新结果（live 由 Spring 注入共享 Bean；单测走 3 参构造为
     *  null=探针面跳过，测试用 ReflectionTestUtils 按需注入） */
    private WriteProbeStatus writeProbe;

    /** 监控自身累计运行时长（跨重启/换包累加，20260924）：会话内缓存的历史累计
     *  基值（秒）与首次记录日；null = 尚未从自身趋势库加载成功，下轮快照重试 */
    private Long selfUptimeBase;
    private String selfUptimeSince;
    private final Object selfUptimeLock = new Object();

    /** 主服务累计运行时长（跨服务重启累加，20260930 用户需求；停机时段不计）：
     *  serviceAcc = 已结算的历史累计秒（不含当前跟踪中的这轮），null = 尚未从
     *  趋势库加载成功；serviceRunStartMs = 当前轮锚点＝本轮首见的进程启动时刻
     *  估计（null = 上次检查点时服务未运行；同轮内不随重估抖动漂移）；
     *  serviceRunIdentity = 随检查点持久化的进程身份（bootId:startTick，null =
     *  旧版检查点未保存、或尚未成功读取）；serviceMarkMs = 最后一次检查点确认存活
     *  的时刻（结算旧轮的右边界——此后到实际停止/重启之间不可知，不计入，
     *  同监控自身的口径边界） */
    private Long serviceAcc;
    private String serviceSince;
    private Long serviceRunStartMs;
    private String serviceRunIdentity;
    private Long serviceMarkMs;
    private final Object serviceRuntimeLock = new Object();

    /** 旧版检查点没有进程身份时，容忍启动估计的微小抖动。 */
    private static final long RELOAD_ANCHOR_TOLERANCE_MS = 10_000L;

    @Autowired
    public LiveCollector(@Qualifier("db360DataSource") DataSource ds360,
                         @Qualifier("dbMonitorDataSource") DataSource dsMonitor,
                         MonitorProperties properties,
                         WriteProbeStatus writeProbe) {
        this(ds360, dsMonitor, properties);
        this.writeProbe = writeProbe;
    }

    public LiveCollector(@Qualifier("db360DataSource") DataSource ds360,
                         @Qualifier("dbMonitorDataSource") DataSource dsMonitor,
                         MonitorProperties properties) {
        this.properties = properties;
        this.db360 = new JdbcTemplate(ds360);
        // SQL 执行上限：前端超时只断浏览器等待，这里才断数据库工作；超限走既有
        // 降级（零值 + warnings 黄条），慢查询不再无限占用生产库连接
        this.db360.setQueryTimeout(Math.max(1, properties.getQueryTimeoutSeconds()));
        this.dbMon = dsMonitor != null ? new JdbcTemplate(dsMonitor) : null;
        if (this.dbMon != null) { this.dbMon.setQueryTimeout(Math.max(1, properties.getQueryTimeoutSeconds())); }
        this.seaweed = new SeaweedClient(properties.getSeaweed());
        // 快照节奏：正常情况下页面请求永远命中 SnapshotScheduler 发布的现成快照；
        // TTL = 采集周期 + 1 分钟余量——调度器停摆/预热连败时缓存到期自动回退为
        // 请求线程按需采集（原降级路径），页面不会死屏在过期数据上
        long ttlMs = properties.getSnapshotMinutes() * 60_000L + 60_000L;
        this.endpointTtlMs = ttlMs;
        this.overviewCache = new TtlCache<OverviewData>(ttlMs);
        this.storageCache = new TtlCache<StorageData>(ttlMs);
        this.seaweedCache = new TtlCache<SeaweedData>(ttlMs);
        this.systemCache = new TtlCache<SystemData>(ttlMs);
        this.failureFacetsCache = new TtlCache<>(ttlMs);
        this.failedFilesCache = new TtlCache<Map<String, Long>>(ttlMs);
        this.quarantineSplitCache = new TtlCache<Map<String, Long>>(ttlMs);
        this.failureListCache = new ResponseCache<FailuresData>(128, ttlMs);
    }

    /**
     * 简易熔断：db 连接失败或查询超时后暂停尝试 2 分钟——库故障/负载尖峰期间页面
     * 请求秒开（相关数据零值 + warnings 黄条按原因如实标注），到期后半开自动重试。
     * 监控页面恰恰是事故时看的东西，不能陪连接超时转圈。
     */
    private static final long DB_RETRY_BACKOFF_MS = 2 * 60_000L;

    static final class Circuit {
        private volatile long retryAfter = 0L;
        private volatile String label = "连接失败";
        private volatile String note = "";
        boolean open() { return System.currentTimeMillis() < retryAfter; }
        void trip(String causeLabel, String why) {
            label = causeLabel == null || causeLabel.isEmpty() ? "连接失败" : causeLabel;
            note = why == null ? "" : why;
            retryAfter = System.currentTimeMillis() + DB_RETRY_BACKOFF_MS;
        }
        String label() { return label; }
        String note() { return note; }
    }

    private final Circuit db360Circuit = new Circuit();
    private final Circuit dbMonCircuit = new Circuit();

    /**
     * 端点级 TTL 结果缓存 + 快照双缓冲：正常节奏由 SnapshotScheduler 在预热阶段
     * stage()、发布整点 publish()，请求线程 get() 只读现成快照，任何页面切换/
     * 筛选都不触发采集（synchronized：并发只放一个线程进库）。TTL 到期回退为
     * 请求线程按需采集——调度器停摆时的自愈路径；此时清掉待发布槽，防止更旧的
     * 预热结果晚到覆盖按需新数据。
     */
    private static final class TtlCache<T> {
        private final long ttlMs;
        private T value;
        private long at = 0L;
        private T staged;
        TtlCache(long ttlMs) { this.ttlMs = ttlMs; }
        synchronized T get(Supplier<T> loader) {
            if (value == null || System.currentTimeMillis() - at >= ttlMs) {
                value = loader.get();
                at = System.currentTimeMillis();
                staged = null;
            }
            return value;
        }
        /** 快照预热：写入待发布槽（不改变当前值） */
        synchronized void stage(T next) { staged = next; }
        /** 快照发布：整点换新；无待发布数据（预热失败项）保持上一轮 */
        synchronized void publish() {
            if (staged == null) { return; }
            value = staged;
            staged = null;
            at = System.currentTimeMillis();
        }
    }

    /**
     * 有界 TTL 响应缓存（带待发布槽）：键为筛选组合，容量上限防组合爆炸
     * （访问序淘汰最旧），TTL 语义同 {@link TtlCache}。
     */
    private static final class ResponseCache<V> {
        private static final class Slot<V> {
            private final V value;
            private long at;
            Slot(V value, long at) { this.value = value; this.at = at; }
        }

        private final int capacity;
        private final long ttlMs;
        private final LinkedHashMap<String, Slot<V>> map =
                new LinkedHashMap<String, Slot<V>>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, Slot<V>> eldest) {
                        return size() > capacity;
                    }
                };
        private final Map<String, Slot<V>> staged = new HashMap<String, Slot<V>>();

        ResponseCache(int capacity, long ttlMs) { this.capacity = capacity; this.ttlMs = ttlMs; }

        synchronized V get(String key) {
            Slot<V> slot = map.get(key);
            return slot != null && System.currentTimeMillis() - slot.at < ttlMs ? slot.value : null;
        }

        synchronized void put(String key, V value) {
            map.put(key, new Slot<V>(value, System.currentTimeMillis()));
        }

        synchronized void stage(String key, V value) {
            staged.put(key, new Slot<V>(value, System.currentTimeMillis()));
        }

        synchronized void publishStaged() {
            for (Map.Entry<String, Slot<V>> e : staged.entrySet()) {
                e.getValue().at = System.currentTimeMillis();
                map.put(e.getKey(), e.getValue());
            }
            staged.clear();
        }
    }

    private final TtlCache<OverviewData> overviewCache;
    private final long endpointTtlMs;
    private final TtlCache<StorageData> storageCache;
    private final TtlCache<SeaweedData> seaweedCache;
    /** 服务状态页（/proc 双采样含 500ms 窗口，随快照周期在预热线程采集） */
    private final TtlCache<SystemData> systemCache;
    private final Map<String, TtlCache<HospitalDetailData>> detailCaches
            = new ConcurrentHashMap<String, TtlCache<HospitalDetailData>>();
    /** 全院 × 原因统计共用一份缓存，替代各筛选组合的 COUNT(*)，避免逐项查询。 */
    private final TtlCache<List<FailureFacets.Bucket>> failureFacetsCache;
    private final TtlCache<Map<String, Long>> failedFilesCache;
    /** 按院下载面隔离拆分（QUARANTINED 中 message 命中下载面指纹的件数，
     *  见 QuarClassification）——双面拆分 20261013：下载面隔离文件本体未入库、
     *  计失败；登记/归属裁决面隔离（对方已发布＝影像在库）仍计成功 */
    private final TtlCache<Map<String, Long>> quarantineSplitCache;
    /** 失败明细响应缓存（hospital|reason|page|size 有界组合）：请求只读现成结果，
     *  调度器只预热默认视图（全部医院/全部原因/第 1 页），其余组合首访按需采集并入缓存 */
    private final ResponseCache<FailuresData> failureListCache;

    /** 熔断期内跳过 360 库查询：零值返回，warnings 黄条说明（到期自动半开重试） */
    private boolean db360Usable(List<String> warnings) {
        if (!db360Circuit.open()) { return true; }
        if (warnings != null) {
            warnings.add("360 库" + db360Circuit.label() + "（" + db360Circuit.note()
                    + "），暂停查询，约 2 分钟后自动重试，期间相关数据为零值");
        }
        return false;
    }

    /** 连接类异常与查询超时（Transient 族）触发熔断；SQL 语义错误只走告警，不停止尝试。
     *  跳闸原因分类标注：QueryTimeoutException 是 10 秒预算被杀，连接本身多半是好的 */
    static void tripIfConnFailure(Circuit circuit, RuntimeException e) {
        String label;
        if (e instanceof org.springframework.dao.DataAccessResourceFailureException) {
            label = "连接失败";
        } else if (e instanceof org.springframework.dao.QueryTimeoutException) {
            label = "查询超时";
        } else if (e instanceof org.springframework.dao.TransientDataAccessException) {
            label = "暂时性异常";
        } else {
            return;
        }
        String why = e.getMessage();
        circuit.trip(label, why == null || why.isEmpty() ? e.getClass().getSimpleName()
                : (why.length() > 120 ? why.substring(0, 120) + "…" : why));
    }

    // ---------- overview ----------

    @Override
    public OverviewData overview() {
        return overviewCache.get(this::overviewUncached);
    }

    private OverviewData overviewUncached() {
        OverviewData data = new OverviewData();
        data.generatedAt = now();
        data.mode = "live";
        data.warnings = new ArrayList<String>();
        data.alerts = new ArrayList<OverviewData.AlertItem>();
        data.kpi = new OverviewData.Kpi();
        data.kpi.redline = properties.getRedlinePercent();
        data.kpi.warnline = properties.getWarnPercent();
        data.hospitals = new ArrayList<OverviewData.HospitalCard>();

        Map<String, Map<String, Long>> stateCounts = new HashMap<String, Map<String, Long>>();
        Map<String, Long> lastScanMinutes = new HashMap<String, Long>();
        Map<String, Long> newJobs = new HashMap<String, Long>();
        Map<String, Long> oldestPending = new HashMap<String, Long>();
        Map<String, Long> failedFiles = new HashMap<String, Long>();
        Map<String, Long> downloadQuarByCode = new HashMap<String, Long>();
        OverviewAvailability known = new OverviewAvailability();
        if (db360Usable(data.warnings)) {
            collectOverviewCounts(data, stateCounts, lastScanMinutes, newJobs, oldestPending,
                    failedFiles, downloadQuarByCode, known);
        }

        double storagePercent = storagePercentOf(data);

        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            OverviewData.HospitalCard c = new OverviewData.HospitalCard();
            c.code = h.getCode();
            c.name = h.getName() != null && !h.getName().isEmpty() ? h.getName() : h.getCode().toUpperCase();
            // 台账 code 聚合（医院11 系三码分列 → 一张卡）：状态求和、最老积压取最长、失败求和
            Map<String, Long> states = new HashMap<String, Long>();
            boolean anyScan = false;
            long jobs = 0;
            long oldest = 0;
            long failed = 0;
            long downloadQuar = 0;
            for (String lc : h.ledgerCodes()) {
                Map<String, Long> s = stateCounts.get(lc);
                if (s != null) {
                    for (Map.Entry<String, Long> e : s.entrySet()) { add(states, e.getKey(), e.getValue()); }
                }
                if (lastScanMinutes.containsKey(lc)) { anyScan = true; }
                Long j = newJobs.get(lc);
                if (j != null) { jobs += j; }
                Long o = oldestPending.get(lc);
                if (o != null) { oldest = Math.max(oldest, o); }
                Long f = failedFiles.get(lc);
                if (f != null) { failed += f; }
                Long dq = downloadQuarByCode.get(lc);
                if (dq != null) { downloadQuar += dq; }
            }
            // 扫描健康（活动灯/中断告警，复审 F3 20260918）：对实际启用的通道
            // （active-codes，缺省=codes）逐个判断取最差——对全部台账 code 取最近
            // 会掩盖单通道停扫（一通道停 180 分钟仍绿灯零告警）；启用通道无游标行
            // =从未完成扫描轮，按最差计；已停用通道（历史聚合仍在 codes）不参与，
            // 不因停用游标长期误报
            long worstActiveScan = -1L;
            String worstActiveCode = null;
            for (String ac : h.activeLedgerCodes()) {
                Long scan = lastScanMinutes.get(ac);
                long minutes = scan != null ? scan : 9999L;
                if (minutes > worstActiveScan) { worstActiveScan = minutes; worstActiveCode = ac; }
            }
            c.executing = (int) sum(states, "DISCOVERED", "OBSERVING", "READY", "TRANSFERRING",
                    "STAGED", "REGISTERING", "APPENDING");
            // QUARANTINED 双面拆分（20261013 外审 F3，20261014 失败面收口）：登记/
            // 归属裁决面（Oracle 契约冲突、目录归属、image360 唯一索引冲突，对方
            // 作业已发布＝影像在库）三表弃用口径下计成功；下载/解析面隔离（多检查
            // 目录、连击转人工等，message 命中下载面指纹，文件本体未入库）计入
            // abnormal（未入库检查）。拆分未知（查询失败，外审 R11）：QUAR 整体
            // 退出成功/异常两栏——不虚构任一面，黄条已如实提示采集失败
            long quarTotal = sum(states, "QUARANTINED");
            long quarShift = known.quarSplit ? Math.min(quarTotal, downloadQuar) : quarTotal;
            c.success = (int) (sum(states, "PARSED", "REGISTERED", "QUARANTINED") - quarShift);
            // abnormal=未入库检查（FTP_BLOCKED/UNPARSEABLE＋下载面隔离）：只进告警
            // 文案，不点亮失败灯、不进失败数字——失败数字全网唯一口径=failedFiles
            // （失败明细页同源，20261014 xxx3 249 vs 5 对不上收口）
            c.abnormal = (int) (sum(states, "FTP_BLOCKED", "UNPARSEABLE")
                    + (known.quarSplit ? Math.min(quarTotal, downloadQuar) : 0));
            c.empty = (int) sum(states, "EMPTY_SOURCE");
            c.lastScanMinutesAgo = anyScan ? (int) Math.min(worstActiveScan, 9999) : 9999;
            c.newJobs24h = (int) Math.min(jobs, Integer.MAX_VALUE);
            c.oldestPendingHours = (double) oldest;
            c.failedFiles = (int) Math.min(failed, Integer.MAX_VALUE);
            c.backlogSpark = backlogHistory(h.getCode());

            // 未接入判定：库查询成功但台账与扫描心跳均无该院（任意 ledger code）行——
            // 只有两项查询均成功，才可从空集判断未接入。
            boolean onboarded = !known.states || !known.scan || anyScan || !states.isEmpty();
            c.onboarded = onboarded;
            String activity = known.scan ? StatusLights.activity(c.lastScanMinutesAgo) : "grey";
            // 多通道卡点名最差通道（医院11 系三码/xxx5 四码）：停扫告警直接定位到通道
            String staleChannel = h.ledgerCodes().size() > 1 && worstActiveCode != null
                    ? "（" + worstActiveCode + "）" : "";
            if (onboarded) {
                // 同步灯 = worst(扫描心跳, 失败)：同步正常即隐含无失败；存储是全院共享数据，不设院级灯
                // 成分灯一并下发：角标红文案按维度区分（失败红=存在失败、仅心跳红=扫描中断）；
                // 失败灯只看 failedFiles（失败明细页同源，20261014 二订贯彻）
                c.activity = activity;
                c.failure = known.states && known.failed ? StatusLights.failure(c.failedFiles) : "grey";
                c.sync = StatusLights.sync(activity, c.failure);
                c.backlog = known.oldest ? StatusLights.backlog(c.oldestPendingHours) : "grey";
            } else {
                c.activity = "grey";
                c.failure = "grey";
                c.sync = "grey";
                c.backlog = "grey";
            }
            data.hospitals.add(c);

            data.kpi.executing += c.executing;
            data.kpi.success += c.success;
            data.kpi.abnormal += c.abnormal;
            // KPI 失败数字=全网失败文件合计（失败明细页同源口径，20261014）：
            // 与「查看失败明细」链接落到的页面行数必然相等
            data.kpi.failedFiles += c.failedFiles == null ? 0 : c.failedFiles;

            // 注册失败不体现在 monitor（20261014 统一口径）：登记面隔离
            // （quarTotal − quarShift）计成功、不告警——Oracle 三表弃用口径下
            // 登记侧裁决是人工面台账，不由监控报失败
            if (onboarded) {
                if ("red".equals(activity)) {
                    data.alerts.add(alert("red", c.name + staleChannel + " 超过 2 小时无扫描活动，链路疑似中断", ""));
                } else if ("yellow".equals(activity)) {
                    data.alerts.add(alert("yellow", c.name + staleChannel + " 扫描间隔偏长（" + c.lastScanMinutesAgo + " 分钟）", ""));
                }
                if (known.states && c.abnormal > 0) {
                    data.alerts.add(alert("yellow", c.name + " 未入库检查 " + c.abnormal
                            + " 个（阻断或隔离转人工，文件未落库），需关注", ""));
                }
                if (known.failed && c.failedFiles >= 100) {
                    data.alerts.add(alert("failure", "red", c.name + " 失败文件存量 " + c.failedFiles + "，待治理清单超百", ""));
                } else if (known.failed && c.failedFiles > 0) {
                    data.alerts.add(alert("failure", "yellow", c.name + " 失败文件存量 " + c.failedFiles + "，请查看失败明细", ""));
                }
            }
            if (!known.states) { c.executing = c.success = c.abnormal = c.empty = null; }
            if (!known.scan) { c.lastScanMinutesAgo = null; }
            if (!known.newJobs) { c.newJobs24h = null; }
            if (!known.oldest) { c.oldestPendingHours = null; }
            if (!known.failed) { c.failedFiles = null; }
        }
        if (!known.states) { data.kpi.executing = data.kpi.success = data.kpi.abnormal = null; }
        if (!known.failed) { data.kpi.failedFiles = null; }
        data.kpi.storagePercent = storagePercent;
        // 存储水位是共享池数据（各院一样），只出一条全局告警，不逐院重复
        String storageLight = StatusLights.storage(storagePercent,
                properties.getRedlinePercent(), properties.getWarnPercent());
        if ("red".equals(storageLight)) {
            data.alerts.add(alert("red", String.format("存储水位 %.1f%% 已达停摆红线，下载已停止写入", storagePercent), ""));
        } else if ("yellow".equals(storageLight)) {
            data.alerts.add(alert("yellow", String.format("存储水位 %.1f%%，距停摆红线（%d%%）不足 %d 个百分点",
                    storagePercent, properties.getRedlinePercent(),
                    (int) (properties.getRedlinePercent() - storagePercent)), ""));
        }
        fillCardTotals(data);
        fillTodayVolumes(data);
        if (storagePercent < 0) {
            data.alerts.add(alert("red", "存储水位探测失败（挂载点不可达）——水位未知，不等同于安全", ""));
        }
        // 正常仅取决于失败明细无失败项且主程序在运行，不能用扫描心跳代替进程事实。
        data.mainServiceState = probeMainServiceState();
        if ("missing".equals(data.mainServiceState)) {
            data.alerts.add(alert("service", "red", "主服务进程未发现，主程序未运行", ""));
        }
        seaweedAlerts(data);
        writeProbeAlerts(data);
        return data;
    }

    /** 只读探测；未配置、平台不支持或不可读均为未知，不能当成进程正常。 */
    String probeMainServiceState() {
        String pattern = properties.getService().getProcessPattern();
        if (pattern == null || pattern.trim().isEmpty() || !LinuxProc.supported()) { return "unknown"; }
        try {
            if (LinuxProc.findPidByPattern(pattern) != null) { return "running"; }
            return LinuxProc.anyCmdlineReadable() ? "missing" : "unknown";
        } catch (RuntimeException e) {
            log.warn("主程序进程状态读取失败", e);
            return "unknown";
        }
    }

    // ---------- hospital detail ----------

    @Override
    public HospitalDetailData hospitalDetail(String code) {
        requireHospital(code);   // 未配置的 code 立刻抛，不进缓存
        return detailCaches.computeIfAbsent(code, k -> new TtlCache<HospitalDetailData>(endpointTtlMs))
                .get(() -> detailUncached(code));
    }

    private HospitalDetailData detailUncached(String code) {
        MonitorProperties.Hospital h = requireHospital(code);
        HospitalDetailData d = new HospitalDetailData();
        d.code = code;
        d.name = h.getName() != null && !h.getName().isEmpty() ? h.getName() : code.toUpperCase();
        d.warnings = new ArrayList<String>();
        d.backlogSeries = backlogHistory(code);
        d.daily = new ArrayList<HospitalDetailData.ThroughputDay>();
        d.scan = new HospitalDetailData.ChunkProgress();

        if (db360Usable(d.warnings)) {
            collectHospitalCounts(h, d);
            // 台账一行都没有：该院尚未开扫或未接入——页面黄条说明，空白属正常
            if (d.stateCounts != null && d.stateCounts.isEmpty()) {
                warn(d, "尚未在新链台账发现该医院的任何数据（未接入或尚未开始扫描）");
            }
        }
        // 失败文件存量（文件级终局）= 失败原因分布合计，无新增查询
        long failedTotal = 0;
        if (d.failureReasons != null) {
            for (NameValue nv : d.failureReasons) { failedTotal += nv.value; }
            d.failedFiles = (int) Math.min(failedTotal, Integer.MAX_VALUE);
        }
        return d;
    }

    // ---------- failures ----------

    @Override
    public FailuresData failures(String hospital, String reason, int page, int size) {
        // 组合级现成结果：请求只读缓存；未命中（调度器只预热默认视图）按需采集一次入缓存
        String key = hospital + '|' + reason + '|' + page + '|' + size;
        FailuresData cached = failureListCache.get(key);
        if (cached != null) { return cached; }
        FailuresData data = failuresUncached(hospital, reason, page, size);
        // 降级响应（warnings 非空）不入缓存：黄条形态每次如实重试，不把故障快照当现成结果
        if (data.warnings.isEmpty()) { failureListCache.put(key, data); }
        return data;
    }

    private FailuresData failuresUncached(String hospital, String reason, int page, int size) {
        FailuresData data = new FailuresData();
        data.warnings = new ArrayList<String>();
        if (!db360Usable(data.warnings)) {
            data.items = new ArrayList<FailuresData.FailureItem>();
            data.reasons = ErrorClasses.displayNames();
            return data;
        }
        List<Object> args = new ArrayList<Object>();
        StringBuilder where = new StringBuilder(" WHERE a.state = 'FAILED'");
        if (hospital != null && !hospital.isEmpty()) {
            // 展示 code → 该院全部台账 code（医院11 系三码归一筛选）
            List<String> codes = requireHospital(hospital).ledgerCodes();
            where.append(" AND j.hospital_code IN (").append(placeholders(codes.size())).append(')');
            args.addAll(codes);
        }
        // 未知 = 未分类的两种形态一并覆盖：历史/手工行的 NULL 与写侧防御值 UNKNOWN
        if ("未知".equals(reason)) { where.append(" AND (a.error_class IS NULL OR a.error_class = 'UNKNOWN')"); }
        else if (reason != null && !reason.isEmpty()) { where.append(" AND a.error_class = ?"); args.add(ErrorClasses.classOf(reason)); }
        else { where.append(FailureFacets.EXCLUDE_SQL); }

        data.items = new ArrayList<FailuresData.FailureItem>();
        data.reasons = ErrorClasses.displayNames();
        try {
            List<FailureFacets.Bucket> buckets = failureFacetsCache.get(() -> db360.query(
                    "SELECT j.hospital_code, a.error_class, COUNT(*) FROM sync_artifact a "
                    + "JOIN sync_job j ON j.id = a.job_id WHERE a.state = 'FAILED' "
                    + "GROUP BY j.hospital_code, a.error_class",
                    (rs, rowNum) -> new FailureFacets.Bucket(rs.getString(1), rs.getString(2), rs.getLong(3))));
            FailureFacets.apply(data, properties.getHospitals(), buckets, hospital, reason);
        } catch (RuntimeException e) { warn(data, "失败筛选统计查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); return data; }
        // 确认零失败（total 由 facets 结算）：列表无需再查——空筛选组合不必为证明
        // 空集去扫描大表（LIMIT 只限返回行数，不构成扫描预算）
        if (data.total != null && data.total == 0) { return data; }
        try {
            // 深翻页加固：page 收敛到总数对应的最大页，避免构造超大 OFFSET 扫表
            long maxPage = Math.max(1, (data.total + size - 1) / size);
            if (page > maxPage) { page = (int) Math.min(maxPage, Integer.MAX_VALUE); }
            List<Object> pageArgs = new ArrayList<Object>(args);
            pageArgs.add(size);
            pageArgs.add(Math.max(0, (page - 1) * size));
            db360.query("SELECT a.id, j.hospital_code, j.remote_study_root, a.remote_path, "
                    + "a.file_size, a.error_class FROM sync_artifact a "
                    + "JOIN sync_job j ON j.id = a.job_id" + where
                    + " ORDER BY a.id DESC LIMIT ? OFFSET ?", rs -> {
                FailuresData.FailureItem item = new FailuresData.FailureItem();
                item.id = rs.getLong(1);
                item.hospital = displayCode(rs.getString(2));
                item.studyRoot = rs.getString(3);
                // 完整路径 = 检查根 + 检查内相对路径拼接，贴近 FTP 原貌；点分数字串
                // 是 DICOM UID（医院 PACS 原生命名），前端展开区有说明文案
                String relative = rs.getString(4);
                item.remotePath = relative != null && item.studyRoot != null && !item.studyRoot.isEmpty()
                        ? item.studyRoot + "/" + relative : relative;
                item.sizeBytes = rs.getLong(5);
                item.errorClass = rs.getString(6);
                item.reason = ErrorClasses.displayName(item.errorClass);
                item.failedAt = "";
                item.retries = null; // 文件级重试次数未采集，不能伪造为“0 次”。
                data.items.add(item);
            }, pageArgs.toArray());
        } catch (RuntimeException e) { warn(data, "失败明细查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); return data; }
        return data;
    }

    // ---------- storage ----------

    @Override
    public StorageData storage() {
        return storageCache.get(this::storageUncached);
    }

    private StorageData storageUncached() {
        StorageData data = new StorageData();
        data.mode = "live";
        data.generatedAt = now();
        data.warnings = new ArrayList<String>();
        data.filesystems = new ArrayList<StorageData.FsUsage>();
        // 水位锚 = 共享挂载点（df 口径）：影子期院级 final-root 尚未创建也能取到真实水位
        try {
            FileStore store = FilesystemProbe.mountedStore(properties.getMountPoint());
            StorageData.FsUsage fs = new StorageData.FsUsage();
            fs.mount = properties.getMountPoint();
            fs.filesystemType = store.type();
            fs.source = "Java FileStore / 挂载端文件系统报告";
            fs.totalGb = store.getTotalSpace() / 1_073_741_824.0;
            fs.usedGb = fs.totalGb - store.getUsableSpace() / 1_073_741_824.0;
            fs.freeGb = fs.totalGb - fs.usedGb;
            if (fs.totalGb <= 0 || fs.freeGb < 0 || fs.freeGb > fs.totalGb) {
                throw new IllegalStateException("挂载端容量返回值无效");
            }
            fs.percent = fs.totalGb <= 0 ? 0 : Math.round(fs.usedGb * 1000 / fs.totalGb) / 10.0;
            fs.redline = properties.getRedlinePercent();
            fs.warnline = properties.getWarnPercent();
            data.filesystems.add(fs);
        } catch (Exception e) { warn(data, "挂载点存储统计失败: " + e.getMessage()); }

        // 影子期零落盘：配置了 final-root 但目录尚未创建（主服务角色全关）是预期形态——
        // 只说明不报错，与真正的探测失败区分开，绝不让预期形态走红告警
        int missingRoots = 0;
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            if (h.getFinalRoot() == null || h.getFinalRoot().isEmpty()) { continue; }
            if (!Files.isDirectory(Paths.get(h.getFinalRoot()))) { missingRoots++; }
        }
        if (missingRoots > 0) {
            data.warnings.add("影子期零落盘：" + missingRoots + " 个院的 final-root 目录尚未创建（主服务角色未开），"
                    + "占用统计为空属预期形态，不代表存储故障");
        }

        // 各院文件量 = 累计同步量的分院拆分（artifact_total_v2 同一张表同一列，排除 REUSED
        // 的台账近似字节口径、随每日结算刷新）——读自建小表，不再实时聚合生产大表；累计基线
        // 未建立时该表无行，各院量为空（与累计卡同步出现），不显示为零
        data.shares = new ArrayList<NameValue>();
        if (dbMon != null) {
            try {
                Map<String, Long> bytesByCode = new HashMap<String, Long>();
                dbMon.query("SELECT hospital_code, bytes FROM artifact_total_v2 WHERE hospital_code <> ''",
                        rs -> { bytesByCode.put(rs.getString(1), rs.getLong(2)); });
                for (MonitorProperties.Hospital h : properties.getHospitals()) {
                    Long bytes = bytesByCode.get(h.getCode());
                    if (bytes != null) {
                        data.shares.add(new NameValue(
                                h.getName() != null && !h.getName().isEmpty() ? h.getName() : h.getCode(),
                                Math.round(bytes / 1_073_741_824.0)));
                    }
                }
            } catch (RuntimeException e) { warn(data, "各院文件量读取失败: " + e.getMessage()); tripIfConnFailure(dbMonCircuit, e); }
        }
        data.projection = projectionFromHistory(data);
        if (properties.getSeaweed().isEnabled()) {
            try {
                data.cluster = seaweedCache.get(() -> seaweed.collect(new ArrayList<String>()));
                if (data.cluster.notes != null) { data.warnings.addAll(data.cluster.notes); }
            } catch (RuntimeException e) { warn(data, "SeaweedFS 集群采集失败: " + e.getMessage()); }
        }
        data.probe = writeProbeData();
        return data;
    }

    // ---------- system ----------

    @Override
    public SystemData system() {
        return systemCache.get(this::systemUncached);
    }

    // ---------- throughput ----------

    /**
     * 吞吐趋势三档载荷（服务状态页历史卡）：只读 ThroughputSampler 每 10 分钟
     * 服务端时钟发布的现成快照。与其他端点不同，本端点刻意不设请求线程兜底——
     * 请求线程现场聚合趋势库违背"数据更新只由服务端自身时钟驱动"的刷新协议；
     * 预热完成前返回三档空壳，页面渲染空态。
     */
    private volatile ThroughputData throughputSnapshot;

    @Override
    public ThroughputData throughput() {
        ThroughputData data = throughputSnapshot;
        return data != null ? data : ThroughputData.empty();
    }

    /** 吞吐趋势预热发布（ThroughputSampler 维护线程调用，页面请求只读结果） */
    public void publishThroughput(ThroughputData data) {
        this.throughputSnapshot = data;
    }

    // ---------- 快照调度（SnapshotScheduler 调用；页面请求不触发采集） ----------

    /**
     * 快照预热：把全部页面数据的采集结果写入各缓存的待发布槽。单项失败只记日志、
     * 不阻塞其余项（发布时该项自然保持上一轮）；/proc 双采样的 500ms 睡眠只发生在
     * 预热线程，不占请求线程。
     */
    public void warmSnapshot() {
        stageQuietly(overviewCache, this::overviewUncached, "总览");
        stageQuietly(storageCache, this::storageUncached, "存储水位");
        stageQuietly(systemCache, this::systemUncached, "服务状态");
        stageFailureView(null, "失败明细默认视图");
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            TtlCache<HospitalDetailData> cache = detailCaches.computeIfAbsent(
                    h.getCode(), k -> new TtlCache<HospitalDetailData>(endpointTtlMs));
            stageQuietly(cache, () -> detailUncached(h.getCode()),
                    "医院详情(" + h.getCode() + ")");
            // 单院默认视图（原因=全部、第 1 页）一并预热：失败明细页点开任何单院
            // 下拉项都命中缓存；翻页与院×原因交叉组合空间无界，维持首访按需入缓存
            stageFailureView(h.getCode(), "失败明细(" + h.getCode() + ")");
        }
        // 累计运行时长检查点随本周期落盘（只由预热线程写；TTL 回退的请求线程只读）：
        // 监控自身 + 主服务（跨各自重启累加，停机时段不计）
        checkpointSelfUptime();
        checkpointServiceRuntime();
    }

    /** 失败明细组合预热：写入待发布槽；降级响应（warnings 非空）不入槽 */
    private void stageFailureView(String hospital, String what) {
        try {
            FailuresData data = failuresUncached(hospital, null, 1, DEFAULT_FAILURE_PAGE_SIZE);
            if (data.warnings.isEmpty()) {
                failureListCache.stage(hospital + "|" + null + "|" + 1 + "|" + DEFAULT_FAILURE_PAGE_SIZE, data);
            }
        } catch (RuntimeException e) {
            log.warn("快照预热失败（{}，保持上一轮）: {}", what, e.getMessage());
        }
    }

    /** 快照发布（发布整点调用）：有待发布数据的缓存统一换新，失败项保持上一轮 */
    public void publishSnapshot() {
        overviewCache.publish();
        storageCache.publish();
        systemCache.publish();
        seaweedCache.publish();
        for (TtlCache<HospitalDetailData> cache : detailCaches.values()) { cache.publish(); }
        failureListCache.publishStaged();
    }

    private <T> void stageQuietly(TtlCache<T> cache, Supplier<T> loader, String what) {
        try {
            cache.stage(loader.get());
        } catch (RuntimeException e) {
            log.warn("快照预热失败（{}，保持上一轮）: {}", what, e.getMessage());
        }
    }

    private SystemData systemUncached() {
        SystemData data = new SystemData();
        data.generatedAt = now();
        data.mode = "live";
        data.warnings = new ArrayList<String>();
        data.deps = new ArrayList<SystemData.DepStatus>();

        SystemData.SelfStatus self = new SystemData.SelfStatus();
        self.uptimeSeconds = java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
        self.javaVersion = "Java " + System.getProperty("java.version");
        fillSelfCumulativeUptime(self);
        data.self = self;

        data.deps.add(dbDep("360_db 台账库", db360, db360Circuit));
        data.deps.add(dbDep("sync_monitor 趋势库", dbMon, dbMonCircuit));
        data.deps.add(seaweedDep());

        if (!LinuxProc.supported()) {
            // Windows 开发机等：探测本身不可用，隐藏区块而不是报错
            data.note = "主机资源与进程探测仅支持 Linux（读取 /proc）；当前系统不支持，相关区块不展示";
            return data;
        }
        collectLinux(data);
        return data;
    }

    /**
     * 监控自身累计运行时长 = 历史基值 + 当前 JVM 运行时长（跨重启/换包累加，停机
     * 时段不计）。基值存自身趋势库 monitor_runtime 单行（TrendSampler 建表）；每会话
     * 只加载一次——本会话检查点已入库的增量不得再吃进基值（会双计）。加载失败保持
     * null，页面回落只显示本次运行时长，不把未知当零值。
     */
    private void fillSelfCumulativeUptime(SystemData.SelfStatus self) {
        if (dbMon == null) { return; }
        try {
            ensureSelfUptimeBase();
            Long base = selfUptimeBase;
            if (base != null) {
                self.cumulativeUptimeSeconds = base + self.uptimeSeconds;
                self.cumulativeSince = selfUptimeSince;
            }
        } catch (RuntimeException e) { tripIfConnFailure(dbMonCircuit, e); }
    }

    /** 读累计基值；表已建而单行未落（功能首次上线）按 0 起步、首次记录日记当日 */
    private void ensureSelfUptimeBase() {
        synchronized (selfUptimeLock) {
            if (selfUptimeBase != null || dbMon == null || dbMonCircuit.open()) { return; }
            dbMon.query("SELECT accumulated_seconds, DATE_FORMAT(first_boot_at, '%Y-%m-%d') "
                    + "FROM monitor_runtime WHERE id = 1", rs -> {
                selfUptimeBase = rs.getLong(1);
                selfUptimeSince = rs.getString(2);
            });
            if (selfUptimeBase == null) {
                selfUptimeBase = 0L;
                selfUptimeSince = new SimpleDateFormat("yyyy-MM-dd").format(new Date());
            }
        }
    }

    /**
     * 累计运行时长检查点（warmSnapshot 每快照周期随预热调用；TTL 回退的请求线程
     * 只读不写）：覆盖回写 基值 + 当前 JVM 时长，下次启动以此为基值——重启间隙
     * 最多丢一个快照周期的运行时长（前提=检查点正常落库；趋势库故障持续多周期
     * 且在恢复前重启，故障期间未持久化的时长不保留——设计边界，不承诺补记）。
     * 首行 INSERT 时 first_boot_at 定格，此后
     * ON DUPLICATE 分支只更新累计值与 updated_at，首次记录日不改写。
     */
    private void checkpointSelfUptime() {
        if (dbMon == null) { return; }
        try {
            ensureSelfUptimeBase();
            Long base = selfUptimeBase;
            if (base == null || dbMonCircuit.open()) { return; }
            long jvmSeconds = java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
            dbMon.update("INSERT INTO monitor_runtime (id, first_boot_at, accumulated_seconds, updated_at) "
                    + "VALUES (1, NOW(), ?, NOW()) ON DUPLICATE KEY UPDATE "
                    + "accumulated_seconds = VALUES(accumulated_seconds), updated_at = NOW()", base + jvmSeconds);
        } catch (RuntimeException e) { tripIfConnFailure(dbMonCircuit, e); }
    }

    /**
     * 主服务累计运行时长检查点（warmSnapshot 随预热调用；TTL 回退的请求线程只读）：
     * 探测主服务进程启动时刻并推进轮次跟踪。/proc 不可用（Windows 开发机）或未配
     * process-pattern（探测关闭）时整面跳过。进程存在但启动时刻读不出时按"同轮
     * 继续"只推进存活检查点——误判面是错过一次重启的结算（少计），绝不重复计。
     */
    private void checkpointServiceRuntime() {
        if (dbMon == null) { return; }
        String pattern = properties.getService().getProcessPattern();
        if (pattern == null || pattern.isEmpty() || !LinuxProc.supported()) { return; }
        try {
            ensureServiceRuntime();
            if (serviceAcc == null || dbMonCircuit.open()) { return; }
            Integer pid = LinuxProc.findPidByPattern(pattern);
            Long startMs = null;
            String identity = null;
            if (pid != null) {
                long startTick = LinuxProc.procStartTick(LinuxProc.read("/proc/" + pid + "/stat"));
                double bootEpoch = LinuxProc.bootEpochSeconds();
                if (startTick >= 0 && bootEpoch > 0) {
                    startMs = (long) ((bootEpoch + startTick / (double) LinuxProc.CLK_TCK) * 1000);
                    // 轮次身份 = 开机标识＋进程启动 tick（内核侧稳定值）；startMs 是
                    // 每次重估的墙钟换算，只当锚点，绝不拿来判重启（毫秒抖动会误判）
                    identity = LinuxProc.processIdentity(LinuxProc.bootId(), startTick);
                }
            }
            long now = System.currentTimeMillis();
            if (startMs == null && pid != null && serviceRunStartMs != null) {
                // 进程在但启动时刻读不出：带着现有锚点按同轮继续
                trackServiceRun(serviceRunIdentity, serviceRunStartMs, now);
            } else {
                trackServiceRun(identity, startMs, now);
            }
        } catch (RuntimeException e) { tripIfConnFailure(dbMonCircuit, e); }
    }

    /**
     * 主服务运行轮次跟踪（每快照周期一次；identity = 进程身份 bootId:startTick，
     * startMs = 本轮锚点＝首见估计，null = 进程不在）。同轮判定优先用身份全等
     * （20261008 外审 A1：startMs 每次由"当次墙钟−当次 uptime"重估，同一进程
     * 两个检查点可差毫秒，按毫秒全等判重启会把同一轮反复结算进累计）；锚点
     * 同轮内不漂移。监控重启后同时重载身份和锚点。旧版检查点没有身份时，
     * 新估计落在容忍窗或已确认存活区间内则保守续算；否则结算旧轮。
     * 身份读不出时保留已知身份。进程消失即结算并冻结。包可见供单测直驱。
     */
    void trackServiceRun(String identity, Long startMs, long now) {
        synchronized (serviceRuntimeLock) {
            boolean sameRun;
            if (startMs == null) {
                sameRun = false;                          // 进程不在（或本轮不该继续）
            } else if (identity == null) {
                sameRun = serviceRunStartMs != null;      // 身份读不出：按同轮继续
            } else if (serviceRunStartMs == null) {
                sameRun = false;                          // 尚未跟踪任何轮，开新轮
            } else if (serviceRunIdentity == null) {
                // 兼容旧检查点：启动估计仍落在已确认存活区间内时，无法证明重启。
                // 保守续算，避免墙钟调整把整段历史再次结算。
                sameRun = Math.abs(startMs - serviceRunStartMs) <= RELOAD_ANCHOR_TOLERANCE_MS
                        || (serviceMarkMs != null && startMs <= serviceMarkMs);
            } else {
                sameRun = identity.equals(serviceRunIdentity);
            }
            if (serviceRunStartMs != null && !sameRun) {
                settleServiceRun();
            }
            if (startMs != null) {
                if (serviceRunStartMs == null || !sameRun) {
                    serviceRunStartMs = startMs;          // 本轮锚点＝首见估计
                    serviceRunIdentity = identity;
                } else if (serviceRunIdentity == null && identity != null) {
                    serviceRunIdentity = identity;        // 同轮补记身份，后续走全等
                }
                serviceMarkMs = now;
            } else {
                serviceRunStartMs = null;
                serviceRunIdentity = null;
            }
            dbMon.update("INSERT INTO service_runtime (id, first_seen_at, accumulated_seconds, "
                    + "current_run_start_ms, current_run_identity, updated_at) VALUES (1, NOW(), ?, ?, ?, NOW()) "
                    + "ON DUPLICATE KEY UPDATE accumulated_seconds = VALUES(accumulated_seconds), "
                    + "current_run_start_ms = VALUES(current_run_start_ms), "
                    + "current_run_identity = VALUES(current_run_identity), updated_at = NOW()",
                    serviceAcc, serviceRunStartMs, serviceRunIdentity);
        }
    }

    /** 结算当前跟踪轮：累加 [进程启动, 最后确认存活]；之后到实际停止之间不可知，不计 */
    private void settleServiceRun() {
        long end = serviceMarkMs != null ? serviceMarkMs
                : (serviceRunStartMs != null ? serviceRunStartMs : System.currentTimeMillis());
        serviceAcc += Math.max(0, end - serviceRunStartMs) / 1000;
    }

    /** 读主服务累计基值（单行）；表已建而单行未落按 0 起步、首次记录日记当日 */
    private void ensureServiceRuntime() {
        synchronized (serviceRuntimeLock) {
            if (serviceAcc != null || dbMon == null || dbMonCircuit.open()) { return; }
            dbMon.query("SELECT accumulated_seconds, current_run_start_ms, "
                    + "DATE_FORMAT(first_seen_at, '%Y-%m-%d'), UNIX_TIMESTAMP(updated_at) * 1000, "
                    + "current_run_identity "
                    + "FROM service_runtime WHERE id = 1", rs -> {
                        serviceAcc = rs.getLong(1);
                        long runStart = rs.getLong(2);
                        serviceRunStartMs = rs.wasNull() ? null : runStart;
                        serviceSince = rs.getString(3);
                        serviceMarkMs = rs.getLong(4);
                        serviceRunIdentity = rs.getString(5);
                    });
            if (serviceAcc == null) {
                serviceAcc = 0L;
                serviceSince = new SimpleDateFormat("yyyy-MM-dd").format(new Date());
            }
        }
    }

    /**
     * 显示侧累计（读路径，只读不结算——结算只发生在检查点）：running 且启动时刻
     * 可读 = 已结算累计 + 当前轮 [max(进程启动, 检查点跟踪轮起点) → now]（检查点
     * 未见过这轮时从进程启动起计，acc 已排除这轮）；其余（未运行/启动时刻读不出）
     * = 冻结在已结算值。基值未加载成功（趋势库故障）保持 null，页面回落只显示
     * 本次运行时长，不把未知当零值。
     */
    private void applyServiceCumulative(SystemData.ServiceProcess service, long startedMs) {
        try {
            ensureServiceRuntime();
            synchronized (serviceRuntimeLock) {
                if (serviceAcc == null) { return; }
                if (startedMs > 0) {
                    long origin = startedMs;
                    if (serviceRunStartMs != null && serviceRunStartMs > origin) { origin = serviceRunStartMs; }
                    service.cumulativeUptimeSeconds = serviceAcc
                            + Math.max(0, System.currentTimeMillis() - origin) / 1000;
                } else {
                    service.cumulativeUptimeSeconds = serviceAcc;
                }
                service.cumulativeSince = serviceSince;
            }
        } catch (RuntimeException e) { tripIfConnFailure(dbMonCircuit, e); }
    }

    /** 依赖健康：熔断期不真实探测（避免每次轮询都陪等超时），报告熔断状态 */
    private SystemData.DepStatus dbDep(String name, JdbcTemplate db, Circuit circuit) {
        SystemData.DepStatus dep = new SystemData.DepStatus();
        dep.name = name;
        if (db == null) { dep.state = "off"; dep.detail = "未装配"; return dep; }
        if (circuit.open()) {
            dep.state = "down";
            dep.detail = "熔断中：" + circuit.label() + "（" + circuit.note() + "），约 2 分钟后自动重试";
            return dep;
        }
        long begin = System.currentTimeMillis();
        try {
            db.queryForObject("SELECT 1", Long.class);
            dep.state = "up";
            dep.detail = "SELECT 1 · " + (System.currentTimeMillis() - begin) + " ms";
        } catch (RuntimeException e) {
            dep.state = "down";
            String msg = e.getMessage();
            dep.detail = "探测失败: " + (msg == null ? e.getClass().getSimpleName()
                    : msg.length() > 90 ? msg.substring(0, 90) + "…" : msg);
            tripIfConnFailure(circuit, e);
        }
        return dep;
    }

    /** SeaweedFS 依赖复用集群采集缓存（storage/overview/system 三处共享一次 GET） */
    private SystemData.DepStatus seaweedDep() {
        SystemData.DepStatus dep = new SystemData.DepStatus();
        dep.name = "SeaweedFS 集群";
        if (!properties.getSeaweed().isEnabled()) {
            dep.state = "off";
            dep.detail = "未启用（SYNC_MONITOR_WEED_ENABLED）";
            return dep;
        }
        try {
            SeaweedData sw = seaweedCache.get(() -> seaweed.collect(new ArrayList<String>()));
            if (!sw.leaderOk) {
                dep.state = "down";
                dep.detail = "无 Leader";
            } else if (sw.slotMax <= 0 || sw.slotFree < 0 || sw.slotFree > sw.slotMax) {
                dep.state = "unknown";
                dep.detail = "Leader 有主，但集群写入配额状态未取得，不能确认健康";
            } else if (sw.slotFree == 0) {
                dep.state = "down";
                dep.detail = "集群写入配额耗尽";
            } else if (sw.slotFree * 100.0 / sw.slotMax < 10) {
                dep.state = "warn";
                dep.detail = String.format("Leader %s · 槽位 %d/%d", sw.leader, sw.slotFree, sw.slotMax);
            } else {
                dep.state = "up";
                dep.detail = sw.slotMax > 0
                        ? String.format("Leader %s · 槽位 %d/%d", sw.leader, sw.slotFree, sw.slotMax)
                        : "Leader " + sw.leader;
            }
        } catch (RuntimeException e) {
            dep.state = "down";
            dep.detail = "状态查询失败: " + e.getMessage();
        }
        return dep;
    }

    /**
     * Linux 主机与进程探测：单次 500ms 采样窗口内完成两轮读取，差值算使用率/吞吐。
     * 进程 cmdline 全不可读（hidepid/用户隔离）时置 unknown，不把"看不见"误报成"不存在"。
     */
    private void collectLinux(SystemData data) {
        String pattern = properties.getService().getProcessPattern();
        boolean probeService = pattern != null && !pattern.isEmpty();

        long[] cpuA = LinuxProc.cpuTicks(LinuxProc.read("/proc/stat"));
        long[] diskA = LinuxProc.diskSectors(LinuxProc.read("/proc/diskstats"));
        long[] netA = LinuxProc.netBytes(LinuxProc.read("/proc/net/dev"));
        Integer pid = probeService ? LinuxProc.findPidByPattern(pattern) : null;
        long pidTicksA = pid != null ? LinuxProc.procTicks(LinuxProc.read("/proc/" + pid + "/stat")) : -1;
        long beginMs = System.currentTimeMillis();
        sleepQuietly(500);
        double elapsed = Math.max(0.1, (System.currentTimeMillis() - beginMs) / 1000.0);

        String statB = LinuxProc.read("/proc/stat");
        long[] cpuB = LinuxProc.cpuTicks(statB);
        long[] diskB = LinuxProc.diskSectors(LinuxProc.read("/proc/diskstats"));
        long[] netB = LinuxProc.netBytes(LinuxProc.read("/proc/net/dev"));
        long pidTicksB = pid != null ? LinuxProc.procTicks(LinuxProc.read("/proc/" + pid + "/stat")) : -1;

        SystemData.HostMetrics host = new SystemData.HostMetrics();
        host.os = System.getProperty("os.name") + " " + System.getProperty("os.version");
        host.cpuCores = LinuxProc.cpuCores(statB);
        double cpu = LinuxProc.cpuPercentBetween(cpuA, cpuB);
        host.cpuPercent = cpu < 0 ? null : cpu;
        host.diskReadMbPerSec = counterRate(diskA, diskB, 0, 512, elapsed);
        host.diskWriteMbPerSec = counterRate(diskA, diskB, 1, 512, elapsed);
        host.netRxMbPerSec = counterRate(netA, netB, 0, 1, elapsed);
        host.netTxMbPerSec = counterRate(netA, netB, 1, 1, elapsed);

        double[] load = LinuxProc.loadavg(LinuxProc.read("/proc/loadavg"));
        if (load != null) { host.load1 = load[0]; host.load5 = load[1]; host.load15 = load[2]; }
        double uptime = LinuxProc.uptimeSeconds(LinuxProc.read("/proc/uptime"));
        host.uptimeDays = uptime >= 0 ? Math.round(uptime / 86400.0 * 10) / 10.0 : null;

        Map<String, Long> mem = LinuxProc.meminfo(LinuxProc.read("/proc/meminfo"));
        long totalKb = orNegative(mem, "MemTotal");
        long availKb = orNegative(mem, "MemAvailable");
        if (totalKb > 0 && availKb >= 0 && availKb <= totalKb) {
            host.memTotalGb = round1(totalKb / 1_048_576.0);
            host.memUsedGb = round1((totalKb - availKb) / 1_048_576.0);
            host.memPercent = Math.round((totalKb - availKb) * 1000.0 / totalKb) / 10.0;
        }
        long swapTotalKb = orNegative(mem, "SwapTotal");
        long swapFreeKb = orNegative(mem, "SwapFree");
        if (swapTotalKb >= 0 && swapFreeKb >= 0 && swapFreeKb <= swapTotalKb) {
            host.swapTotalGb = round1(swapTotalKb / 1_048_576.0);
            host.swapUsedGb = round1((swapTotalKb - swapFreeKb) / 1_048_576.0);
        }
        data.host = host;
        if (host.cpuPercent == null || host.memPercent == null || host.diskReadMbPerSec == null
                || host.netRxMbPerSec == null) {
            data.warnings.add("部分主机资源采样不可用，缺失值不代表零占用");
        }

        if (!probeService) { return; }
        data.service = serviceProcess(data, pattern, pid, pidTicksA, pidTicksB, elapsed);
    }

    private SystemData.ServiceProcess serviceProcess(SystemData data, String pattern, Integer pid,
                                                     long pidTicksA, long pidTicksB, double elapsed) {
        SystemData.ServiceProcess service = new SystemData.ServiceProcess();
        service.pattern = pattern;
        if (pid == null) {
            if (LinuxProc.anyCmdlineReadable()) {
                service.state = "missing";
            } else {
                service.state = "unknown";
                data.warnings.add("进程 cmdline 全部不可读（hidepid/用户隔离），无法探测主服务进程");
            }
            applyServiceCumulative(service, -1L);   // 未运行：冻结在最后结算的累计
            return service;
        }
        service.state = "running";
        service.pid = pid;
        service.cmdline = safeCmdline(LinuxProc.rawCmdlineOf(pid));
        String status = LinuxProc.read("/proc/" + pid + "/status");
        long rssKb = LinuxProc.statusKb(status, "VmRSS");
        if (rssKb >= 0) { service.rssGb = Math.round(rssKb / 1_048_576.0 * 100) / 100.0; }
        long threads = LinuxProc.statusKb(status, "Threads");
        service.threads = threads < 0 ? null : (int) threads;
        long startTick = LinuxProc.procStartTick(LinuxProc.read("/proc/" + pid + "/stat"));
        double bootEpoch = LinuxProc.bootEpochSeconds();
        long startedMs = -1L;
        if (startTick >= 0 && bootEpoch > 0) {
            startedMs = (long) ((bootEpoch + startTick / (double) LinuxProc.CLK_TCK) * 1000);
            service.uptimeSeconds = Math.max(0, (System.currentTimeMillis() - startedMs) / 1000);
        }
        applyServiceCumulative(service, startedMs);
        if (pidTicksA >= 0 && pidTicksB >= pidTicksA) {
            // 单核 = 100%（Java 多线程可超 100，页面已注明口径）
            service.cpuPercent = Math.round((pidTicksB - pidTicksA) / (double) LinuxProc.CLK_TCK / elapsed * 1000) / 10.0;
        }
        return service;
    }

    /** 缺样本/计数器回退为未知，不能产生虚假的零值或大尖峰。 */
    static Double counterRate(long[] a, long[] b, int index, double unitBytes, double elapsed) {
        if (a == null || b == null || b[index] < a[index] || elapsed <= 0) { return null; }
        return bytesToMbPerSec((b[index] - a[index]) * unitBytes, elapsed);
    }

    private static double bytesToMbPerSec(double bytes, double elapsed) {
        return Math.round(Math.max(0, bytes) / 1_048_576.0 / elapsed * 10) / 10.0;
    }

    private static long orNegative(Map<String, Long> map, String key) {
        Long v = map.get(key);
        return v == null ? -1 : v;
    }

    /**
     * 命令行脱敏（第三轮审核 P3-1）：/api/system 无认证，而运维历史习惯曾把凭据放上
     * 命令行——-D 系统属性统一只留键名；任何含 password/secret/token/credential 的
     * 参数只留到等号；总长仍封顶 160。
     */
    static String safeCmdline(String cmdline) {
        if (cmdline == null || cmdline.isEmpty()) { return cmdline; }
        // /proc 保留 argv 的 NUL 边界，带空格的参数值必须整体脱敏。
        String[] tokens = cmdline.indexOf('\0') >= 0 ? cmdline.split(String.valueOf('\0')) : cmdline.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        boolean maskNext = false;
        for (String token : tokens) {
            if (sb.length() > 0) { sb.append(' '); }
            if (maskNext) {
                sb.append("***");
                maskNext = false;
                continue;
            }
            sb.append(maskToken(token));
            String lower = token.toLowerCase(java.util.Locale.ROOT);
            maskNext = token.startsWith("-") && token.indexOf('=') < 0
                    && (lower.contains("password") || lower.contains("secret")
                    || lower.contains("token") || lower.contains("credential"));
        }
        String joined = sb.toString();
        return joined.length() > 160 ? joined.substring(0, 160) + "…" : joined;
    }

    private static String maskToken(String token) {
        if (token.startsWith("-D")) {
            int eq = token.indexOf('=');
            return eq >= 0 ? token.substring(0, eq + 1) + "***" : "-D***";
        }
        String lower = token.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("password") || lower.contains("secret")
                || lower.contains("token") || lower.contains("credential")) {
            int eq = token.indexOf('=');
            return eq >= 0 ? token.substring(0, eq + 1) + "***" : "***";
        }
        return token;
    }

    private static double round1(double v) { return Math.round(v * 10) / 10.0; }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ---------- helpers ----------

    /** 集群级告警（槽位口径）：无主红 / 槽位耗尽红（8 月事故形态即 Free=0）/ 余量不足一成黄（只报警不动手） */
    private void seaweedAlerts(OverviewData data) {
        if (!properties.getSeaweed().isEnabled()) { return; }
        SeaweedData sw;
        try { sw = seaweedCache.get(() -> seaweed.collect(new ArrayList<String>())); }
        catch (RuntimeException e) { warn(data, "SeaweedFS 集群采集失败: " + e.getMessage()); return; }
        if (sw.notes != null) { data.warnings.addAll(sw.notes); }
        if (!sw.leaderOk) {
            data.alerts.add(alert("red", "SeaweedFS master 无 Leader，集群存在只读风险", ""));
            return;
        }
        if (sw.slotMax > 0) {
            if (sw.slotFree <= 0) {
                data.alerts.add(alert("red", String.format(
                        "SeaweedFS 卷槽位耗尽（Free=0/%d），写入将失败——8 月事故形态", sw.slotMax), ""));
            } else if (sw.slotFree * 100.0 / sw.slotMax < 10) {
                data.alerts.add(alert("yellow", String.format("SeaweedFS 可用卷槽位 %d/%d（%.1f%%），不足一成",
                        sw.slotFree, sw.slotMax, sw.slotFree * 100.0 / sw.slotMax), ""));
            }
        }
    }

    /** 写入探针告警（总览）：失败红（带首轮错误现场）；超 3 个周期 + 2 分钟无新结果黄
     *  （探测自身停摆的看门狗——"长期没测"不能冒充"正常"）。首轮从未出结果且提交
     *  超阈值也黄（首轮卡死看门狗，审核 20260920 M3）；刚启动阈值内、关闭
     *  （enabled=false）整面静默 */
    private void writeProbeAlerts(OverviewData data) {
        MonitorProperties.WriteProbe config = properties.getWriteProbe();
        if (!config.isEnabled() || writeProbe == null) { return; }
        long staleMs = 3L * config.getIntervalMinutes() * 60_000L + 2 * 60_000L;
        WriteProbeStatus.Result r = writeProbe.last();
        if (r == null) {
            long began = writeProbe.attemptStartedAt();
            if (began > 0 && System.currentTimeMillis() - began > staleMs) {
                data.alerts.add(alert("yellow", String.format(
                        "存储写入探针首次探测 %d 分钟无结果，探针疑似卡死",
                        (System.currentTimeMillis() - began) / 60_000L), ""));
            }
            return;
        }
        if (!r.ok) {
            data.alerts.add(alert("red", "存储写入探针失败："
                    + (r.error == null || r.error.isEmpty() ? "写/删未全部完成" : r.error), ""));
            return;
        }
        if (System.currentTimeMillis() - r.finishedAt > staleMs) {
            data.alerts.add(alert("yellow", String.format(
                    "存储写入探针 %d 分钟无新结果（超 3 个周期），探测疑似停摆",
                    (System.currentTimeMillis() - r.finishedAt) / 60_000L), ""));
        }
    }

    /** 存储页探针卡片数据：与总览告警同一来源；无结果时 ran=false + 首轮开始时刻
     *  交前端判"等待首轮/首轮卡死"，与 writeProbeAlerts 同阈值同口径 */
    private WriteProbeData writeProbeData() {
        WriteProbeData d = new WriteProbeData();
        d.enabled = properties.getWriteProbe().isEnabled();
        d.intervalMinutes = properties.getWriteProbe().getIntervalMinutes();
        if (writeProbe == null) { return d; }
        d.attemptStartedAtMs = writeProbe.attemptStartedAt();
        WriteProbeStatus.Result r = writeProbe.last();
        if (r == null) { return d; }
        d.ran = true;
        d.ok = r.ok;
        d.finishedAtMs = r.finishedAt;
        d.finishedAt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(r.finishedAt));
        d.durationMs = r.durationMs;
        d.filesWritten = r.filesWritten;
        d.filesDeleted = r.filesDeleted;
        d.error = r.error;
        return d;
    }

    private StorageData.Projection projectionFromHistory(StorageData data) {
        StorageData.FsUsage main = data.filesystems.isEmpty() ? null : data.filesystems.get(0);
        if (dbMon == null || dbMonCircuit.open() || main == null) {
            return CapacityProjection.unavailable("挂载端容量或趋势库不可用，暂不预测");
        }
        try {
            List<CapacityProjection.Sample> samples = dbMon.query(
                    "SELECT ts, total_gb, used_gb FROM fs_sample WHERE mount = ? "
                    + "AND ts >= DATE_SUB(NOW(), INTERVAL 7 DAY) ORDER BY ts DESC LIMIT 200",
                    (rs, rowNum) -> new CapacityProjection.Sample(rs.getTimestamp(1).getTime(),
                            rs.getDouble(2), rs.getDouble(3)), main.mount);
            return CapacityProjection.calculate(main, samples, System.currentTimeMillis());
        } catch (RuntimeException e) {
            tripIfConnFailure(dbMonCircuit, e);
            return CapacityProjection.unavailable("趋势查询失败，暂不预测");
        }
    }

    /**
     * 水位探测锚 = 共享挂载点（df 口径），影子期院级 final-root 未建也能取到；
     * 挂载身份无法确认返回 -1：水位未知必须亮灰灯 + 红告警，
     * 绝不能以 0% 冒充绿灯（深审 P3-1）。
     */
    private double storagePercentOf(OverviewData data) {
        try {
            FileStore store = FilesystemProbe.mountedStore(properties.getMountPoint());
            double total = store.getTotalSpace() / 1_073_741_824.0;
            if (total > 0) {
                return Math.round((total - store.getUsableSpace() / 1_073_741_824.0) * 1000 / total) / 10.0;
            }
        } catch (Exception e) { warn(data, "挂载点水位读取失败: " + e.getMessage()); }
        return -1;
    }

    /** 自身趋势库的积压序列；无影像返回 null（页面隐藏迷你图） */
    private List<long[]> backlogHistory(String hospitalCode) {
        if (dbMon == null || dbMonCircuit.open()) { return null; }
        try {
            List<long[]> points = new ArrayList<long[]>();
            dbMon.query("SELECT UNIX_TIMESTAMP(ts) * 1000, pending FROM backlog_sample "
                    + "WHERE hospital_code = ? AND ts >= DATE_SUB(NOW(), INTERVAL 7 DAY) ORDER BY ts ASC", rs -> {
                points.add(new long[]{rs.getLong(1), rs.getLong(2)});
            }, hospitalCode);
            return points;
        } catch (RuntimeException e) { tripIfConnFailure(dbMonCircuit, e); return null; }
    }

    private static final class OverviewAvailability {
        boolean states, scan, newJobs, oldest, failed, quarSplit;
    }

    /** 每项成功后单独标记，部分失败不能把空 Map 当作正常零值。 */
    private void collectOverviewCounts(OverviewData data,
                                       Map<String, Map<String, Long>> stateCounts,
                                       Map<String, Long> lastScanMinutes,
                                       Map<String, Long> newJobs,
                                       Map<String, Long> oldestPending,
                                       Map<String, Long> failedFiles,
                                       Map<String, Long> downloadQuar, OverviewAvailability known) {
        try {
            db360.query("SELECT hospital_code, state, COUNT(*) cnt FROM sync_job "
                    + "GROUP BY hospital_code, state", rs -> {
                Map<String, Long> m = stateCounts.get(rs.getString(1));
                if (m == null) { m = new HashMap<String, Long>(); stateCounts.put(rs.getString(1), m); }
                m.put(rs.getString(2), rs.getLong(3));
            });
            known.states = true;
        } catch (RuntimeException e) { warn(data, "状态分布查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }
        if (db360Circuit.open()) { return; }

        // 心跳按医院聚合各 FTP 来源的 sync_scan_cursor（多来源时每院多行）——
        // 不走 sync_event 流水大表：idx_type_time 不含 hospital_code，回表分组是全系统最重的查询（深审 P1-a）
        try {
            Map<String, Map<String, Long>> sources = new HashMap<>();
            db360.query("SELECT hospital_code, TIMESTAMPDIFF(MINUTE, last_scan_at, NOW()), source_id "
                    + "FROM sync_scan_cursor", rs -> {
                long minutes = rs.getLong(2);
                long age = rs.wasNull() ? 9999L : minutes;
                String source = rs.getString(3);
                sources.computeIfAbsent(rs.getString(1), k -> new HashMap<>())
                        .put(source == null ? "" : source, age);
            });
            for (MonitorProperties.Hospital hospital : properties.getHospitals()) {
                for (String code : hospital.ledgerCodes()) {
                    Map<String, Long> observed = sources.get(code);
                    List<String> expected = hospital.getActiveSources().get(code);
                    if (observed == null && expected == null) { continue; }
                    long worst = 0;
                    if (expected == null) {
                        for (long age : observed.values()) { worst = Math.max(worst, age); }
                    } else {
                        for (String source : expected) {
                            Long age = observed == null ? null : observed.get(source);
                            worst = Math.max(worst, age == null ? 9999L : age);
                        }
                    }
                    lastScanMinutes.put(code, worst);
                }
            }
            known.scan = true;
        } catch (RuntimeException e) { warn(data, "扫描心跳查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }
        if (db360Circuit.open()) { return; }

        try {
            newJobs.putAll(countByHospital(
                "SELECT hospital_code, COUNT(*) FROM sync_job "
                        + "WHERE first_seen_at >= DATE_SUB(NOW(), INTERVAL 24 HOUR) GROUP BY hospital_code"));
            known.newJobs = true;
        } catch (RuntimeException e) { warn(data, "新增检查查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }
        if (db360Circuit.open()) { return; }

        try {
            db360.query("SELECT hospital_code, MIN(first_seen_at) FROM sync_job "
                    + "WHERE state IN " + SyncStates.IN_FLIGHT + " GROUP BY hospital_code", rs -> {
                Timestamp ts = rs.getTimestamp(2);
                double hours = ts == null ? 0 : (System.currentTimeMillis() - ts.getTime()) / 3_600_000.0;
                oldestPending.put(rs.getString(1), Math.round(hours));
            });
            known.oldest = true;
        } catch (RuntimeException e) { warn(data, "最老在途查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }
        if (db360Circuit.open()) { return; }

        // 失败不进缓存；正常的空集才代表零失败。
        try {
            failedFiles.putAll(failedFilesCache.get(() -> countByHospital(
                "SELECT j.hospital_code, COUNT(*) FROM sync_artifact a "
                        + "JOIN sync_job j ON j.id = a.job_id WHERE a.state = 'FAILED'"
                        + FailureFacets.EXCLUDE_SQL
                        + " GROUP BY j.hospital_code")));
            known.failed = true;
        } catch (RuntimeException e) { warn(data, "失败文件查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }

        // 下载面隔离拆分（20261013 外审 F3）：QUARANTINED 里 message 命中下载面
        // 指纹的计失败；查询失败时拆分未知（外审 R11）——不按 0 拆虚构全成功，
        // 卡片侧把 QUAR 整体退出成功/异常两栏，黄条如实提示
        try {
            downloadQuar.putAll(quarantineSplitCache.get(() -> countByHospital(
                "SELECT j.hospital_code, COUNT(*) FROM sync_job j "
                        + "WHERE j.state = 'QUARANTINED' AND "
                        + QuarClassification.downloadSidePredicate("j")
                        + " GROUP BY j.hospital_code")));
            known.quarSplit = true;
        } catch (RuntimeException e) { warn(data, "下载面隔离拆分查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }
    }

    /** 医院详情台账查询（IN 该院全部 ledger code）；熔断跳闸后跳过余下查询（首个失败即止损） */
    private void collectHospitalCounts(MonitorProperties.Hospital h, HospitalDetailData d) {
        List<String> codes = h.ledgerCodes();
        String in = placeholders(codes.size());
        Object[] args = codes.toArray();
        // 下载面隔离拆分（20261013 外审 F3，与总览卡同口径）：message 命中下载面
        // 指纹的隔离计失败；查询失败时拆分未知（外审 R11：不按 0 拆虚构全成功，
        // QUAR 不进环图任何一类，黄条如实提示采集失败）
        long downloadQuarCount = 0L;
        boolean quarSplitKnown = false;
        try {
            final long[] downloadQuar = new long[1];
            db360.query("SELECT COUNT(*) FROM sync_job WHERE hospital_code IN (" + in + ") "
                    + "AND state = 'QUARANTINED' AND " + QuarClassification.downloadSidePredicate(null),
                    rs -> { downloadQuar[0] = rs.getLong(1); }, args);
            downloadQuarCount = downloadQuar[0];
            quarSplitKnown = true;
        } catch (RuntimeException e) { warn(d, "下载面隔离拆分查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }

        // 失败文件数不再单查：与失败原因分布（failureReasons，同谓词同 IN 码）
        // 复用同一采集结果求和＝明细页永远同源（外审 R8/R11：环图退出失败文件类，
        // 文件级 KPI 单列在 d.failedFiles——检查环图不得混入文件单位）

        try {
            // 状态明细按链路时序定序（SyncStates 14 态顺序），零值不占位；未知状态缀尾
            Map<String, Long> byState = new HashMap<String, Long>();
            db360.query("SELECT state, COUNT(*) cnt FROM sync_job WHERE hospital_code IN (" + in + ") "
                    + "GROUP BY state", rs -> { byState.put(rs.getString(1), rs.getLong(2)); }, args);
            d.stateCounts = new ArrayList<NameValue>();
            d.categoryCounts = new ArrayList<NameValue>();
            for (Map.Entry<String, String> e : SyncStates.STATE_LABELS.entrySet()) {
                Long cnt = byState.get(e.getKey());
                // 隔离数字只显示下载面（20261016 用户拍板）：登记/归属裁决面隔离
                // （对方作业已发布＝影像在库）已计入成功，不在监控显示——「已隔离」
                // 行只报下载面指纹计数，下载面为零则整行隐藏（零值不占位）
                long shown = "QUARANTINED".equals(e.getKey())
                        ? Math.min(downloadQuarCount, cnt == null ? 0L : cnt)
                        : (cnt == null ? 0L : cnt);
                if (shown > 0) { d.stateCounts.add(new NameValue(e.getValue(), shown)); }
            }
            for (Map.Entry<String, Long> e : byState.entrySet()) {
                if (!SyncStates.STATE_LABELS.containsKey(e.getKey()) && e.getValue() > 0) {
                    d.stateCounts.add(new NameValue(e.getKey(), e.getValue()));
                }
            }
            Map<String, Long> cat = new HashMap<String, Long>();
            for (Map.Entry<String, Long> entry : byState.entrySet()) {
                String state = entry.getKey();
                long cnt = entry.getValue();
                // QUARANTINED 计成功（三表弃用口径 20261013，与总览卡同归类）：
                // 登记面隔离出自登记/归属裁决（对方已发布＝影像在库），文件同步本体未失
                if ("PARSED".equals(state) || "REGISTERED".equals(state)
                        || "QUARANTINED".equals(state)) { add(cat, "成功", cnt); }
                else if ("EMPTY_SOURCE".equals(state)) { add(cat, "无影像", cnt); }
                    // FTP 阻断/整检查不可解析：文件未入库，与下载面隔离同置「隔离」类
                else if ("FTP_BLOCKED".equals(state) || "UNPARSEABLE".equals(state)) { add(cat, "隔离", cnt); }
                else if (!"CANCELLED".equals(state)) { add(cat, "执行中", cnt); }
            }
            // 下载面隔离（文件本体未入库）从成功挪入隔离——与总览卡 abnormal 同拆分；
            // 拆分未知（查询失败）时 QUAR 整体退出环图：既不虚构成功也不虚构隔离
            //（外审 R11），黄条已如实提示
            Long quarTotal = byState.get("QUARANTINED");
            if (quarSplitKnown) {
                long quarShift = Math.min(downloadQuarCount, quarTotal == null ? 0L : quarTotal);
                if (quarShift > 0) {
                    add(cat, "成功", -quarShift);
                    add(cat, "隔离", quarShift);
                }
            } else if (quarTotal != null && quarTotal > 0) {
                add(cat, "成功", -quarTotal);
            }
            // 环图全检查口径四类互斥（外审 R8）：失败是文件级指标（同一检查可同时
            // 贡献成功检查与失败文件，单位混置会虚增检查总数、扭曲成功占比）——
            // 失败文件数单列 d.failedFiles（failureReasons 求和，与明细页同源）
            d.categoryCounts.add(new NameValue("成功", cat.containsKey("成功") ? cat.get("成功") : 0));
            d.categoryCounts.add(new NameValue("执行中", cat.containsKey("执行中") ? cat.get("执行中") : 0));
            d.categoryCounts.add(new NameValue("无影像", cat.containsKey("无影像") ? cat.get("无影像") : 0));
            d.categoryCounts.add(new NameValue("隔离", cat.containsKey("隔离") ? cat.get("隔离") : 0));
        } catch (RuntimeException e) { warn(d, "状态分布与归类查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }
        if (db360Circuit.open()) { return; }

        // 每日新发现 / 完成检查（巡检查询 15/16 口径；20261018 起按下载收尾呈现：
        // 完成锚 registered_at＝首次 CAS 进 REGISTERED 即落——停放收尾同落，当前
        // 「下载先行、注册暂缓」模式下就是下载收尾时点，非真注册量。字段名不动：
        // 稳定一次落值，改按 last_state_changed_at 流式判日会让同一检查跨日重计）
        try {
            Map<String, long[]> byDay = new java.util.TreeMap<String, long[]>();
            db360.query("SELECT DATE_FORMAT(first_seen_at, '%Y-%m-%d') d, COUNT(*) cnt FROM sync_job "
                    + "WHERE hospital_code IN (" + in + ") AND first_seen_at >= DATE_SUB(NOW(), INTERVAL 30 DAY) "
                    + "GROUP BY d", rs -> {
                long[] v = byDay.get(rs.getString(1));
                if (v == null) { v = new long[2]; byDay.put(rs.getString(1), v); }
                v[0] += rs.getLong(2);
            }, args);
            db360.query("SELECT DATE_FORMAT(registered_at, '%Y-%m-%d') d, COUNT(*) cnt FROM sync_job "
                    + "WHERE hospital_code IN (" + in + ") AND registered_at IS NOT NULL "
                    + "AND registered_at >= DATE_SUB(NOW(), INTERVAL 30 DAY) GROUP BY d", rs -> {
                long[] v = byDay.get(rs.getString(1));
                if (v == null) { v = new long[2]; byDay.put(rs.getString(1), v); }
                v[1] += rs.getLong(2);
            }, args);
            for (Map.Entry<String, long[]> e : byDay.entrySet()) {
                HospitalDetailData.ThroughputDay day = new HospitalDetailData.ThroughputDay();
                day.day = e.getKey();
                day.discovered = e.getValue()[0];
                day.completed = e.getValue()[1];
                d.daily.add(day);
            }
        } catch (RuntimeException e) { warn(d, "每日吞吐查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }
        if (db360Circuit.open()) { return; }

        // 每日文件数/字节量：sync_artifact 大表禁按日聚合（created_at 无索引），
        // 读自建库的每日书签结算（TrendSampler 逐日写入；今日实时值在总览 KPI）
        if (dbMon != null && !dbMonCircuit.open()) {
            try {
                dbMon.query("SELECT DATE_FORMAT(day, '%Y-%m-%d'), files, bytes FROM artifact_daily_v2 "
                        + "WHERE hospital_code = ? AND day >= DATE_SUB(CURDATE(), INTERVAL 30 DAY) "
                        + "ORDER BY day", rs -> {
                    String day = rs.getString(1);
                    for (HospitalDetailData.ThroughputDay t : d.daily) {
                        if (t.day.equals(day)) {
                            t.files = rs.getLong(2);
                            t.bytesGb = Math.round(rs.getLong(3) / 1_073_741_824.0 * 10) / 10.0;
                            break;
                        }
                    }
                }, h.getCode());
            } catch (RuntimeException e) {
                tripIfConnFailure(dbMonCircuit, e);
                log.debug("每日文件量暂不可用: {}", e.getMessage());
            }
        }

        try {
            List<NameValue> reasons = new ArrayList<NameValue>();
            db360.query("SELECT a.error_class, COUNT(*) cnt FROM sync_artifact a "
                    + "JOIN sync_job j ON j.id = a.job_id WHERE j.hospital_code IN (" + in + ") "
                    + "AND a.state = 'FAILED'" + FailureFacets.EXCLUDE_SQL + " GROUP BY a.error_class", rs -> {
                String raw = rs.getString(1);
                reasons.add(new NameValue(ErrorClasses.displayName(raw), rs.getLong(2)));
            }, args);
            d.failureReasons = reasons;
        } catch (RuntimeException e) { warn(d, "失败原因查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }
        if (db360Circuit.open()) { return; }

        // 扫描块进度（sync_scan_chunk）：SPLIT 父行永不写 last_success_at，排除后才不虚增
        // 未完成数（xxx3 会恒多 ~18）；xxx3 回灌期 total 持续上涨（见到才建行，行数≠树规模），
        // 故不据此编造 ETA——预计剩余时长留空，进度以 done/total 呈现
        try {
            db360.query("SELECT count(*), sum(last_success_at is not null), sum(status = 'FAILED'), "
                    + "max(last_success_at) FROM sync_scan_chunk WHERE hospital_code IN (" + in + ") "
                    + "AND status <> 'SPLIT'", rs -> {
                d.scan.total = rs.getLong(1);
                d.scan.done = rs.getLong(2);
                d.scan.failed = rs.getLong(3);
                Timestamp lastOk = rs.getTimestamp(4);
                d.scan.lastOk = lastOk == null ? null
                        : new SimpleDateFormat("MM-dd HH:mm").format(lastOk);
            }, args);
        } catch (RuntimeException e) { warn(d, "扫描块进度查询失败: " + e.getMessage()); tripIfConnFailure(db360Circuit, e); }
    }

    private String displayCode(String ledgerCode) {
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            if (h.ledgerCodes().contains(ledgerCode)) { return h.getCode(); }
        }
        return ledgerCode;
    }

    private Map<String, Long> countByHospital(String sql) {
        Map<String, Long> map = new HashMap<String, Long>();
        db360.query(sql, rs -> { map.put(rs.getString(1), rs.getLong(2)); });
        return map;
    }

    /**
     * 今日同步量（全局 KPI + 各院卡片今日位）：一条 SQL 读自建库 download_daily
     * 当日全部行（全局行 hospital_code='' 与各院行同批取回）——口径=当日有状态
     * 推进且处于成功侧四态的检查中未失败的文件（last_state_changed_at 判日，
     * 含接管存量与跨日推进），TrendSampler 整点重算覆盖写，≤1h 滞后。KPI 与卡片
     * 必须同一条 SELECT：两次独立读会被整点重算事务的提交夹在中间，拼出卡片旧批/
     * KPI 新批的混合快照并活满一个快照周期（20260924 外审 M24-2）；单语句一致性
     * 读下任何提交点要么全批可见要么全批不可见。全局行不存在（部署首个整点前）
     * KPI 置 null、页面显示 —；各院行缺席卡片今日位保持 null。小表主键点查，
     * 随快照周期直接读，无独立节流。
     */
    private void fillTodayVolumes(OverviewData data) {
        if (dbMon == null || dbMonCircuit.open()) { return; }
        try {
            final long[] kpi = new long[2];
            final boolean[] found = new boolean[1];
            Map<String, Double> todayGb = new HashMap<String, Double>();
            dbMon.query("SELECT hospital_code, files, bytes FROM download_daily "
                    + "WHERE day = CURDATE()", rs -> {
                String code = rs.getString(1);
                if (code.isEmpty()) {
                    found[0] = true;
                    kpi[0] = rs.getLong(2);
                    kpi[1] = rs.getLong(3);
                } else {
                    todayGb.put(code, rs.getLong(3) / 1_073_741_824.0);
                }
            });
            if (found[0]) {
                data.kpi.filesToday = kpi[0];
                data.kpi.bytesTodayGb = Math.round(kpi[1] / 1_073_741_824.0 * 10) / 10.0;
            }
            for (OverviewData.HospitalCard c : data.hospitals) {
                Double g = todayGb.get(c.code);
                c.todayGb = g != null ? Math.round(g * 10) / 10.0 : null;
            }
        } catch (RuntimeException e) {
            tripIfConnFailure(dbMonCircuit, e);
            log.debug("今日同步量读取暂不可用: {}", e.getMessage());
        }
    }

    /**
     * 卡片累计同步量：读自建库 artifact_total_v2（每日结算并账；口径 = 排除 REUSED 的台账
     * 字节，影子期≈已扫描量、切换后≈落盘占用）。行未建立（基线未结算）保持
     * null，页面显示 —。与今日量分属两个维度（结算源与批次各自独立、无同批
     * 约束），独立读。
     */
    private void fillCardTotals(OverviewData data) {
        if (dbMon == null || dbMonCircuit.open()) { return; }
        try {
            Map<String, Double> totalTb = new HashMap<String, Double>();
            dbMon.query("SELECT hospital_code, bytes FROM artifact_total_v2 WHERE hospital_code <> ''",
                    rs -> { totalTb.put(rs.getString(1), rs.getLong(2) / 1_099_511_627_776.0); });
            for (OverviewData.HospitalCard c : data.hospitals) {
                Double t = totalTb.get(c.code);
                c.totalTb = t != null ? Math.round(t * 100) / 100.0 : null;
            }
        } catch (RuntimeException e) {
            tripIfConnFailure(dbMonCircuit, e);
            log.debug("卡片累计量读取暂不可用: {}", e.getMessage());
        }
    }

    /** 台账 code → 展示名（医院11 系三码都归"医院11"；未匹配返回原 code） */
    private String ledgerName(String ledgerCode) {
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            if (h.ledgerCodes().contains(ledgerCode)) {
                return h.getName() != null && !h.getName().isEmpty() ? h.getName() : ledgerCode;
            }
        }
        return ledgerCode;
    }

    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) { if (i > 0) { sb.append(','); } sb.append('?'); }
        return sb.toString();
    }

    private static void add(Map<String, Long> map, String key, long delta) {
        Long v = map.get(key);
        map.put(key, (v == null ? 0 : v) + delta);
    }

    private static long sum(Map<String, Long> states, String... keys) {
        if (states == null) { return 0; }
        long total = 0;
        for (String k : keys) {
            Long v = states.get(k);
            if (v != null) { total += v; }
        }
        return total;
    }

    private static OverviewData.AlertItem alert(String level, String text, String since) {
        OverviewData.AlertItem item = new OverviewData.AlertItem();
        item.level = level;
        item.text = text;
        item.since = since;
        return item;
    }

    private static OverviewData.AlertItem alert(String kind, String level, String text, String since) {
        OverviewData.AlertItem item = alert(level, text, since);
        item.kind = kind;
        return item;
    }

    private static void warn(Object model, String message) {
        log.warn("{}", message);
        if (model instanceof OverviewData && ((OverviewData) model).warnings != null) {
            ((OverviewData) model).warnings.add(message);
        } else if (model instanceof HospitalDetailData && ((HospitalDetailData) model).warnings != null) {
            ((HospitalDetailData) model).warnings.add(message);
        } else if (model instanceof FailuresData && ((FailuresData) model).warnings != null) {
            ((FailuresData) model).warnings.add(message);
        } else if (model instanceof StorageData && ((StorageData) model).warnings != null) {
            ((StorageData) model).warnings.add(message);
        }
    }

    private MonitorProperties.Hospital requireHospital(String code) {
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            if (h.getCode().equals(code)) { return h; }
        }
        throw new IllegalArgumentException("未配置的医院: " + code);
    }

    private String now() { return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()); }
}
