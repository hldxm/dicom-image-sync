package com.ykys.syncmonitor.collect;

import org.springframework.stereotype.Component;

/**
 * 存储写入探针最新结果的持有器：WriteProbeService 探测线程写、采集线程读，
 * 单条 volatile 引用无锁共享。不落库——探针历史曲线随 R2 快照持久化一并考虑，
 * 先把"现在能不能写"这个信号点亮。
 */
@Component
public class WriteProbeStatus {

    /** 探测目录名（挂载点下）：对只读监控原则的唯一刻意例外边界——
     *  只允许写这个目录里本轮随机名原子新建的探针文件，随写随删，
     *  不覆盖既有目录项、不碰任何业务路径 */
    public static final String PROBE_DIR_NAME = ".sync-monitor-probe";

    /** 一轮探测的不可变结果；error 为空且写满删净即成功 */
    public static final class Result {
        public final long finishedAt;
        public final boolean ok;
        public final int filesWritten;
        public final int filesDeleted;
        public final long durationMs;
        public final String error;

        public Result(long finishedAt, boolean ok, int filesWritten, int filesDeleted,
                      long durationMs, String error) {
            this.finishedAt = finishedAt;
            this.ok = ok;
            this.filesWritten = filesWritten;
            this.filesDeleted = filesDeleted;
            this.durationMs = durationMs;
            this.error = error;
        }
    }

    /** 探测尚未能进行（目录建不起来等）时的失败结果 */
    static Result failure(long finishedAt, long durationMs, String error) {
        return new Result(finishedAt, false, 0, 0, durationMs, error);
    }

    private volatile Result last;
    /** 当前/最近一次已提交探测的开始时刻（ms）；0=没有在途或已出结果的探测。
     *  供告警侧在首轮卡死、永远没有完成结果时计算超时（审核 20260920 M3） */
    private volatile long attemptStartedAt = 0L;

    public Result last() { return last; }

    /** 提交一轮探测时标记开始时刻；传 0=清除（任务未上路/已结束） */
    void beginAttempt(long atMs) { this.attemptStartedAt = atMs; }

    long attemptStartedAt() { return attemptStartedAt; }

    public void record(Result result) {
        this.last = result;
        this.attemptStartedAt = 0L;
    }
}
