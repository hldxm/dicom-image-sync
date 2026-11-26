package com.ykys.dicomparser.application.discovery;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 扫描轮写围栏单测（复审 F3 世代化）：写入方持读锁核 active 再落库、取消方
 * 持写锁置废——互斥语义的两个面：①invalidate 与在途提交互斥（提交要么在
 * 置废前完整落定＝旧轮在世时的合法写，要么随后看到置废自行丢弃，不存在
 * 跨越取消边界的半途写入）；②提交内异常原样上抛且不取消轮（写库抖动≠轮
 * 作废，后续提交照常执行）。
 */
class ScanRoundGateTest {

    @Test
    void invalidateWaitsForInFlightCommitThenDropsLaterOnes() throws Exception {
        final ScanRoundGate gate = new ScanRoundGate();
        final CountDownLatch insideCommit = new CountDownLatch(1);
        final CountDownLatch releaseCommit = new CountDownLatch(1);
        final AtomicReference<String> committed = new AtomicReference<String>("unset");
        // 提交方与取消方各占独立单线程池：invalidate 一旦提交即处于执行态，
        // 未完成只能是阻塞在写锁上（证明互斥，而非排队未跑）
        final ExecutorService committer = Executors.newSingleThreadExecutor();
        final ExecutorService canceller = Executors.newSingleThreadExecutor();
        try {
            Future<String> commit = committer.submit(() -> gate.commitIfActive(() -> {
                insideCommit.countDown();
                try {
                    assertTrue(releaseCommit.await(5, TimeUnit.SECONDS), "测试驱动放行提交");
                } catch (InterruptedException e) {
                    throw new IllegalStateException("提交线程被中断", e);
                }
                committed.set("written"); // 落库动作：必须在置废前完整可见
                return "done";
            }));
            assertTrue(insideCommit.await(5, TimeUnit.SECONDS), "提交方应已持读锁进入栅栏");

            Future<?> invalidation = canceller.submit(gate::invalidate);
            Thread.sleep(200); // 给写锁抢跑的机会（若无互斥，置废早已落地）
            assertFalse(invalidation.isDone(),
                    "写锁必须等在途提交完整落定（读锁未退，置废不得越过）");
            assertTrue(gate.isActive(), "互斥期内轮仍在世：该提交属旧轮合法写");
            assertEquals("unset", committed.get(), "提交尚在栅栏内被测试按住");

            releaseCommit.countDown();
            assertEquals("done", commit.get(5, TimeUnit.SECONDS), "在途提交完整落定");
            invalidation.get(5, TimeUnit.SECONDS); // 提交退出读锁后置废随即完成
            assertFalse(gate.isActive(), "置废后轮已作废");
            assertNull(gate.commitIfActive(() -> "late"), "置废后的提交不执行、返回 null");
        } finally {
            committer.shutdownNow();
            canceller.shutdownNow();
        }
    }

    @Test
    void supplierExceptionPropagatesAndGateStaysUsable() {
        final ScanRoundGate gate = new ScanRoundGate();
        assertThrows(IllegalStateException.class,
                () -> gate.commitIfActive(() -> {
                    throw new IllegalStateException("db down");
                }), "write 内异常原样上抛（读锁由 finally 释放）");
        assertTrue(gate.isActive(), "写库抖动≠轮取消：栅栏不被业务异常置废");
        assertEquals("ok", gate.commitIfActive(() -> "ok"), "后续提交照常执行");
        gate.invalidate();
        assertFalse(gate.isActive());
    }
}
