package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.config.MonitorProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.function.LongSupplier;

/**
 * 快照调度（仅 live）：页面数据全部由本调度器采集，请求只读现成快照——
 * 任何页面切换/筛选都不触发数据库查询。节奏 = 每个周期（snapshot-minutes，缺省 5 分钟，
 * 对齐墙钟整点）在周期尾前 {@link #WARM_LEAD_MS} 预热（写待发布槽，分钟级余量吸收
 * 慢查询与重试），发布整点统一换新；发布永不为采集等待——预热未完成就推迟到完成即发，
 * 失败项保持上一轮快照（页面 warnings 黄条自描述），下轮重试。
 *
 * <p>启动后立即补一轮（完成即发布，不等整点），覆盖"进程刚起就有人打开页面"；
 * 本调度器停摆时各缓存 TTL 到期自动回退为请求线程按需采集（LiveCollector 原有
 * 降级路径），页面不会死屏在过期数据上。mock 模式不装配（演示数据本就即时）。
 */
@Component
@ConditionalOnProperty(prefix = "sync-monitor", name = "mode", havingValue = "live")
public class SnapshotScheduler {

    private static final Logger log = LoggerFactory.getLogger(SnapshotScheduler.class);

    /** 预热提前量：发布整点前 2 分钟发起（周期更短时取一半，保证预热先于发布） */
    private static final long WARM_LEAD_MS = 2 * 60_000L;

    /** 调度心跳：只做时钟判断，不开采集 */
    private static final long TICK_MS = 5_000L;

    private static final long NO_PENDING = Long.MIN_VALUE;

    private final LiveCollector collector;
    private final long periodMs;
    private final long warmLeadMs;
    private final Executor warmExecutor;
    private final LongSupplier clock;

    /** 当前预热轮完成后的发布时刻（NO_PENDING = 空闲，等待下一轮预热窗口） */
    private long publishAtMs = NO_PENDING;
    private volatile boolean warmRunning = false;
    private boolean everWarmed = false;

    @Autowired
    public SnapshotScheduler(LiveCollector collector, MonitorProperties properties) {
        this(collector, properties.getSnapshotMinutes() * 60_000L,
                Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "snapshot-warm");
                    t.setDaemon(true);
                    return t;
                }), System::currentTimeMillis);
    }

    /** 测试注入时钟与执行器（同步执行器可让预热在 drive 内完成） */
    SnapshotScheduler(LiveCollector collector, long periodMs, Executor warmExecutor, LongSupplier clock) {
        this.collector = collector;
        this.periodMs = periodMs;
        this.warmLeadMs = Math.min(WARM_LEAD_MS, periodMs / 2);
        this.warmExecutor = warmExecutor;
        this.clock = clock;
    }

    @Scheduled(fixedDelay = TICK_MS, initialDelay = 3_000)
    public void drive() {
        long now = clock.getAsLong();
        if (publishAtMs == NO_PENDING) {
            long boundary = nextBoundary(now);
            boolean firstRound = !everWarmed;
            if (firstRound || now >= boundary - warmLeadMs) {
                everWarmed = true;
                // 首轮完成即发布（覆盖"刚启动就有人看页面"），此后严格按整点节奏
                publishAtMs = firstRound ? now : boundary;
                startWarm();
            }
            return;
        }
        if (!warmRunning && now >= publishAtMs) {
            collector.publishSnapshot();
            publishAtMs = NO_PENDING;
        }
    }

    private void startWarm() {
        warmRunning = true;
        try {
            warmExecutor.execute(() -> {
                try {
                    collector.warmSnapshot();
                } catch (RuntimeException e) {
                    log.warn("快照预热异常（已采集项照常发布，其余保持上一轮）: {}", e.getMessage());
                } finally {
                    warmRunning = false;
                }
            });
        } catch (RuntimeException e) {
            warmRunning = false;
            publishAtMs = NO_PENDING;
            log.warn("预热任务提交失败（下个心跳重试）: {}", e.getMessage());
        }
    }

    /** 下一个发布整点（对齐墙钟 periodMs 格点；now 恰在格点上也算下一格） */
    private long nextBoundary(long now) {
        return (now / periodMs + 1) * periodMs;
    }

    @PreDestroy
    public void shutdown() {
        if (warmExecutor instanceof ExecutorService) {
            ((ExecutorService) warmExecutor).shutdownNow();
        }
    }
}
