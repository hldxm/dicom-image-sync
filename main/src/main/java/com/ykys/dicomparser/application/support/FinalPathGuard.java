package com.ykys.dicomparser.application.support;

import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 进程内最终路径互斥（代码设计 6.7.2）：同一最终路径在发布期间只允许一个
 * 任务持有。acquireAll 按路径全序加锁——两个任务申请重叠路径集也不会
 * 交叉持锁，杜绝死锁。锁表条目按持锁意向引用计数管理：等待者取得锁对象
 * 即计入，最后一个意向退出才回收表项——杜绝「前持有者 unlock 即删表项、
 * 等待者持旧锁入临界区、第三者新建锁」的同路径双锁（20260924 外审 R-1，
 * 复用认领与残骸吸收的互斥前提）。只解决本进程竞态；跨进程由部署保证
 * 单写者（与 ExamExecutionGuard 同口径）。
 * 单路径 tryLock 受超时约束（timeout 参数）：持锁方发布通常毫秒级，等待
 * 超时=持锁线程疑似停滞，抛 IllegalStateException 整批退避——无限 lock()
 * 会把等待方也拖挂（与挂死线程无关的正常线程被无限串行化）。
 */
@Component
public class FinalPathGuard {

    private final ConcurrentHashMap<Path, LockEntry> locks = new ConcurrentHashMap<>();

    /** 锁对象+持锁意向计数：意向的登记与退出都在 compute 原子段内与
     *  表项增删绑定，归零判定与移除同段完成——计数永不与表项失序 */
    private static final class LockEntry {
        final ReentrantLock lock = new ReentrantLock();
        private final AtomicInteger intents = new AtomicInteger();

        void acquireIntent() {
            intents.incrementAndGet();
        }

        /** @return true=本意向是最后一个，表项随本次退出一并移除 */
        boolean releaseIntent() {
            return intents.decrementAndGet() == 0;
        }
    }

    /** 一次性多路径租约：close 按加锁逆序释放，重复 close 不放大。
     *  timeout=单路径 tryLock 等待上限，超时抛 IllegalStateException、
     *  已持有部分逆序释放（整批退避让路） */
    public Lease acquireAll(Iterable<Path> paths, Duration timeout) {
        // 先按全序排列再去重加锁（TreeMap 键序即全局加锁顺序）
        TreeMap<Path, LockEntry> ordered = new TreeMap<>();
        for (Path path : paths) {
            if (path != null) {
                ordered.put(path.toAbsolutePath().normalize(), null);
            }
        }
        List<Path> heldPaths = new ArrayList<>(ordered.size());
        List<LockEntry> held = new ArrayList<>(ordered.size());
        try {
            for (Path path : ordered.keySet()) {
                LockEntry entry = locks.compute(path, (k, existing) -> {
                    if (existing == null) {
                        existing = new LockEntry();
                    }
                    existing.acquireIntent();
                    return existing;
                });
                boolean acquired;
                try {
                    acquired = entry.lock.tryLock(
                            timeout.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    releaseIntent(path, entry);
                    throw new IllegalStateException("最终路径加锁被中断: " + path, e);
                }
                if (!acquired) {
                    releaseIntent(path, entry);
                    throw new IllegalStateException("最终路径锁等待超时: " + path
                            + " timeout=" + timeout);
                }
                held.add(entry);
                heldPaths.add(path);
            }
        } catch (RuntimeException e) {
            releaseReverse(held, heldPaths);
            throw e;
        }
        return new MultiLease(held, heldPaths);
    }

    private void releaseReverse(List<LockEntry> held, List<Path> heldPaths) {
        for (int i = held.size() - 1; i >= 0; i--) {
            held.get(i).lock.unlock();
            releaseIntent(heldPaths.get(i), held.get(i));
        }
    }

    /** 退出一个持锁意向：归零时在 compute 原子段内移除表项——与登记同
     *  段互斥，杜绝「判定归零后、移除前被新意向重新登记」的交错复发 */
    private void releaseIntent(Path path, LockEntry entry) {
        locks.compute(path, (k, existing) -> {
            if (existing != entry) {
                return existing; // 表项已被替换，与本次退出无关
            }
            return entry.releaseIntent() ? null : existing;
        });
    }

    public int trackedPathCount() {
        return locks.size();
    }

    private final class MultiLease implements Lease {

        private final List<LockEntry> held;
        private final List<Path> heldPaths;
        private volatile boolean closed;

        MultiLease(List<LockEntry> held, List<Path> heldPaths) {
            this.held = held;
            this.heldPaths = heldPaths;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            releaseReverse(held, heldPaths);
        }
    }

    public interface Lease extends AutoCloseable {
        @Override
        void close();
    }
}
