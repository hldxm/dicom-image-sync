package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.ThroughputData;
import com.ykys.syncmonitor.config.MonitorProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.sql.DataSource;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 吞吐趋势采样（仅 live，2026-09-22 夜窗抽取实验）：每 sample-seconds 读
 * /proc 累计计数器做差值，算整机四条速率序列——磁盘读、磁盘写（物理整盘扇区
 * 聚合 ×512B）、网络收、网络发（除 lo 外全部网卡）——写入 sync_monitor 自建
 * 趋势库：throughput_sample 10 秒原始（保留 raw-retention-days）+
 * throughput_minute 分钟 avg/max 桶（保留 minute-retention-days）。只写自建库，
 * 绝不读写 360/Oracle 业务库；/proc 只 open/read。
 *
 * <p>调度隔离（工程无调度线程池，全部 @Scheduled 共用一条默认线程）：① 10 秒
 * 采样循环 = 自管 daemon 线程（SnapshotScheduler.warmExecutor 先例）——绝不进
 * @Scheduled 方法体，否则 TrendSampler 整点 :08 追赶占用公共线程时采样出洞；
 * ② 分钟聚合/每日清理/缓存预热 = 30 秒轻量 tick 只做时钟判断，重活全部提交
 * 自有单线程执行器（WriteProbeService 同款纪律），忙碌标志防堆积。
 *
 * <p>刷新协议：三档载荷（raw 24h / minute 14d / hour 由 minute 表按小时聚合
 * 180d）每 refresh-ms 由服务端自身时钟算好发布进 {@link LiveCollector}，
 * API 处理器只读现成载荷——任何用户请求零查询零计算，缩放/平移/悬停零网络。
 */
@Component
@ConditionalOnProperty(prefix = "sync-monitor", name = "mode", havingValue = "live")
public class ThroughputSampler {

    private static final Logger log = LoggerFactory.getLogger(ThroughputSampler.class);

    /** 差值窗口下限：贴边界的过短窗口噪声大，不写行、基线不动等下一轮 */
    private static final double MIN_ELAPSED_SECONDS = 2.0;

    /** 维护 tick 周期：分钟聚合的检查粒度（聚合窗口按实际完结分钟推进，与 tick 无耦合） */
    private static final long TICK_MS = 30_000L;

    private static final String SAMPLE_INSERT =
            "INSERT INTO throughput_sample (ts, net_rx_bps, net_tx_bps, disk_read_bps, disk_write_bps) "
                    + "VALUES (?, ?, ?, ?, ?)";

    /** 分钟桶覆盖式 UPSERT：整分钟重算覆盖写，天然幂等（无加算字段，重跑不双计） */
    static final String MINUTE_UPSERT =
            "INSERT INTO throughput_minute (minute, net_rx_avg, net_rx_max, net_tx_avg, net_tx_max, "
                    + "disk_read_avg, disk_read_max, disk_write_avg, disk_write_max) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE net_rx_avg = VALUES(net_rx_avg), "
                    + "net_rx_max = VALUES(net_rx_max), net_tx_avg = VALUES(net_tx_avg), "
                    + "net_tx_max = VALUES(net_tx_max), disk_read_avg = VALUES(disk_read_avg), "
                    + "disk_read_max = VALUES(disk_read_max), disk_write_avg = VALUES(disk_write_avg), "
                    + "disk_write_max = VALUES(disk_write_max)";

    private static final String MINUTE_AGGREGATE =
            "SELECT FROM_UNIXTIME(FLOOR(UNIX_TIMESTAMP(ts) / 60) * 60) AS m, "
                    + "AVG(net_rx_bps), MAX(net_rx_bps), AVG(net_tx_bps), MAX(net_tx_bps), "
                    + "AVG(disk_read_bps), MAX(disk_read_bps), AVG(disk_write_bps), MAX(disk_write_bps) "
                    + "FROM throughput_sample WHERE ts >= ? AND ts < ? GROUP BY m ORDER BY m";

    private static final String RAW_QUERY =
            "SELECT ts, net_rx_bps, net_tx_bps, disk_read_bps, disk_write_bps "
                    + "FROM throughput_sample WHERE ts >= ? ORDER BY ts";

