package com.ykys.dicomparser.application.support;

import java.time.Duration;

/**
 * 下载 worker 停滞看门狗（挂死加固，2026-09 旧链 8 月事故教训）：
 * 挂死线程（写盘陷入 D 状态等内核级阻塞）永不返回 finally——失败、异常、
 * 领取未命中都会正常返回，唯有"持续零返回"是挂死特征。判据：在途&gt;0 且
 * 自上次任一 worker 返回（进程刚启动则以首轮分发为基准）起超过静默阈值。
 * 单次触发不刷屏，任一 worker 返回即复位。纯内存判定、nanoTime 时基；
 * 事件落库由调用方负责。正常负载下 worker 分钟级返回，阈值（默认对齐
 * claim-lease 30 分钟）不会被触及。
 */
public class DownloadStallWatchdog {

    /** 停滞事实快照（调用方据此落事件/日志） */
    public static final class StallFacts {

        private final long quietNanos;
        private final int inFlight;
        private final int poolCapacity;

        StallFacts(long quietNanos, int inFlight, int poolCapacity) {
            this.quietNanos = quietNanos;
            this.inFlight = inFlight;
            this.poolCapacity = poolCapacity;
        }

        public long quietNanos() {
            return quietNanos;
        }

        public int inFlight() {
            return inFlight;
        }

        public int poolCapacity() {
            return poolCapacity;
        }
    }

    private volatile long windowStartNanos;
    private volatile long lastReturnNanos;
    private volatile boolean announced;

    /** 每轮分发先记一次：进程启动后以首轮为静默窗口基准 */
    public void noteDispatchRound(long nowNanos) {
        if (windowStartNanos == 0L) {
            windowStartNanos = nowNanos;
        }
    }

    /** 任一 worker 返回（finally 触达=活着）：刷新基准并解除已公告状态 */
    public void noteWorkerReturn(long nowNanos) {
        lastReturnNanos = nowNanos;
        announced = false;
    }

    /**
     * 停滞判定：在途&gt;0 且静默超阈值才公告，每个停滞期只公告一次
     * （announced 在 noteWorkerReturn 复位）。
     *
     * @return 应公告的停滞事实；null=未停滞/已公告过/无在途
     */
    public StallFacts evaluate(long nowNanos, int inFlight, int poolCapacity, Duration quietThreshold) {
        if (inFlight <= 0 || announced) {
            return null;
        }
        long reference = lastReturnNanos != 0L ? lastReturnNanos : windowStartNanos;
        if (reference == 0L || nowNanos - reference < quietThreshold.toNanos()) {
            return null;
        }
        announced = true;
        return new StallFacts(nowNanos - reference, inFlight, poolCapacity);
    }

    /**
     * 纯查询（P0 修复，2026-09-09 guard 强占活锁）：在途&gt;0 且静默已超阈值
     * ——与 {@link #evaluate} 同判据但不置 announced、不受已公告影响。
     * 用途=防重位/院并发强占回收的门禁：只有零返回证据才允许把"持有超租约"
     * 解读为挂死；健康长任务（单检查传输超 claim-lease）不因占用时长被误判。
     */
    public boolean quietExceeded(long nowNanos, int inFlight, Duration quietThreshold) {
        if (inFlight <= 0) {
            return false;
        }
        long reference = lastReturnNanos != 0L ? lastReturnNanos : windowStartNanos;
        return reference != 0L && nowNanos - reference >= quietThreshold.toNanos();
    }
}
