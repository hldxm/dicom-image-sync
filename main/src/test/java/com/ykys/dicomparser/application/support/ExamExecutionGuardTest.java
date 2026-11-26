package com.ykys.dicomparser.application.support;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 16.1：同 key 只有一个线程成功进入；异常后可靠释放（最外层 finally）。
 */
class ExamExecutionGuardTest {

    private final ExamExecutionGuard guard = new ExamExecutionGuard();

    @Test
    void onlyOneThreadEntersSameKeyAndNamespacesAreIndependent() {
        assertTrue(guard.tryEnter(ExamExecutionGuard.Namespace.DOWNLOAD, "d1", 1));
        assertFalse(guard.tryEnter(ExamExecutionGuard.Namespace.DOWNLOAD, "d1", 1),
                "同命名空间同 key 只允许一个进入");
        assertTrue(guard.tryEnter(ExamExecutionGuard.Namespace.REGISTER, "d1", 1),
                "下载/注册命名空间互不干扰");
        assertFalse(guard.tryEnter(ExamExecutionGuard.Namespace.REGISTER, "d1", 1));
        assertTrue(guard.tryEnter(ExamExecutionGuard.Namespace.DOWNLOAD, "d2", 1), "不同域互不干扰");
    }

    @Test
    void exitAllowsReentry() {
        assertTrue(guard.tryEnter(ExamExecutionGuard.Namespace.DOWNLOAD, "d1", 1));
        guard.exit(ExamExecutionGuard.Namespace.DOWNLOAD, "d1", 1);
        assertTrue(guard.tryEnter(ExamExecutionGuard.Namespace.DOWNLOAD, "d1", 1),
                "释放后可重新进入");
    }

    @Test
    void concurrentRacesProduceExactlyOneWinner() throws Exception {
        for (int round = 0; round < 3; round++) {
            int threads = 16;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger winners = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (guard.tryEnter(ExamExecutionGuard.Namespace.DOWNLOAD, "race", 7)) {
                        winners.incrementAndGet();
                    }
                    return;
                });
            }
            ready.await();
            go.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(1, winners.get(), "并发竞争恰好一个赢家");
            guard.exit(ExamExecutionGuard.Namespace.DOWNLOAD, "race", 7);
        }
    }

    @Test
    void releaseInOuterFinallySurvivesTaskException() {
        try {
            assertTrue(guard.tryEnter(ExamExecutionGuard.Namespace.REGISTER, "d1", 9));
            throw new IllegalStateException("模拟任务异常");
        } catch (IllegalStateException e) {
            guard.exit(ExamExecutionGuard.Namespace.REGISTER, "d1", 9); // 最外层 finally 语义
        }
        assertFalse(guard.isRunning(ExamExecutionGuard.Namespace.REGISTER, "d1", 9),
                "异常后可靠释放");
        assertEquals(0, guard.runningCount());
    }

    @Test
    void leasedEntryOccupiesBeforeLeaseExpiry() {
        assertEquals(ExamExecutionGuard.EnterResult.ENTERED,
                guard.tryEnterLeased(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1", "t1",
                        Duration.ofMinutes(30)));
        assertEquals(ExamExecutionGuard.EnterResult.OCCUPIED,
                guard.tryEnterLeased(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1", "t2",
                        Duration.ofMinutes(30)),
                "活持有未超租约不得强占（正常路径行为不变）");
    }

    @Test
    void leasedEntryPreemptsAfterLeaseAndOldOwnerExitIsHarmless() throws Exception {
        guard.tryEnterLeased(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1", "t1",
                Duration.ofMinutes(30));
        Thread.sleep(60);
        // 强占判据=本次调用传入的租约：以短租约探测，60ms 持有 ≥ 30ms 即超时
        assertEquals(ExamExecutionGuard.EnterResult.PREEMPTED,
                guard.tryEnterLeased(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1", "t2",
                        Duration.ofMillis(30)),
                "持有超过租约视为挂死，允许接管");
        // 挂死线程"苏醒"后补 exit：旧令牌不得误删接管者条目
        guard.exit(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1", "t1");
        assertTrue(guard.isRunning(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1"));
        guard.exit(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1", "t2");
        assertFalse(guard.isRunning(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1"));
    }

    @Test
    void zeroLeasePreemptsImmediately() {
        guard.tryEnterLeased(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1", "t1",
                Duration.ofMinutes(30));
        assertEquals(ExamExecutionGuard.EnterResult.PREEMPTED,
                guard.tryEnterLeased(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1", "t2",
                        Duration.ZERO));
    }

    @Test
    void legacyEnterAndLeasedExitDoNotCross() {
        assertTrue(guard.tryEnter(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1"),
                "无租约重载进入");
        guard.exit(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1", "t9");
        assertTrue(guard.isRunning(ExamExecutionGuard.Namespace.DOWNLOAD, "d/1"),
                "令牌不匹配的释放不得清掉无租约条目");
    }
}
