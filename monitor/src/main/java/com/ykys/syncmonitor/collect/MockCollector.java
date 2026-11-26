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
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TimeZone;

/**
 * 演示数据采集器（sync-monitor.mode=mock）。
 * 数值按医院 code 播种生成、进程内稳定，用于前端开发与评审演示。
 */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        prefix = "sync-monitor", name = "mode", havingValue = "mock", matchIfMissing = true)
public class MockCollector implements Collector {

    private final MonitorProperties properties;
    private final long boot = System.currentTimeMillis();

    public MockCollector(MonitorProperties properties) {
        this.properties = properties;
    }

    @Override
    public OverviewData overview() {
        OverviewData data = new OverviewData();
        data.generatedAt = now();
        data.mode = "mock";
        data.mainServiceState = "running"; // 演示状态，与 mock 服务状态页一致
        data.kpi = new OverviewData.Kpi();
        data.alerts = new ArrayList<OverviewData.AlertItem>();
        data.hospitals = new ArrayList<OverviewData.HospitalCard>();
        // filesToday/bytesTodayGb 是包装类型（null=download_daily 当日行未建立）：mock 演示行已建立的形态，从 0 起算
        data.kpi.filesToday = 0L;
        data.kpi.bytesTodayGb = 0.0;

        double storagePercent = 93.2;
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            Random r = new Random(h.getCode().hashCode());
            OverviewData.HospitalCard c = new OverviewData.HospitalCard();
            c.code = h.getCode();
            c.name = displayName(h);
            c.lastScanMinutesAgo = 2 + r.nextInt(14);
            c.newJobs24h = 40 + r.nextInt(220);
            c.executing = 3 + r.nextInt(28);
            c.success = 8000 + r.nextInt(52000);
            c.abnormal = 0;
            c.empty = 10 + r.nextInt(190);
            // 积压基数压在 8h 预警线以下（演示"绝大多数医院正常"；偏慢/异常由专属演示院播种）
            c.oldestPendingHours = 1.0 + r.nextInt(6);
            // 失败文件存量语义（FAILED 待治理清单）：默认全正常，仅演示院 xxx5 播种异常
            c.failedFiles = 0;
            // 数据位：今日同步量（GB）与累计同步量（TB，全部入账字节口径）
            c.todayGb = 20.0 + r.nextInt(160);
            c.totalTb = Math.round((8_000 + r.nextInt(30_000)) / 102.4) / 10.0;
            c.backlogSpark = spark(r, c.executing);

            c.activity = StatusLights.activity(c.lastScanMinutesAgo);
            c.failure = StatusLights.failure(c.failedFiles);
            c.sync = StatusLights.sync(c.activity, c.failure);
            c.backlog = StatusLights.backlog(c.oldestPendingHours);

            data.kpi.executing += c.executing;
            data.kpi.success += c.success;
            data.kpi.abnormal += c.abnormal;
            data.kpi.filesToday += 400 + r.nextInt(3000);
            data.kpi.bytesTodayGb += c.todayGb;
            data.hospitals.add(c);
        }
        // 演示常态：绝大多数医院全绿，仅 xxx5 挂失败、xxx11 扫描偏慢（黄灯）
        // xxx5 失败文件存量与详情页/失败明细页同源（demoFailures 播种，登记侧
        // 失败类与源端已删同样剔除），三处数字一致；未入库检查 10＝FTP/解析 9＋
        // 下载面隔离 1（隔离双面拆分 20261013，只进告警与环图隔离类，不点失败灯）
        setCard(data, "xxx5", card -> { card.abnormal = 10; card.failedFiles = (int) demoFailures("xxx5").stream()
                .filter(item -> !FailureFacets.OWNERSHIP_SIDE.contains(item.errorClass)
                        && !FailureFacets.VANISHED_SIDE.contains(item.errorClass)).count(); });
        setCard(data, "xxx11", card -> { card.lastScanMinutesAgo = 75; });
        // KPI 合计以播种后的终值为准（setCard 覆盖发生在循环累加之后）
        int abnormalTotal = 0;
        int failedFilesTotal = 0;
        for (OverviewData.HospitalCard card : data.hospitals) {
            abnormalTotal += card.abnormal;
            failedFilesTotal += card.failedFiles;
        }
        data.kpi.abnormal = abnormalTotal;
        data.kpi.failedFiles = failedFilesTotal;