    private static final String MINUTE_QUERY =
            "SELECT minute, net_rx_avg, net_tx_avg, disk_read_avg, disk_write_avg "
                    + "FROM throughput_minute WHERE minute >= ? ORDER BY minute";

    private static final String HOUR_QUERY =
            "SELECT FROM_UNIXTIME(FLOOR(UNIX_TIMESTAMP(minute) / 3600) * 3600) AS h, "
                    + "AVG(net_rx_avg), AVG(net_tx_avg), AVG(disk_read_avg), AVG(disk_write_avg) "
                    + "FROM throughput_minute WHERE minute >= ? GROUP BY h ORDER BY h";

    /** 在途样本计数：insertSample 起跑（钟读之前）+1、finally 落定 -1（volatile）。
     *  聚合轮取查询快照的唯一闸门——非 0 即弃轮。起跑登记必须先于钟读：钟读可被
     *  调度挂起任意久，晚于钟读的登记会让"旧钟读样本"对快照时刻不可见（0→ts→0
     *  完整往返对值比较不可见，2026-09-23 外审 M2；此前水位线+轮末双读的终形） */
    private volatile int runningSamples = 0;

    private final LiveCollector collector;
    private final JdbcTemplate dbMon;
    private final MonitorProperties properties;
    private final ExecutorService housekeeping = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "throughput-house");
        t.setDaemon(true);
        return t;
    });
    /** 维护轮忙碌标志：单飞防堆积（DB 卡住时 tick 空转，不排队） */
    private final AtomicBoolean housekeepingBusy = new AtomicBoolean(false);

    private volatile boolean running = true;
    private Thread sampleThread;
    /** 已聚合到的分钟桶（epoch ms，对齐分钟）；MIN_VALUE = 尚未从库内加载 */
    private volatile long lastAggregatedMinuteMs = Long.MIN_VALUE;
    /** 上一轮预热完成时刻（epoch ms）；0 = 从未预热 */
    private volatile long lastWarmDoneMs = 0L;
    /** 上一轮清理所在的天（epoch day）；-1 = 尚未清理过 */
    private volatile long lastCleanupEpochDay = -1L;

    public ThroughputSampler(LiveCollector collector,
                             @Qualifier("dbMonitorDataSource") DataSource dsMon,
                             MonitorProperties properties) {
        this.collector = collector;
        this.dbMon = new JdbcTemplate(dsMon);
        // TrendSampler 先例：批量查询放宽预算（hour 档全量 GROUP BY）但不无限挂死
        this.dbMon.setQueryTimeout(600);
        this.properties = properties;
    }

    @PostConstruct
    public void start() {
        ensureTables();
        if (LinuxProc.supported()) {
            sampleThread = new Thread(this::runSampling, "throughput-sample");
            sampleThread.setDaemon(true);
            sampleThread.start();
        } else {
            // Windows 开发机等：探测不可用属环境形态，info 一条即可，不刷 warn
            log.info("当前系统不支持 /proc，吞吐采样空转（趋势卡显示库内既有历史或空态）");
        }
        // 启动立即预热一轮：进程刚起就有人打开页面也有现成载荷（空库则三档空态）
        submitHousekeeping(System.currentTimeMillis());
    }

    /** 建表（sync_monitor 自建库，随首启自动建；失败只告警不拒启，采样落库自然报错可见） */
    void ensureTables() {
        try {
            dbMon.execute("CREATE TABLE IF NOT EXISTS throughput_sample ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + "ts DATETIME NOT NULL,"
                    + "net_rx_bps DOUBLE NOT NULL,"
                    + "net_tx_bps DOUBLE NOT NULL,"
                    + "disk_read_bps DOUBLE NOT NULL,"
                    + "disk_write_bps DOUBLE NOT NULL,"
                    + "KEY idx_ts (ts)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            dbMon.execute("CREATE TABLE IF NOT EXISTS throughput_minute ("
                    + "minute DATETIME NOT NULL PRIMARY KEY,"
                    + "net_rx_avg DOUBLE NOT NULL, net_rx_max DOUBLE NOT NULL,"
                    + "net_tx_avg DOUBLE NOT NULL, net_tx_max DOUBLE NOT NULL,"
                    + "disk_read_avg DOUBLE NOT NULL, disk_read_max DOUBLE NOT NULL,"
                    + "disk_write_avg DOUBLE NOT NULL, disk_write_max DOUBLE NOT NULL"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        } catch (RuntimeException e) {
            log.warn("吞吐趋势建表失败（联调时检查 sync_monitor 库与账号权限）: {}", e.getMessage());
        }
    }

    // ---------- 采样循环（自管线程，绝不进 @Scheduled） ----------

    /**
     * 差值算四条速率（B/s）；elapsed<=0 或任一计数器变小（机器重启/回绕）返回
     * null——调用方丢该轮并重立基线，绝不产生虚假的零值或大尖峰。
     */
    static double[] ratesBetween(long[] netA, long[] diskA, long[] netB, long[] diskB,
                                 double elapsedSeconds) {
        if (netA == null || diskA == null || netB == null || diskB == null
                || elapsedSeconds <= 0) {
            return null;
        }
        if (netB[0] < netA[0] || netB[1] < netA[1]
                || diskB[0] < diskA[0] || diskB[1] < diskA[1]) {
            return null;
        }
        return new double[]{
                (netB[0] - netA[0]) / elapsedSeconds,
                (netB[1] - netA[1]) / elapsedSeconds,
                (diskB[0] - diskA[0]) * 512.0 / elapsedSeconds,
                (diskB[1] - diskA[1]) * 512.0 / elapsedSeconds,
        };
    }

    private void runSampling() {
        long periodMs = properties.getThroughput().getSampleSeconds() * 1000L;
        long[] netBase = null;
        long[] diskBase = null;
        long baseNanos = 0L;
        // 首轮（含重启后首轮）只立基线不写行；落库失败 warn 后继续下一轮
        while (running) {
            long nanos = System.nanoTime();
            long[] net = LinuxProc.netBytes(LinuxProc.read("/proc/net/dev"));
            long[] disk = LinuxProc.diskSectors(LinuxProc.read("/proc/diskstats"));
            double elapsed = netBase == null ? 0.0 : (nanos - baseNanos) / 1_000_000_000.0;
            if (net == null || disk == null) {
                // 瞬时读不到：丢轮保留基线，下轮差值窗口拉长仍准确（elapsed 实测）
            } else if (netBase == null || diskBase == null) {
                netBase = net;
                diskBase = disk;
                baseNanos = nanos;
            } else if (elapsed < MIN_ELAPSED_SECONDS) {
                // 启动贴边界等过短窗口：不写行，基线不动等下一轮
            } else {
                double[] rates = ratesBetween(netBase, diskBase, net, disk, elapsed);
                if (rates != null) {
                    insertSample(rates);
                }
                // rates == null（计数器变小）：丢轮；两种情形都推进基线到本轮读数
                netBase = net;
                diskBase = disk;
                baseNanos = nanos;
            }
            if (!sleepUntilNextBoundary(periodMs)) {
                return;
            }
        }
    }

    /** 落库失败告警限流（分钟粒度）：10 秒循环下 DB 断连/权限缺失不得刷屏整夜，恢复后下一次失败 1 分钟内仍可见 */
    private volatile long lastInsertWarnEpochMinute = Long.MIN_VALUE;

    private void insertSample(double[] rates) {
        // 起跑登记先于钟读（volatile +1）：聚合轮只在 runningSamples==0 的时刻取
        // 查询快照——此前起跑的样本要么已落定（行提交完毕、快照可见），要么轮次
        // 弃权重试；此后起跑的样本钟读不晚于该时刻，分钟进不了本轮封桶窗。写库抛
        // 异常=按「样本丢弃」语义（既有分钟级限流告警），异常但实际已提交的行会
        // 被下一轮照常聚合（覆盖式 UPSERT，无遗漏）
        runningSamples++;
        long ts = System.currentTimeMillis();
        try {
            dbMon.update(SAMPLE_INSERT, new Timestamp(ts), rates[0], rates[1], rates[2], rates[3]);
        } catch (RuntimeException e) {
            long minute = System.currentTimeMillis() / 60_000L;
            if (minute != lastInsertWarnEpochMinute) {
                lastInsertWarnEpochMinute = minute;
                log.warn("吞吐采样落库失败（分钟级限流）: {}", e.getMessage());
            }
        } finally {
            runningSamples--;
        }
    }

    /** 睡到下一个墙钟 periodMs 格点（10 秒边界对齐）；被中断返回 false 结束线程 */
    private boolean sleepUntilNextBoundary(long periodMs) {
        long next = (System.currentTimeMillis() / periodMs + 1) * periodMs;
        long sleep = next - System.currentTimeMillis();
        if (sleep > 0) {
            try {
                Thread.sleep(sleep);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return running;
    }

    // ---------- 维护 tick（轻量：只做时钟判断，重活全在自有执行器） ----------

    @Scheduled(fixedDelay = TICK_MS, initialDelay = 60_000L)
    public void housekeepingTick() {
        long now = System.currentTimeMillis();
        long completedMinute = now / 60_000L * 60_000L - 60_000L;
        boolean minutesDue = lastAggregatedMinuteMs < completedMinute;
        boolean cleanupDue = now / 86_400_000L != lastCleanupEpochDay;
        boolean warmDue = now - lastWarmDoneMs >= properties.getThroughput().getRefreshMs();
        if (minutesDue || cleanupDue || warmDue) {
            submitHousekeeping(now);
        }
    }

    private void submitHousekeeping(long nowMs) {
        if (!housekeepingBusy.compareAndSet(false, true)) {
            return;
        }
        try {
            housekeeping.execute(() -> {
                try {
                    housekeepingRound(nowMs);
                } catch (RuntimeException e) {
                    log.warn("吞吐趋势维护轮失败: {}", e.getMessage());
                } finally {
                    housekeepingBusy.set(false);
                }
            });
        } catch (RuntimeException e) {
            housekeepingBusy.set(false);
            log.warn("吞吐趋势维护任务提交失败: {}", e.getMessage());
        }
    }

    private void housekeepingRound(long nowMs) {
        try {
            aggregateDueMinutes(nowMs);
        } catch (RuntimeException e) {
            log.warn("吞吐分钟聚合失败: {}", e.getMessage());
        }
        try {
            cleanupIfDue(nowMs);
        } catch (RuntimeException e) {
            log.warn("吞吐趋势清理失败: {}", e.getMessage());
        }
        if (nowMs - lastWarmDoneMs >= properties.getThroughput().getRefreshMs()) {
            warmTiers(nowMs);
        }
    }

    /**
     * 分钟桶聚合：把 (lastAggregatedMinute, 当前已完结分钟] 窗口内的原始行
     * GROUP BY 分钟桶（avg+max）覆盖式 UPSERT。启动时从库内 MAX(minute) 续链，
     * 停摆缺口内的原始行一并补算（覆盖写天然幂等）；无样本的分钟不成桶（无数据
     * 不伪造零）。
     */
    void aggregateDueMinutes(long nowMs) {
        long completedMinute = nowMs / 60_000L * 60_000L - 60_000L;
        long from = lastAggregatedMinuteMs;
        if (from == Long.MIN_VALUE) {
            Timestamp max = dbMon.queryForObject(
                    "SELECT MAX(minute) FROM throughput_minute", Timestamp.class);
            from = max != null ? max.getTime() : 0L;
        }
        if (from >= completedMinute) {
            lastAggregatedMinuteMs = completedMinute;
            return;
        }
        // 在途样本闸门（快照时刻判定）：钟读可被调度挂起任意久，在途样本的行
        // 时间戳无从判断是否落进封桶窗——弃轮不查不写，30 秒后按未动书签重试。
        // 闸门即全部校验：此前起跑的样本都已落定、行提交先于清零（finally），
        // 快照必然看见；此后起跑的样本钟读不早于闸门时刻（起跑登记先于钟读），
        // 分钟进不了已封窗（System.currentTimeMillis 单调性假设，与分钟分桶
        // 同基）。弃轮不改书签，下轮覆盖同一窗口，幂等无损
        if (runningSamples != 0) {
            return;
        }
        // 上一桶 M0 覆盖 ts ∈ [M0, M0+60s)，本窗从 M0+60s 起到完结分钟右开边界。
        // 先收集再写：不在查询迭代中再取连接（monitor 库池仅 2 连接，防自占双连）
        Timestamp fromTs = new Timestamp(from + 60_000L);
        Timestamp toTs = new Timestamp(completedMinute + 60_000L);
        final List<Object[]> buckets = new ArrayList<Object[]>();
        dbMon.query(MINUTE_AGGREGATE, rs -> {
            buckets.add(new Object[]{
                    new Timestamp(rs.getTimestamp(1).getTime()), rs.getDouble(2), rs.getDouble(3),
                    rs.getDouble(4), rs.getDouble(5), rs.getDouble(6), rs.getDouble(7),
                    rs.getDouble(8), rs.getDouble(9)});
        }, fromTs, toTs);
        for (Object[] bucket : buckets) {
            dbMon.update(MINUTE_UPSERT, bucket);
        }
        lastAggregatedMinuteMs = completedMinute;
    }

    /** 滚动清理删除批大小：正常运行每天只删一天样本（原始 ~8600 行），但停摆数周
     *  后重启首清会一把删几十万行、长时间占锁占连接——分批循环删空为止 */
    static final int DELETE_BATCH = 50_000;

    /** 每日一次滚动清理（首启即清一轮）：原始表与分钟表各按保留天数删过期行 */
    void cleanupIfDue(long nowMs) {
        long epochDay = nowMs / 86_400_000L;
        if (epochDay == lastCleanupEpochDay) {
            return;
        }
        MonitorProperties.Throughput cfg = properties.getThroughput();
        deleteInBatches("DELETE FROM throughput_sample WHERE ts < ? LIMIT " + DELETE_BATCH,
                new Timestamp(nowMs - cfg.getRawRetentionDays() * 86_400_000L));
        deleteInBatches("DELETE FROM throughput_minute WHERE minute < ? LIMIT " + DELETE_BATCH,
                new Timestamp(nowMs - cfg.getMinuteRetentionDays() * 86_400_000L));
        lastCleanupEpochDay = epochDay;
    }

    /** 分批删除直到删空（affected < 批大小即止；截止线固定、过期行只减不增，必然收敛）；
     *  异常向上抛由维护轮统一告警，epochDay 未推进、下个 tick 重试 */
    private void deleteInBatches(String sql, Timestamp cutoff) {
        while (true) {
            if (dbMon.update(sql, cutoff) < DELETE_BATCH) {
                return;
            }
        }
    }

    // ---------- 三档载荷预热（服务端时钟驱动，页面只读缓存） ----------

    void warmTiers(long nowMs) {
        try {
            ThroughputData data = new ThroughputData();
            data.generatedAt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(nowMs));
            Map<String, ThroughputData.Tier> tiers = new LinkedHashMap<String, ThroughputData.Tier>();
            tiers.put("raw", tier(RAW_QUERY, nowMs - 24L * 3_600_000L, "24h"));
            tiers.put("minute", tier(MINUTE_QUERY, nowMs - 14L * 86_400_000L, "14d"));
            tiers.put("hour", tier(HOUR_QUERY, nowMs - 180L * 86_400_000L, "180d"));
            data.tiers = tiers;
            collector.publishThroughput(data);
        } catch (RuntimeException e) {
            log.warn("吞吐趋势预热失败（保持上一轮）: {}", e.getMessage());
        } finally {
            lastWarmDoneMs = System.currentTimeMillis();
        }
    }

    private ThroughputData.Tier tier(String sql, long sinceMs, String span) {
        ThroughputData.Tier tier = new ThroughputData.Tier();
        tier.span = span;
        List<double[]> points = new ArrayList<double[]>();
        dbMon.query(sql, rs -> {
            points.add(new double[]{
                    rs.getTimestamp(1).getTime(), rs.getDouble(2), rs.getDouble(3),
                    rs.getDouble(4), rs.getDouble(5)});
        }, new Timestamp(sinceMs));
        tier.points = points;
        return tier;
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (sampleThread != null) {
            sampleThread.interrupt();
        }
        housekeeping.shutdownNow();
    }
}
