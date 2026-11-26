package com.ykys.dicomparser.application.support;

import org.junit.jupiter.api.Test;

import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 进程内最终路径互斥（代码设计 6.7.2）：全序加锁防死锁、互斥、重复 close 防御、
 *  等待超时整批退避（P2-3） */
class FinalPathGuardTest {

    @Test
    void samePathIsMutuallyExclusiveAcrossThreads() throws Exception {
        FinalPathGuard guard = new FinalPathGuard();
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger inCritical = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    try (FinalPathGuard.Lease lease = guard.acquireAll(
                            Arrays.asList(Paths.get("/data/final/a.dcm")),
                            Duration.ofSeconds(5))) {
                        int now = inCritical.incrementAndGet();
                        maxConcurrent.accumulateAndGet(now, Math::max);
                        Thread.sleep(20);
                        inCritical.decrementAndGet();
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await();
        assertEquals(0, inCritical.get());
        assertEquals(1, maxConcurrent.get());
    }

    @Test
    void overlappingSetsDoNotDeadlock() throws Exception {
        FinalPathGuard guard = new FinalPathGuard();
        // 两个线程申请相同路径集的不同顺序（guard 内部按全序排列）
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            final int id = t;
            threads.add(new Thread(() -> {
                List<java.nio.file.Path> paths = id % 2 == 0
                        ? Arrays.asList(Paths.get("/a"), Paths.get("/b"), Paths.get("/c"))
                        : Arrays.asList(Paths.get("/c"), Paths.get("/b"), Paths.get("/a"));
                try (FinalPathGuard.Lease lease = guard.acquireAll(paths, Duration.ofSeconds(5))) {
                    try {
                        Thread.sleep(30);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }));
        }
        for (Thread thread : threads) {
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join(5000);
            assertTrue(!thread.isAlive(), "交叉持锁发生死锁");
        }
    }

    @Test
    void doubleCloseDoesNotOverRelease() {
        FinalPathGuard guard = new FinalPathGuard();
        FinalPathGuard.Lease lease = guard.acquireAll(Arrays.asList(Paths.get("/x")),
                Duration.ofSeconds(5));
        lease.close();
        lease.close(); // 防御：不放大
        assertEquals(0, guard.trackedPathCount());
        // 释放后可重新获取
        FinalPathGuard.Lease second = guard.acquireAll(Arrays.asList(Paths.get("/x")),
                Duration.ofSeconds(5));
        second.close();
    }

    @Test
    void queuedWaiterInheritsMutexAfterHolderReleases() throws Exception {
        // 20260924 外审 R-1：A 释放租约时 B 已排队等待同一路径——B 醒来持
        // 旧锁对象进入临界区，锁表条目不得先行回收，否则 C 对同路径新建
        // 锁并行进入（同路径双锁、复用认领与残骸吸收互斥失效）。修复=
        // 持锁意向引用计数：最后一个意向退出才回收表项
        FinalPathGuard guard = new FinalPathGuard();
        java.nio.file.Path path = Paths.get("/data/final/handoff.dcm");
        CountDownLatch aHolding = new CountDownLatch(1);
        CountDownLatch aRelease = new CountDownLatch(1);
        CountDownLatch bInCritical = new CountDownLatch(1);
        CountDownLatch bRelease = new CountDownLatch(1);
        Thread a = new Thread(() -> {
            try (FinalPathGuard.Lease ignored = guard.acquireAll(
                    Arrays.asList(path), Duration.ofSeconds(10))) {
                aHolding.countDown();
                aRelease.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        a.start();
        assertTrue(aHolding.await(5, TimeUnit.SECONDS), "A 未持锁");

        Thread b = new Thread(() -> {
            try (FinalPathGuard.Lease ignored = guard.acquireAll(
                    Arrays.asList(path), Duration.ofSeconds(10))) {
                bInCritical.countDown(); // B 已持锁入临界区，等待放行后自关租约
                bRelease.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        b.start();
        awaitThreadState(b, Thread.State.TIMED_WAITING); // B 已取锁对象在 tryLock 排队
        aRelease.countDown();
        a.join(5000);
        assertTrue(!a.isAlive());
        assertTrue(bInCritical.await(5, TimeUnit.SECONDS), "B 未继承锁进入临界区");

        // C 对同路径申请：必须与 B 互斥——双锁缺陷形态下 C 会立即成功
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> guard.acquireAll(Arrays.asList(path), Duration.ofMillis(150)),
                "A→B 交接后 C 不得与 B 并行持锁（同路径双锁）");
        assertTrue(thrown.getMessage().contains("超时"), "异常带超时上下文: " + thrown.getMessage());

        bRelease.countDown();
        b.join(5000);
        assertTrue(!b.isAlive());
        assertEquals(0, guard.trackedPathCount(), "全部意向退出后锁表清空不泄漏");
    }

    private static void awaitThreadState(Thread thread, Thread.State state)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (thread.getState() != state && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
    }

    @Test
    void acquireTimeoutThrowsAndReleasesHeldPrefix() throws Exception {
        // P2-3：持锁方不释放时，等待超时必须抛出（不无限等待），且本线程
        // 已获取的前缀路径随异常逆序释放——否则泄漏的持有会拖挂后续发布
        FinalPathGuard guard = new FinalPathGuard();
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try (FinalPathGuard.Lease ignored = guard.acquireAll(
                    Arrays.asList(Paths.get("/data/final/z-held.dcm")),
                    Duration.ofSeconds(10))) {
                holding.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        holder.start();
        assertTrue(holding.await(5, TimeUnit.SECONDS), "持有者未就绪");

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> guard.acquireAll(Arrays.asList(
                        Paths.get("/data/final/a-free.dcm"),
                        Paths.get("/data/final/z-held.dcm")),
                        Duration.ofMillis(100)),
                "持锁方不释放：等待超时必须抛出而非无限等待");
        assertTrue(thrown.getMessage().contains("超时"), "异常带超时上下文: " + thrown.getMessage());

        // 已持有的 a-free 前缀必须随异常释放：主线程立刻可重取
        try (FinalPathGuard.Lease recheck = guard.acquireAll(
                Arrays.asList(Paths.get("/data/final/a-free.dcm")),
                Duration.ofMillis(200))) {
            // 取到即证明前缀已释放
        }
        release.countDown();
        holder.join(5000);
        assertTrue(!holder.isAlive());
    }
}
