package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.domain.model.NightWindow;
import com.ykys.dicomparser.domain.model.ThrottleThroughput;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 令牌桶补账数学（固定时钟注入，不真睡）：冷启动容量=1 秒速率、
 * 短给、闲置钳制、懒切换档位、清零取数；另有一条真时钟小步验证
 * acquire 的锁外睡眠节流（~500ms）。
 */
class ThrottleBucketTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final NightWindow WINDOW = NightWindow.parse("20:00-07:00");

    /** 2026-09-23 12:00 CST（白天档） */
    private static final long DAY_MILLIS = java.time.ZonedDateTime
            .of(2026, 9, 23, 12, 0, 0, 0, ZONE).toInstant().toEpochMilli();
    /** 2026-09-23 21:00 CST（夜间档） */
    private static final long NIGHT_MILLIS = java.time.ZonedDateTime
            .of(2026, 9, 23, 21, 0, 0, 0, ZONE).toInstant().toEpochMilli();
    /** 2026-09-23 19:59 CST（白天，跨界前一分钟） */
    private static final long PRE_BOUNDARY_MILLIS = java.time.ZonedDateTime
            .of(2026, 9, 23, 19, 59, 0, 0, ZONE).toInstant().toEpochMilli();

    @Test
    void coldStartHasOneSecondCapacityAndShortGives() {
        AtomicLong clock = new AtomicLong(DAY_MILLIS);
        ThrottleBucket bucket = new ThrottleBucket(
                "h:21", "xxx3", 1000, 2000, WINDOW, ZONE, clock::get);
        // 冷启动预存 1 秒容量：1000 字节立得，超出部分短给
        assertEquals(1000, bucket.grant(1500));
        assertEquals(0, bucket.grant(1)); // 桶空
        // 凑 500 字节还需 500ms（白天档 1000B/s）
        assertEquals(500L, bucket.waitMillisFor(500));
    }

    @Test
    void refillAccruesOverElapsed() {
        AtomicLong clock = new AtomicLong(DAY_MILLIS);
        ThrottleBucket bucket = new ThrottleBucket(
                "h:21", "xxx3", 1000, 1000, WINDOW, ZONE, clock::get);
        assertEquals(1000, bucket.grant(1000)); // 清空
        clock.addAndGet(250); // 走 250ms → 攒 250 字节
        assertEquals(250, bucket.grant(300)); // 短给 250
        assertEquals(1000L, bucket.waitMillisFor(1000)); // 剩 750 已扣，重凑 1000 需 1000ms
    }

    @Test
    void idleDoesNotAccumulateBeyondCapacity() {
        AtomicLong clock = new AtomicLong(DAY_MILLIS);
        ThrottleBucket bucket = new ThrottleBucket(
                "h:21", "xxx3", 1000, 1000, WINDOW, ZONE, clock::get);
        assertEquals(1000, bucket.grant(1000));
        clock.addAndGet(10_000); // 长闲置 10 秒
        assertEquals(1000, bucket.grant(5000)); // 钳在 1 秒容量，不攒令牌洪水
        assertEquals(0, bucket.grant(1));
    }

    @Test
    void nightTierDoublesRateLazily() {
        AtomicLong clock = new AtomicLong(NIGHT_MILLIS);
        ThrottleBucket bucket = new ThrottleBucket(
                "h:21", "xxx3", 1000, 2000, WINDOW, ZONE, clock::get);
        // 起手即夜间档：容量与速率都按夜间 2000B/s
        assertEquals(2000, bucket.grant(2000));
        assertEquals(1000L, bucket.waitMillisFor(2000)); // 2000B/2000Bps = 1000ms
    }

    @Test
    void tierSwitchesAtBoundaryOnNextRefill() {
        AtomicLong clock = new AtomicLong(PRE_BOUNDARY_MILLIS);
        ThrottleBucket bucket = new ThrottleBucket(
                "h:21", "xxx3", 1000, 2000, WINDOW, ZONE, clock::get);
        // 白天档起手：容量 1000
        assertEquals(1000, bucket.grant(1000));
        assertEquals(2000L, bucket.waitMillisFor(2000)); // 白天 1000B/s 需 2000ms
        clock.set(NIGHT_MILLIS + 60_000); // 跨过 20:00 进入夜间
        // 下一次补账（懒切换）即按夜间档：跨界闲置钳到夜间容量 2000，
        // 凑 4000 只缺 2000，按夜间 2000B/s 需 1000ms——白天档则需 2000ms，
        // 数值减半即档位已切的证据
        assertEquals(1000L, bucket.waitMillisFor(4000));
        assertEquals(2000, bucket.grant(2000)); // 夜间容量 2000，跨界一拍按新档补账
    }

    @Test
    void drainIsClearToZeroStyle() {
        AtomicLong clock = new AtomicLong(DAY_MILLIS);
        ThrottleBucket bucket = new ThrottleBucket(
                "h:21", "xxx3", 1000, 1000, WINDOW, ZONE, clock::get);
        bucket.grant(300);
        bucket.grant(700);
        clock.addAndGet(5000);
        ThrottleThroughput first = bucket.drain();
        assertEquals("h:21", first.getEndpointKey());
        assertEquals("xxx3", first.getHospitalCode());
        assertEquals(1000L, first.getBytes());
        assertEquals(5000L, first.getElapsedMillis());
        assertTrue(!first.isNightTier());
        ThrottleThroughput second = bucket.drain();
        assertEquals(0L, second.getBytes());
        assertEquals(0L, second.getElapsedMillis());
    }

    @Test
    void nonPositiveRateRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ThrottleBucket(
                "h:21", "xxx3", 0, 1000, WINDOW, ZONE, () -> DAY_MILLIS));
    }

    @Test
    void chunkedWaitNeverExceedsOneBucketCapacity() {
        // 低速率×大块需求：等待只按"下一段可整块放行"计——桶容量恒 1 秒速率，
        // 按全量计睡的睡眠期间超容量令牌被钳制丢弃，64KB@1KiB/s 会等成
        // ~2010s 而非 ~63s（20260924 外审 R4）
        AtomicLong clock = new AtomicLong(DAY_MILLIS);
        ThrottleBucket bucket = new ThrottleBucket(
                "h:21", "xxx3", 1024, 1024, WINDOW, ZONE, clock::get);
        bucket.grant(1024); // 冷启动容量清空
        long wait = bucket.waitMillisForNextChunk(64 * 1024);
        assertTrue(wait > 0 && wait <= 1000,
                "单拍等待不得超 1 秒速率容量（实测 " + wait + "ms）");

        // 小需求（<容量）与全量口径一致：500B@1000B/s 桶空=500ms
        AtomicLong clock2 = new AtomicLong(DAY_MILLIS);
        ThrottleBucket small = new ThrottleBucket(
                "h:21", "xxx3", 1000, 1000, WINDOW, ZONE, clock2::get);
        small.grant(1000);
        assertEquals(500L, small.waitMillisForNextChunk(500));
    }

    @Test
    void acquireLoopConvergesToTheoreticalTimeForOversizedNeed() {
        // 固定时钟仿真 acquire 循环（不真睡）：64KiB@1KiB/s 总等待=理论值
        // 63s（冷启动白得 1KiB，其后 63 拍×满桶 1KiB），旧全量口径每拍睡
        // min(全量等待, 60s) 只兑现 1KiB——2010s 级劣化的回归锚
        AtomicLong clock = new AtomicLong(DAY_MILLIS);
        ThrottleBucket bucket = new ThrottleBucket(
                "h:21", "xxx3", 1024, 1024, WINDOW, ZONE, clock::get);
        long waitedMillis = 0;
        int need = 64 * 1024;
        while (need > 0) {
            need -= bucket.grant(need);
            if (need == 0) {
                break;
            }
            long sleep = Math.max(1L, Math.min(bucket.waitMillisForNextChunk(need), 60_000L));
            clock.addAndGet(sleep);
            waitedMillis += sleep;
        }
        assertEquals(0, need);
        assertEquals(63_000L, waitedMillis, "总等待收敛到理论值（冷启动 1KiB + 63 拍×1s）");
    }

    @Test
    void acquirePacesWithRealSleep() throws Exception {
        // 真时钟小步：1000B/s 桶，冷启动容量 1000；acquire(1500) 第一拍立得 1000，
        // 剩 500 需锁外睡 ~500ms——节流与不炸循环的端到端证据
        ThrottleBucket bucket = new ThrottleBucket(
                "h:21", "xxx3", 1000, 1000, WINDOW, ZONE, System::currentTimeMillis);
        long start = System.nanoTime();
        bucket.acquire(1500);
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMillis >= 400, "应至少等待 ~500ms（实测 " + elapsedMillis + "ms）");
        assertTrue(elapsedMillis < 5000, "不应等成超长睡眠（实测 " + elapsedMillis + "ms）");
    }

    @Test
    void acquireReturnsImmediatelyWhenTokensSufficient() throws Exception {
        ThrottleBucket bucket = new ThrottleBucket(
                "h:21", "xxx3", 10_000_000, 10_000_000, WINDOW, ZONE,
                System::currentTimeMillis);
        long start = System.nanoTime();
        bucket.acquire(64 * 1024);
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMillis < 100, "令牌充足不得睡眠（实测 " + elapsedMillis + "ms）");
    }
}