        data.kpi.storagePercent = storagePercent;
        data.kpi.redline = properties.getRedlinePercent();
        data.kpi.warnline = properties.getWarnPercent();

        data.alerts.add(alert("yellow", "xxx5 未入库检查 10 个（阻断或隔离转人工，文件未落库），需关注", "5 小时前"));
        data.alerts.add(alert("yellow", "xxx11 扫描间隔偏长（75 分钟），超过预警阈值（60 分钟）", "刚刚"));
        data.alerts.add(alert("yellow", String.format("存储水位 %.1f%%，距停摆红线（%d%%）不足 2 个百分点",
                storagePercent, properties.getRedlinePercent()), "2 小时前"));
        for (OverviewData.HospitalCard card : data.hospitals) {
            if (card.failedFiles > 0) {
                OverviewData.AlertItem failure = alert(StatusLights.failure(card.failedFiles), card.name + " 失败文件存量 "
                        + card.failedFiles + (card.failedFiles >= 100 ? "，待治理清单超百" : "，请查看失败明细"), "刚刚");
                failure.kind = "failure";
                data.alerts.add(failure);
            }
        }
        return data;
    }

    @Override
    public HospitalDetailData hospitalDetail(String code) {
        MonitorProperties.Hospital h = requireHospital(code);
        Random r = new Random(code.hashCode());
        HospitalDetailData d = new HospitalDetailData();
        d.code = code;
        d.name = displayName(h);

        int executing = 3 + r.nextInt(28);
        int success = 8000 + r.nextInt(52000);
        // 与总览口径一致：仅演示院 xxx5 挂失败，其余医院全正常；
        // 隔离双面拆分（20261013 外审 F3，20261014 失败面收口，与 live 同归类）：
        // 登记面隔离计成功（对方已发布＝影像在库）；FTP/解析阻断＋下载面隔离
        // （文件本体未入库）进环图「隔离」类与告警文案，不进失败数字——失败=
        // 失败文件数（failureReasons 合计，与失败明细页同源同排除口径）
        int abnormal = "xxx5".equals(code) ? 9 : 0;
        int registrationQuar = abnormal > 0 ? 1 : 0;
        int downloadQuar = abnormal > 0 ? 1 : 0;
        int empty = 10 + r.nextInt(190);
        // 状态明细按链路时序定序（SyncStates 14 态顺序），零值不占位——与 live 同口径
        d.stateCounts = new ArrayList<NameValue>();
        d.stateCounts.add(new NameValue("已发现", executing / 4));
        d.stateCounts.add(new NameValue("静默判稳中", executing / 3));
        d.stateCounts.add(new NameValue("待下载", executing / 4));
        d.stateCounts.add(new NameValue("下载解析中", executing / 3));
        d.stateCounts.add(new NameValue("暂存待发布", executing / 5 + 1));
        d.stateCounts.add(new NameValue("文件已传输", success / 5));
        d.stateCounts.add(new NameValue("收尾中", 2));
        d.stateCounts.add(new NameValue("已收尾（下载完成）", success - success / 5));
        d.stateCounts.add(new NameValue("追加中", 1));
        if (abnormal > 0) { d.stateCounts.add(new NameValue("FTP持续不可达", abnormal / 2)); }
        d.stateCounts.add(new NameValue("无影像文件", empty));
        if (abnormal > 0) {
            d.stateCounts.add(new NameValue("确定性解析失败", abnormal - abnormal / 2));
        }
        // 已隔离行只显示下载面（20261016 用户拍板，与 live 同口径）：登记面隔离
        // 计成功不显示；下载面为零则整行不占位
        if (downloadQuar > 0) { d.stateCounts.add(new NameValue("已隔离", downloadQuar)); }
        int cancelled = r.nextInt(3);
        if (cancelled > 0) { d.stateCounts.add(new NameValue("已取消", cancelled)); }

        // 环图与图例顺序：成功 → 执行中 → 无影像 → 隔离——全检查口径四类互斥
        //（外审 R8，与 live 同口径：失败是文件级指标单列 d.failedFiles，不进环图）
        d.categoryCounts = new ArrayList<NameValue>();
        d.categoryCounts.add(new NameValue("成功", success + registrationQuar));
        d.categoryCounts.add(new NameValue("执行中", executing));
        d.categoryCounts.add(new NameValue("无影像", empty));
        d.categoryCounts.add(new NameValue("隔离", abnormal + downloadQuar));

        d.backlogSeries = spark(r, executing);
        d.daily = new ArrayList<HospitalDetailData.ThroughputDay>();
        for (int i = 29; i >= 0; i--) {
            HospitalDetailData.ThroughputDay day = new HospitalDetailData.ThroughputDay();
            day.day = dayOf(-i);
            long discovered = 30 + r.nextInt(90);
            day.discovered = discovered;
            day.completed = discovered - r.nextInt(5);
            day.files = day.completed * (6 + r.nextInt(6));
            day.bytesGb = Math.round(day.files * 0.35 * 10) / 10.0;
            d.daily.add(day);
        }

        // 失败原因分布与失败明细同源生成，两页数字对得上；正常院无失败记录；
        // 登记侧失败类与源端已删不计（口径同 live，见 FailureFacets 剔除集）
        d.failureReasons = new ArrayList<NameValue>();
        for (FailuresData.FailureItem item : demoFailures(code)) {
            if (FailureFacets.OWNERSHIP_SIDE.contains(item.errorClass)
                    || FailureFacets.VANISHED_SIDE.contains(item.errorClass)) { continue; }
            boolean merged = false;
            for (NameValue nv : d.failureReasons) {
                if (nv.name.equals(item.reason)) { nv.value++; merged = true; break; }
            }
            if (!merged) { d.failureReasons.add(new NameValue(item.reason, 1)); }
        }
        // 失败文件存量（文件级终局）= 失败原因分布合计——与 live 同口径
        int failedTotal = 0;
        for (NameValue nv : d.failureReasons) { failedTotal += nv.value; }
        d.failedFiles = failedTotal;

        HospitalDetailData.ChunkProgress scan = new HospitalDetailData.ChunkProgress();
        scan.total = 4200L;
        scan.done = 4060L + r.nextInt(100);
        scan.failed = "xxx5".equals(code) ? 2L : 0L;
        scan.etaHours = 3 + r.nextInt(8);
        // 最近推进：刚扫过几分钟（xxx5 演示扫描偏慢，配黄灯）
        scan.lastOk = minutesAgo("xxx5".equals(code) ? 75 : 2 + r.nextInt(14));
        d.scan = scan;
        return d;
    }

    @Override
    public FailuresData failures(String hospital, String reason, int page, int size) {
        List<FailuresData.FailureItem> all = new ArrayList<FailuresData.FailureItem>();
        long id = 1;
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            for (FailuresData.FailureItem item : demoFailures(h.getCode())) {
                item.id = id++;
                all.add(item);
            }
        }
        List<FailuresData.FailureItem> filtered = new ArrayList<FailuresData.FailureItem>();
        List<FailureFacets.Bucket> buckets = new ArrayList<>();
        // 登记侧失败类不入任何清单（口径同 live，注册失败不体现）；
        // 源端已删默认隐藏、显式选该原因时回原口径，演示同样可下钻
        boolean rawVanishedDrill = reason != null && !reason.isEmpty()
                && FailureFacets.VANISHED_SIDE.contains(ErrorClasses.classOf(reason));
        for (FailuresData.FailureItem item : all) {
            buckets.add(new FailureFacets.Bucket(item.hospital, item.errorClass, 1));
            if (hospital != null && !hospital.isEmpty() && !hospital.equals(item.hospital)) { continue; }
            if (FailureFacets.OWNERSHIP_SIDE.contains(item.errorClass)) { continue; }
            if (!rawVanishedDrill && FailureFacets.VANISHED_SIDE.contains(item.errorClass)) { continue; }
            if (reason != null && !reason.isEmpty() && !reason.equals(item.errorClass)
                    && !reason.equals(item.reason)) { continue; }
            filtered.add(item);
        }
        FailuresData data = new FailuresData();
        FailureFacets.apply(data, properties.getHospitals(), buckets, hospital, reason);
        int from = Math.max(0, (page - 1) * size);
        int to = Math.min(filtered.size(), from + size);
        data.items = from >= filtered.size() ? new ArrayList<FailuresData.FailureItem>()
                : filtered.subList(from, to);
        return data;
    }

    /**
     * 近 7 天失败清单播种（进程内稳定）：仅 xxx5 有失败记录（约 20+ 条，可演示分页），
     * 其余医院一律空清单——演示"绝大多数医院正常"的常态画面。混入 SOURCE_VANISHED
     * 行演示「源端已删」单列下钻（默认清单剔除、原因下拉计数保留）。
     */
    private List<FailuresData.FailureItem> demoFailures(String code) {
        List<FailuresData.FailureItem> items = new ArrayList<FailuresData.FailureItem>();
        if (!"xxx5".equals(code)) { return items; }
        String[] classes = {"TRANSFER_FAILED", "PARSE_FAILED", "DETERMINISTIC_INVALID",
                "BLANK_SOP_UID", "SERIES_UID_INVALID", "SOURCE_VANISHED"};
        Random r = new Random((code + "f").hashCode());
        int n = 18 + r.nextInt(10);
        for (int i = 0; i < n; i++) {
            FailuresData.FailureItem item = new FailuresData.FailureItem();
            item.id = 0;
            item.hospital = code;
            item.errorClass = classes[r.nextInt(classes.length)];
            item.reason = ErrorClasses.displayName(item.errorClass);
            item.studyRoot = "/image" + (1 + r.nextInt(6)) + "/"
                    + (20260700 + r.nextInt(200)) + "_exam";
            item.remotePath = item.studyRoot + "/" + (1000 + r.nextInt(9000)) + ".dcm";
            item.sizeBytes = 500_000L + r.nextInt(8_000_000);
            item.failedAt = minutesAgo(r.nextInt(60 * 48));
            item.retries = r.nextInt(6);
            items.add(item);
        }
        return items;
    }

    @Override
    public StorageData storage() {
        StorageData data = new StorageData();
        data.mode = "mock";
        data.generatedAt = now();
        StorageData.FsUsage fs = new StorageData.FsUsage();
        fs.mount = "/home/xxxSoftware/mount";
        fs.filesystemType = "fuse.seaweedfs";
        fs.source = "演示样本，非现网采集";
        fs.totalGb = 172_000;
        fs.usedGb = 160_304;
        fs.freeGb = fs.totalGb - fs.usedGb;
        fs.percent = 93.2;
        fs.redline = properties.getRedlinePercent();
        fs.warnline = properties.getWarnPercent();
        data.filesystems = new ArrayList<StorageData.FsUsage>();
        data.filesystems.add(fs);

        data.shares = new ArrayList<NameValue>();
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            Random r = new Random((h.getCode() + "s").hashCode());
            data.shares.add(new NameValue(displayName(h), 8_000 + r.nextInt(30_000)));
        }
        StorageData.Projection p = new StorageData.Projection();
        p.usedPercent = fs.percent;
        p.growthGbPerDay7d = 300.0;
        p.daysLeft = fs.freeGb / p.growthGbPerDay7d;
        p.status = "ready";
        p.sampleCount = 168;
        p.observedHours = 167.0;
        p.sampledTo = now();
        p.sampledFrom = minutesAgo(167 * 60);
        p.note = "演示趋势，不用于实际容量决策";
        data.projection = p;

        // SeaweedFS 集群演示（master /dir/status 槽位口径）：当任 Leader + 槽位水位 +
        // DataNodes 在册台数——卷数不代表空间可用性，不再演示逐台卷数分布
        SeaweedData cluster = new SeaweedData();
        cluster.leaderOk = true;
        cluster.leader = "192.0.2.34:9333";
        cluster.slotMax = 9696;
        cluster.slotFree = 3696;
        cluster.dataNodes = 18;
        data.cluster = cluster;

        // 写入探针演示（真探针只写 <mount-point>/.sync-monitor-probe 内本轮
        // 随机名原子新建的文件、随写随删）：mock 不在本机写盘，演示最近一轮健康结果
        WriteProbeData probe = new WriteProbeData();
        probe.enabled = true;
        probe.ran = true;
        probe.ok = true;
        probe.finishedAtMs = System.currentTimeMillis() - 4 * 60_000L;
        probe.finishedAt = minutesAgo(4);
        probe.durationMs = 812L;
        probe.filesWritten = 8;
        probe.filesDeleted = 8;
        probe.intervalMinutes = properties.getWriteProbe().getIntervalMinutes();
        data.probe = probe;
        return data;
    }

    @Override
    public SystemData system() {
        SystemData data = new SystemData();
        data.generatedAt = now();
        data.mode = "mock";
        data.warnings = new ArrayList<String>();

        SystemData.SelfStatus self = new SystemData.SelfStatus();
        self.uptimeSeconds = java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
        self.javaVersion = "Java " + System.getProperty("java.version");
        // 累计运行演示形态（真实累加机制=live 写自身趋势库 monitor_runtime，mock 无库）：
        // 演示值上叠本进程 JVM，让"累计/本次"两层数字都活着；本次仍诚实来自本进程 JVM
        self.cumulativeUptimeSeconds = 96L * 86_400L + 14 * 3_600L + self.uptimeSeconds;
        self.cumulativeSince = java.time.LocalDate.now().minusDays(96).toString();
        data.self = self;

        // 主服务进程：演示"运行中"，数值小幅波动让页面有活感
        SystemData.ServiceProcess service = new SystemData.ServiceProcess();
        service.state = "running";
        service.pattern = properties.getService().getProcessPattern();
        service.pid = 23187;
        // 演示模式没有实际目标进程，绝不编造生产启动命令。
        service.uptimeSeconds = 41 * 86_400L + 7 * 3_600L;
        // 累计运行演示形态（真实机制=live 的 service_runtime 检查点跨服务重启累加，
        // mock 无库）：演示累计叠出"跨过多次重启"的量级，本次仍为当前这轮演示值
        service.cumulativeUptimeSeconds = 254L * 86_400L + 16 * 3_600L + service.uptimeSeconds;
        service.cumulativeSince = java.time.LocalDate.now().minusDays(295).toString();
        service.cpuPercent = 38.0 + jitter(18);
        service.rssGb = 3.4 + jitter(8) / 10.0;
        service.threads = 86;
        data.service = service;

        data.deps = new ArrayList<SystemData.DepStatus>();
        data.deps.add(dep("360_db 台账库", "up", "SELECT 1 · 4 ms"));
        data.deps.add(dep("sync_monitor 趋势库", "up", "SELECT 1 · 2 ms"));
        data.deps.add(dep("SeaweedFS 集群", "up", "Leader 192.0.2.34:9333 · 槽位 3696/9696 · DataNodes 18"));

        SystemData.HostMetrics host = new SystemData.HostMetrics();
        host.os = "Linux x86_64（演示主机）";
        host.cpuCores = 16;
        host.cpuPercent = 16.0 + jitter(12);
        host.load1 = round1(2.4 + jitter(20) / 10.0);
        host.load5 = round1(2.1 + jitter(10) / 10.0);
        host.load15 = 2.0;
        host.memTotalGb = 62.6;
        host.memUsedGb = round1(38.2 + jitter(30) / 10.0);
        host.memPercent = round1(host.memUsedGb / host.memTotalGb * 100);
        host.swapTotalGb = 4.0;
        host.swapUsedGb = 0.2;
        // mock 不读取本机 /proc，不能把固定演示值冒充主机真实开机时长。
        // live 模式才由 /proc/uptime 提供该字段；主服务进程时长见上面的 service 卡片。
        host.uptimeDays = null;
        host.diskReadMbPerSec = round1(18 + jitter(30));
        host.diskWriteMbPerSec = round1(42 + jitter(60));
        host.netRxMbPerSec = round1(9 + jitter(10));
        host.netTxMbPerSec = round1(6 + jitter(8));
        data.host = host;
        return data;
    }

    // ---------- throughput ----------

    /**
     * 确定性合成吞吐趋势（同一时刻任何一轮计算结果一致，与刷新时机无关）：
     * 昼夜形态——夜间 20:00–08:00 夜窗抽取高位、白天低位、19→20 时爬升、
     * 07→08 时回落——叠加时间哈希噪声；三档同一形态函数，缩放换档曲线连贯。
     */
    @Override
    public ThroughputData throughput() {
        ThroughputData data = new ThroughputData();
        data.generatedAt = now();
        Map<String, ThroughputData.Tier> tiers = new LinkedHashMap<String, ThroughputData.Tier>();
        tiers.put("raw", syntheticTier(24L * 3_600_000L, 10_000L, "24h"));
        tiers.put("minute", syntheticTier(14L * 86_400_000L, 60_000L, "14d"));
        tiers.put("hour", syntheticTier(180L * 86_400_000L, 3_600_000L, "180d"));
        data.tiers = tiers;
        return data;
    }

    private ThroughputData.Tier syntheticTier(long spanMs, long stepMs, String span) {
        ThroughputData.Tier tier = new ThroughputData.Tier();
        tier.span = span;
        long end = System.currentTimeMillis() / stepMs * stepMs;
        int count = (int) (spanMs / stepMs);
        List<double[]> points = new ArrayList<double[]>(count + 1);
        for (int i = count; i >= 0; i--) {
            long t = end - i * stepMs;
            points.add(new double[]{t, levelAt(t, 0), levelAt(t, 1), levelAt(t, 2), levelAt(t, 3)});
        }
        tier.points = points;
        return tier;
    }

    /** 形态函数（B/s）：axis 0=netRx 1=netTx 2=diskRead 3=diskWrite，夜窗与白天两级基线。
     *  包级可见：昼夜边界断言直接调它（ThroughputSampler.ratesBetween 同例） */
    static double levelAt(long t, int axis) {
        double localMs = t + TimeZone.getDefault().getOffset(t);
        // localMs 已带小时小数，不能再加分钟/秒折算项——加了会让 19:30 直达夜间平台
        double hour = localMs / 3_600_000L % 24;
        double night;
        if (hour >= 20.0 || hour < 7.0) {
            night = 1.0;
        } else if (hour >= 19.0) {
            night = hour - 19.0;
        } else if (hour < 8.0) {
            night = 8.0 - hour;
        } else {
            night = 0.0;
        }
        double[][] base = {
                {6.0 * 1_048_576, 3.2 * 1_048_576, 4.0 * 1_048_576, 16.0 * 1_048_576},
                // 夜窗高位：抽取下载（rx）+ FUSE 转发存储（tx/diskWrite）
                {115.0 * 1_048_576, 62.0 * 1_048_576, 38.0 * 1_048_576, 96.0 * 1_048_576},
        };
        double level = base[0][axis] + (base[1][axis] - base[0][axis]) * night;
        return level * (0.82 + 0.36 * hash01(t, axis));
    }

    /** 确定性伪噪声 [0,1)：纯时间+序列哈希，同参恒同值（mock 不播种随时钟漂移） */
    private static double hash01(long a, long b) {
        long x = a * 1_000_003L + (b + 1) * 0x9E3779B97F4A7C15L;
        x ^= x >>> 33;
        x *= 0xff51afd7ed558ccdL;
        x ^= x >>> 33;
        return (x & 0xFFFFFL) / 1_048_576.0;
    }

    private static SystemData.DepStatus dep(String name, String state, String detail) {
        SystemData.DepStatus d = new SystemData.DepStatus();
        d.name = name;
        d.state = state;
        d.detail = detail;
        return d;
    }

    /** 0 ~ range-1 的随机抖动（演示数据活感；不播种，允许刷新时波动） */
    private static int jitter(int range) {
        return new Random().nextInt(Math.max(1, range));
    }

    private static double round1(double v) { return Math.round(v * 10) / 10.0; }


    private interface CardMutator { void apply(OverviewData.HospitalCard card); }

    private void setCard(OverviewData data, String code, CardMutator mutator) {
        for (OverviewData.HospitalCard card : data.hospitals) {
            if (code.equals(card.code)) {
                mutator.apply(card);
                card.activity = StatusLights.activity(card.lastScanMinutesAgo);
                card.failure = StatusLights.failure(card.failedFiles);
                card.sync = StatusLights.sync(card.activity, card.failure);
            }
        }
    }

    private static OverviewData.AlertItem alert(String level, String text, String since) {
        OverviewData.AlertItem item = new OverviewData.AlertItem();
        item.level = level;
        item.text = text;
        item.since = since;
        return item;
    }

    /** 近 7 天逐小时积压：从 base*3 缓慢消化到 base，叠加噪声 */
    private List<long[]> spark(Random r, int base) {
        List<long[]> points = new ArrayList<long[]>(168);
        long step = 3600_000L;
        long start = (boot / step) * step - 167 * step;
        double level = base * 3.0;
        for (int i = 0; i < 168; i++) {
            level = level + (base - level) * 0.08 + (r.nextDouble() - 0.5) * base * 0.25;
            points.add(new long[]{start + i * step, Math.max(0, Math.round(level))});
        }
        return points;
    }

    private String displayName(MonitorProperties.Hospital h) {
        return h.getName() != null && !h.getName().isEmpty() ? h.getName() : h.getCode().toUpperCase();
    }

    private MonitorProperties.Hospital requireHospital(String code) {
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            if (h.getCode().equals(code)) { return h; }
        }
        throw new IllegalArgumentException("未配置的医院: " + code);
    }

    private String now() { return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()); }

    private String minutesAgo(int minutes) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(System.currentTimeMillis() - minutes * 60_000L));
    }

    private String dayOf(int offset) {
        return new SimpleDateFormat("MM-dd").format(new Date(System.currentTimeMillis() + offset * 86_400_000L));
    }
}
