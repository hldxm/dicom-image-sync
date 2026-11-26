package com.ykys.dicomparser.job;

import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 调度容量判断（代码设计 6.1）：调度器按线程池剩余容量决定本轮领取数量，
 * 容量不足时少取或停止提交，检查仍为 0，下轮继续——不静默丢任务。
 */
public final class ExecutorCapacityProbe {

    private ExecutorCapacityProbe() {
    }

    /**
     * 剩余可提交容量 = 队列剩余空间 + 未占用线程名额。
     * 有界队列打满且线程全忙时返回 0；非有界队列返回未占用线程名额（≥0）。
     */
    public static int remainingCapacity(ThreadPoolTaskExecutor executor) {
        ThreadPoolExecutor pool = executor.getThreadPoolExecutor();
        int queueRemaining = 0;
        if (pool.getQueue() instanceof BlockingQueue) {
            queueRemaining = ((BlockingQueue<?>) pool.getQueue()).remainingCapacity();
        }
        int idleThreads = Math.max(0, pool.getMaximumPoolSize() - pool.getActiveCount());
        return Math.max(0, queueRemaining + idleThreads);
    }
}
