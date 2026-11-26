package com.ykys.syncmonitor.collect;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.Mockito.*;

/**
 * 快照调度节奏（复审 20260917 R2 落地项）：首轮启动即预热、完成即发布；
 * 此后只在周期尾前预热窗口发起预热、发布整点统一换新；预热未完成不发布
 * （发布永不为采集等待）；预热异常照常发布（失败项保持上一轮）；预热任务
 * 提交被拒后可恢复。时钟与执行器注入，不真实等待。
 */
class SnapshotSchedulerTest {

    private static final long PERIOD_MS = 5 * 60_000L;
    private static final long WARM_LEAD_MS = 2 * 60_000L;

    private final LiveCollector collector = mock(LiveCollector.class);
    private final AtomicLong clock = new AtomicLong(100_000L);

    /** T0=100_000：首个发布整点 300_000，预热窗口 180_000 起 */
    private SnapshotScheduler scheduler(Executor executor) {
        return new SnapshotScheduler(collector, PERIOD_MS, executor, clock::get);
    }

    /** 可切换拒收的执行器：模拟线程池饱和/关闭时 execute 抛 RejectedExecutionException */
    private static final class FlippableExecutor implements Executor {
        volatile boolean reject;
        final List<Runnable> queued = new ArrayList<Runnable>();

        @Override
        public void execute(Runnable command) {
            if (reject) { throw new java.util.concurrent.RejectedExecutionException("test reject"); }
            queued.add(command);
            command.run();
        }
    }

    @Test
    void firstRoundWarmsImmediatelyAndPublishesOnCompletion() {
        SnapshotScheduler scheduler = scheduler(Runnable::run);
        scheduler.drive();
        verify(collector).warmSnapshot();
        verify(collector, never()).publishSnapshot();
        // 首轮发布不等整点：预热完成后的下一个心跳即发布
        scheduler.drive();
        verify(collector).publishSnapshot();
    }

    @Test
    void steadyStateWarmsOnlyInLeadWindowAndPublishesAtBoundary() {
        SnapshotScheduler scheduler = scheduler(Runnable::run);
        scheduler.drive();
        scheduler.drive();
        // 窗口开启前（180_000 之前）不重复预热
        clock.set(179_999);
        scheduler.drive();
        verify(collector, times(1)).warmSnapshot();
        // 窗口开启：发起本轮预热，但不到整点不发布；窗口内多次心跳也只预热一次
        clock.set(180_000);
        scheduler.drive();
        clock.set(185_000);
        scheduler.drive();
        verify(collector, times(2)).warmSnapshot();
        verify(collector, times(1)).publishSnapshot();
        clock.set(299_999);
        scheduler.drive();
        verify(collector, times(1)).publishSnapshot();
        clock.set(300_000);
        scheduler.drive();
        verify(collector, times(2)).publishSnapshot();
        Mockito.verifyNoMoreInteractions(collector);
    }

    @Test
    void slowWarmDelaysPublishUntilWarmCompletes() {
        List<Runnable> queued = new ArrayList<Runnable>();
        SnapshotScheduler scheduler = scheduler(queued::add);
        scheduler.drive();
        verify(collector, never()).warmSnapshot();
        // 已到发布时刻但预热仍在跑：不发布旧的半成品，也不提前发布
        clock.set(150_000);
        scheduler.drive();
        verify(collector, never()).publishSnapshot();
        queued.get(0).run();
        verify(collector).warmSnapshot();
        clock.set(155_000);
        scheduler.drive();
        verify(collector).publishSnapshot();
    }

    @Test
    void warmExceptionStillPublishesToKeepLastRoundForFailedItems() {
        doThrow(new IllegalStateException("db down"))
                .when(collector).warmSnapshot();
        SnapshotScheduler scheduler = scheduler(Runnable::run);
        scheduler.drive();
        scheduler.drive();
        // 预热整体异常不阻塞发布节奏（stageQuietly 已保证单项失败保持上一轮）
        verify(collector).publishSnapshot();
    }

    @Test
    void rejectedWarmSubmissionRecoversAtNextWarmWindow() {
        FlippableExecutor executor = new FlippableExecutor();
        executor.reject = true;
        SnapshotScheduler scheduler = scheduler(executor);
        scheduler.drive();
        scheduler.drive();
        verify(collector, never()).warmSnapshot();
        verify(collector, never()).publishSnapshot();
        // 提交失败不卡死：窗口开启后照常预热、整点发布
        executor.reject = false;
        clock.set(180_000);
        scheduler.drive();
        verify(collector).warmSnapshot();
        clock.set(300_000);
        scheduler.drive();
        verify(collector).publishSnapshot();
    }
}
