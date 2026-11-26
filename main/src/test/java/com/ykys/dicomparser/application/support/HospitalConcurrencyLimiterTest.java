package com.ykys.dicomparser.application.support;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 每院限流（代码设计 6.7 / 18.3）：同院并发检查数受 Profile 上限约束，
 * 超限本轮放弃不排队；释放后可再领取；跨院隔离。
 */
class HospitalConcurrencyLimiterTest {

    private final HospitalConcurrencyLimiter limiter = new HospitalConcurrencyLimiter();

    @Test
    void limitTwoBlocksThirdUntilRelease() {
        HospitalConcurrencyLimiter.Lease first = limiter.tryAcquire("XXX2", 2).get();
        HospitalConcurrencyLimiter.Lease second = limiter.tryAcquire("XXX2", 2).get();
        assertFalse(limiter.tryAcquire("XXX2", 2).isPresent(), "同院第 3 个检查本轮放弃");
        first.close();
        HospitalConcurrencyLimiter.Lease third = limiter.tryAcquire("XXX2", 2).get();
        second.close();
        third.close();
        assertEquals(2, limiter.availablePermits("XXX2"));
    }

    @Test
    void hospitalsAreIsolated() {
        limiter.tryAcquire("XXX2", 1).get();
        assertFalse(limiter.tryAcquire("XXX2", 1).isPresent());
        assertTrue(limiter.tryAcquire("XXX1", 1).isPresent(), "不同医院互不影响");
    }

    @Test
    void zeroOrNegativeLimitTreatedAsOne() {
        assertTrue(limiter.tryAcquire("XXX9", 0).isPresent());
        assertFalse(limiter.tryAcquire("XXX9", 0).isPresent(), "上限 0 视为 1，宁慢不过载");
    }

    @Test
    void leaseIsIdempotentOnDoubleClose() {
        HospitalConcurrencyLimiter.Lease lease = limiter.tryAcquire("XXX3", 1).get();
        lease.close();
        lease.close(); // 使用方 finally 双重释放不得把许可吹大
        assertTrue(limiter.tryAcquire("XXX3", 1).isPresent());
        assertFalse(limiter.tryAcquire("XXX3", 1).isPresent());
    }

    @Test
    void leasedAcquireBlocksWhileAllActiveWithinLease() {
        limiter.tryAcquire("XXX2", 1, "t1", Duration.ofMinutes(30));
        assertFalse(limiter.tryAcquire("XXX2", 1, "t2", Duration.ofMinutes(30)).isPresent(),
                "活持有未超租约时不得回收（正常路径行为不变）");
    }

    @Test
    void expiredPermitIsReclaimedAndStaleCloseDoesNotOverrelease() throws Exception {
        HospitalConcurrencyLimiter.Lease hung =
                limiter.tryAcquire("XXX2", 1, "t1", Duration.ofMinutes(30)).get();
        Thread.sleep(60);
        // 回收判据=本次调用传入的租约：以短租约探测，60ms 持有 ≥ 30ms 即超时
        HospitalConcurrencyLimiter.Lease taken =
                limiter.tryAcquire("XXX2", 1, "t2", Duration.ofMillis(30)).get();
        hung.close(); // 挂死线程"苏醒"后补 close：许可已被回收，不得重复归还
        taken.close();
        assertEquals(1, limiter.availablePermits("XXX2"),
                "回收+补close 不得把许可吹大");
        assertTrue(limiter.tryAcquire("XXX2", 1, "t3", Duration.ofMinutes(30)).isPresent());
    }

    @Test
    void legacyAcquireIsNeverReclaimed() {
        limiter.tryAcquire("XXX2", 1); // 无租约重载：不登记属主、不参与回收
        assertFalse(limiter.tryAcquire("XXX2", 1, "t2", Duration.ofMinutes(30)).isPresent(),
                "无租约获取的许可不可回收（旧行为不变）");
    }
}
