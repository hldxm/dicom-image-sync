package com.ykys.dicomparser.job;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 调度容量判断（代码设计 6.1）：剩余容量 = 队列余量 + 空闲线程名额，
 * 提交占用递减，打满为 0——调度器据此本轮少取，不静默丢任务。
 */
class ExecutorCapacityProbeTest {

    private ThreadPoolTaskExecutor executor;
    private final CountDownLatch release = new CountDownLatch(1);

    private ThreadPoolTaskExecutor bounded(int core, int max, int queue) {
        ThreadPoolTaskExecutor e = new ThreadPoolTaskExecutor();
        e.setCorePoolSize(core);
        e.setMaxPoolSize(max);
        e.setQueueCapacity(queue);
        e.setThreadNamePrefix("cap-test-");
        e.initialize();
        return e;
    }

    @AfterEach
    void tearDown() throws Exception {
        release.countDown();
        if (executor != null) {
            executor.shutdown();
            executor.getThreadPoolExecutor().awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void freshExecutorReportsFullCapacity() {
        executor = bounded(1, 2, 3);
        assertEquals(5, ExecutorCapacityProbe.remainingCapacity(executor),
                "max(2) + queue(3) = 5");
    }

    @Test
    void submissionsConsumeCapacity() throws Exception {
        executor = bounded(1, 2, 3);
        submitBlockingTask();
        submitBlockingTask();
        Thread.sleep(200); // 等待任务占位稳定
        assertEquals(3, ExecutorCapacityProbe.remainingCapacity(executor),
                "2 个在途任务占用 2 个容量");
        submitBlockingTask();
        submitBlockingTask();
        submitBlockingTask();
        Thread.sleep(200);
        assertEquals(0, ExecutorCapacityProbe.remainingCapacity(executor),
                "打满后容量为 0，本轮应停止提交");
    }

    private void submitBlockingTask() {
        executor.submit(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
    }
}
