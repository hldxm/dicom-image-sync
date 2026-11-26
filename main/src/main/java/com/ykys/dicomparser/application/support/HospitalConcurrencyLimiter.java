package com.ykys.dicomparser.application.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * 每院并发检查数限流（代码设计 6.7 / 18.3：每院限流控制重复传输压力）。
 * 上限来自医院 Profile 的 max-concurrent-exams；同一医院超限时本轮跳过领取，
 * 不排队、不阻塞调度线程。获取到的租约必须在使用方 finally 中释放。
 * 信号量按医院代码在首次领取时创建；一期上限在进程生命周期内固定，
 * 配置调整需重启生效（与观察/退避登记同为进程内执行态的明确限制）。
 *
 * <p>key 命名空间（2026-09-18 复审 F1）：本类是下载/注册共享单例，且信号量
 * 首建定容量（computeIfAbsent，后到上限不更新既有桶）——两个角色必须用可
 * 区分的 key 隔离：下载按通道码裸 key（容量=max-concurrent-exams 逐院配置），
 * 注册恒 "register:"+canonical 医院码（容量=registration-per-hospital-concurrency
 * 缺省 1，RegistrationDispatcher 拼前缀）。共用裸 key 时先到的角色固定容量、
 * 后到的被污染：下载先到会把同院注册并发钉在下载容量上（同 Study 查后插双写
 * Oracle 风险），注册先到会把下载压到 1。
 *
 * <p>租约回收（挂死加固，2026-09 旧链 8 月事故教训）：带属主+租约重载下，
 * 挂死线程（永不返回 finally）占住的许可在持有超过租约时长（对齐
 * sync.retry.claim-lease）后可被回收再发放——否则一个院的名额可被挂死
 * 线程逐个耗尽。正确性：回收与旧属主补close 经属主登记原子竞争，唯一赢家
 * 归还许可，不会超额；被回收的超长任务若仍在跑，并发短暂超限，DB 侧由
 * 令牌 fencing 收口（与跨 JVM 接管同一口径）。租约与 ExamExecutionGuard
 * 同口径：仅在看门狗零返回证据下传入（guard-preempt-quiet），否则传 null
 * =永不回收（健康长任务不因占用时长被误判）。无租约重载行为不变。
 */
@Component
public class HospitalConcurrencyLimiter {

    private static final Logger log = LoggerFactory.getLogger(HospitalConcurrencyLimiter.class);

    private final Map<String, Semaphore> limiters = new ConcurrentHashMap<>();

    /** 每院在持属主登记（属主令牌 -> 获取时刻 nanoTime）：租约回收的数据源 */
    private final Map<String, ConcurrentHashMap<String, Long>> holderRegistry =
            new ConcurrentHashMap<>();

    /**
     * @param maxConcurrentExams 医院 Profile 上限；<=0 视为 1（宁慢不过载）
     * @return 租约；医院并发已满时返回 empty，调用方本轮放弃该医院
     */
    public Optional<Lease> tryAcquire(String hospitalCode, int maxConcurrentExams) {
        int permits = Math.max(1, maxConcurrentExams);
        Semaphore semaphore = limiters.computeIfAbsent(hospitalCode, k -> new Semaphore(permits, true));
        if (!semaphore.tryAcquire()) {
            return Optional.empty();
        }
        return Optional.of(new OneShotLease(semaphore));
    }

    /**
     * 带属主+租约获取（挂死加固）：满额时先回收持有超过租约时长的许可再试；
     * 全部为活持有时返回 empty（同无租约口径）。
     */
    public Optional<Lease> tryAcquire(String hospitalCode, int maxConcurrentExams,
                                      String ownerToken, Duration lease) {
        int permits = Math.max(1, maxConcurrentExams);
        Semaphore semaphore = limiters.computeIfAbsent(hospitalCode, k -> new Semaphore(permits, true));
        ConcurrentHashMap<String, Long> holders =
                holderRegistry.computeIfAbsent(hospitalCode, k -> new ConcurrentHashMap<>());
        long leaseNanos = lease == null ? Long.MAX_VALUE : lease.toNanos();
        while (!semaphore.tryAcquire()) {
            if (!reclaimOneExpired(holders, leaseNanos, semaphore, hospitalCode)) {
                return Optional.empty();
            }
        }
        holders.put(ownerToken, System.nanoTime());
        return Optional.of(new TrackedLease(semaphore, holders, ownerToken));
    }

    /** 回收一个超租约许可：属主登记原子移除的唯一赢家归还信号量（旧属主补 close 变 no-op） */
    private boolean reclaimOneExpired(ConcurrentHashMap<String, Long> holders, long leaseNanos,
                                      Semaphore semaphore, String hospitalCode) {
        long now = System.nanoTime();
        for (Map.Entry<String, Long> held : holders.entrySet()) {
            if (now - held.getValue() < leaseNanos) {
                continue;
            }
            if (holders.remove(held.getKey()) != null) {
                semaphore.release();
                log.warn("医院并发许可按租约回收（原持有者疑似挂死）: {} token={}",
                        hospitalCode, held.getKey());
                return true;
            }
        }
        return false;
    }

    /** 一次性租约：重复 close 不放大许可（使用方 finally 双重释放防御） */
    private static final class OneShotLease implements Lease {

        private final Semaphore semaphore;
        private final java.util.concurrent.atomic.AtomicInteger state = new java.util.concurrent.atomic.AtomicInteger(0);

        OneShotLease(Semaphore semaphore) {
            this.semaphore = semaphore;
        }

        @Override
        public void close() {
            if (state.compareAndSet(0, 1)) {
                semaphore.release();
            }
        }
    }

    /** 带属主登记的一次性租约：close 先摘属主登记再归还——许可已被回收则不重复归还 */
    private static final class TrackedLease implements Lease {

        private final Semaphore semaphore;
        private final ConcurrentHashMap<String, Long> holders;
        private final String ownerToken;
        private final java.util.concurrent.atomic.AtomicInteger state =
                new java.util.concurrent.atomic.AtomicInteger(0);

        TrackedLease(Semaphore semaphore, ConcurrentHashMap<String, Long> holders, String ownerToken) {
            this.semaphore = semaphore;
            this.holders = holders;
            this.ownerToken = ownerToken;
        }

        @Override
        public void close() {
            if (state.compareAndSet(0, 1)) {
                if (holders.remove(ownerToken) != null) {
                    semaphore.release();
                }
            }
        }
    }

    public int availablePermits(String hospitalCode) {
        Semaphore semaphore = limiters.get(hospitalCode);
        return semaphore == null ? 0 : semaphore.availablePermits();
    }

    public interface Lease extends AutoCloseable {
        @Override
        void close();
    }
}
