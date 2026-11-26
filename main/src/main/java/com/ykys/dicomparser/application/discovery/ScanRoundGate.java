package com.ykys.dicomparser.application.discovery;

import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * 扫描轮写围栏（外审复审 F3：布尔栅栏世代化）。AtomicBoolean 检查存在
 * 「检查后取消」竞态窗——scanTree 后的取消检查到 apply/markScanSuccess
 * 之间、劈分子目录列举中途取消落地时，旧轮线程仍会落账，且旧轮幸存
 * 写入可能与新轮写入交错（旧快照覆盖、fail_count 污染）。本类把
 * 「是否允许写入」与写入边界绑成原子互斥：
 * <ul>
 * <li>写入方 {@link #commitIfActive} 持读锁先核 active 再落库——读锁
 *     之间不互斥，多块提交仍并发；</li>
 * <li>取消方 {@link #invalidate} 持写锁置废——与一切在途提交互斥，
 *     要么写入在置废前完整落定（取消尚未生效，属旧轮在世时的合法写），
 *     要么后续写入看到已置废自行丢弃，不存在跨越取消边界的半途写入；</li>
 * <li>每轮一个实例（实例身份＝轮身份）：新轮新实例，旧轮幸存线程查旧
 *     实例必见置废，天然不会与新轮写入交错，无需跨轮代次号。</li>
 * </ul>
 * 串行路径单线程同步退出无迟到者，恒 active 零行为变化。旁判
 * {@link #isActive()} 是无锁快读（volatile），只用于「跳过起扫」等
 * 非写入决策——写入边界必须走 {@link #commitIfActive}，孤立双查不设防。
 */
final class ScanRoundGate {

    /** 置废标志：写入方在读锁内读写、取消方在写锁内写，volatile 供无锁旁判 */
    private volatile boolean active = true;

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    /** 无锁旁判（advisory）：取消可能随后落地，本判据不构成写保护 */
    boolean isActive() {
        return active;
    }

    /** 置废本轮（看门狗放行/中断/异常收场）：与一切在途提交互斥 */
    void invalidate() {
        lock.writeLock().lock();
        try {
            active = false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 栅栏内提交：active 时执行 {@code write} 并返回其结果；已置废不执行
     * 返回 null。write 内抛异常原样上抛（读锁由 finally 释放，不吞）。
     * 约定 write 返回非 null（调用方以 null 为「已置废未执行」判据）。
     */
    <T> T commitIfActive(Supplier<T> write) {
        lock.readLock().lock();
        try {
            return active ? write.get() : null;
        } finally {
            lock.readLock().unlock();
        }
    }
}
