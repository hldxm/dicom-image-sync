package com.ykys.dicomparser.application.support;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 停滞看门狗（挂死加固）：零返回=挂死特征（失败/异常/领取未命中都会返回）；
 * 无在途不告警；单次触发、worker 返回即复位。
 */
class DownloadStallWatchdogTest {

    @Test
    void idleWithoutInFlightNeverAnnounces() {
        DownloadStallWatchdog watchdog = new DownloadStallWatchdog();
        long t0 = 1_000L;
        watchdog.noteDispatchRound(t0);
        assertNull(watchdog.evaluate(t0 + Duration.ofMinutes(31).toNanos(), 0, 0,
                Duration.ofMinutes(30)), "无在途（空闲）不是停滞");
    }

    @Test
    void healthyReturnsKeepWindowFresh() {
        DownloadStallWatchdog watchdog = new DownloadStallWatchdog();
        long t0 = 1_000L;
        watchdog.noteDispatchRound(t0);
        watchdog.noteWorkerReturn(t0 + Duration.ofMinutes(5).toNanos());
        assertNull(watchdog.evaluate(t0 + Duration.ofMinutes(31).toNanos(), 3, 2,
                Duration.ofMinutes(30)), "返回刷新基准：静默仅 26 分钟未达阈值");
    }

    @Test
    void quietFromFirstRoundBaselineAnnounces() {
        DownloadStallWatchdog watchdog = new DownloadStallWatchdog();
        long t0 = 1_000L;
        watchdog.noteDispatchRound(t0);
        DownloadStallWatchdog.StallFacts facts = watchdog.evaluate(
                t0 + Duration.ofMinutes(30).toNanos(), 4, 0, Duration.ofMinutes(30));
        assertNotNull(facts, "在途存在且 30 分钟零返回（基准=首轮）应公告");
        assertEquals(4, facts.inFlight());
        assertEquals(Duration.ofMinutes(30).toNanos(), facts.quietNanos());
    }

    @Test
    void announcesOncePerEpisodeAndResetsOnReturn() {
        DownloadStallWatchdog watchdog = new DownloadStallWatchdog();
        long t0 = 1_000L;
        watchdog.noteDispatchRound(t0);
        long t1 = t0 + Duration.ofMinutes(31).toNanos();
        assertNotNull(watchdog.evaluate(t1, 2, 0, Duration.ofMinutes(30)));
        assertNull(watchdog.evaluate(t1 + Duration.ofMinutes(2).toNanos(), 2, 0,
                Duration.ofMinutes(30)), "同一停滞期只公告一次");
        watchdog.noteWorkerReturn(t1 + Duration.ofMinutes(3).toNanos());
        assertNotNull(watchdog.evaluate(t1 + Duration.ofMinutes(35).toNanos(), 2, 0,
                Duration.ofMinutes(30)), "worker 返回复位后，新一轮停滞重新公告");
    }

    @Test
    void noEvaluationBeforeFirstRoundBaseline() {
        DownloadStallWatchdog watchdog = new DownloadStallWatchdog();
        assertNull(watchdog.evaluate(Duration.ofHours(9).toNanos(), 1, 1,
                Duration.ofMinutes(30)), "首轮分发未发生时无基准，不判定");
    }

    // ==================== quietExceeded 纯查询（强占门禁，P0 修复） ====================

    @Test
    void quietGateClosedWithoutInFlightOrBaseline() {
        DownloadStallWatchdog watchdog = new DownloadStallWatchdog();
        long t0 = 1_000L;
        watchdog.noteDispatchRound(t0);
        org.junit.jupiter.api.Assertions.assertFalse(watchdog.quietExceeded(
                t0 + Duration.ofHours(9).toNanos(), 0, Duration.ofMinutes(30)),
                "无在途（空闲）不开强占门");
        org.junit.jupiter.api.Assertions.assertFalse(
                new DownloadStallWatchdog().quietExceeded(
                        Duration.ofHours(9).toNanos(), 1, Duration.ofMinutes(30)),
                "首轮分发未发生时无基准，不开门");
    }

    @Test
    void quietGateOpensOnlyAfterZeroReturnThreshold() {
        DownloadStallWatchdog watchdog = new DownloadStallWatchdog();
        long t0 = 1_000L;
        watchdog.noteDispatchRound(t0);
        org.junit.jupiter.api.Assertions.assertFalse(watchdog.quietExceeded(
                t0 + Duration.ofMinutes(119).toNanos(), 2, Duration.ofHours(2)),
                "静默未超阈值不开门（健康长任务）");
        org.junit.jupiter.api.Assertions.assertTrue(watchdog.quietExceeded(
                t0 + Duration.ofHours(2).toNanos(), 2, Duration.ofHours(2)),
                "在途>0 且零返回超阈值开门");
        watchdog.noteWorkerReturn(t0 + Duration.ofHours(2).plusSeconds(1).toNanos());
        org.junit.jupiter.api.Assertions.assertFalse(watchdog.quietExceeded(
                t0 + Duration.ofHours(3).toNanos(), 2, Duration.ofHours(2)),
                "任一 worker 返回即关门（活着）");
    }

    @Test
    void quietGateIsPureQueryWithoutLatchingAnnouncement() {
        DownloadStallWatchdog watchdog = new DownloadStallWatchdog();
        long t0 = 1_000L;
        watchdog.noteDispatchRound(t0);
        long t1 = t0 + Duration.ofHours(2).toNanos();
        org.junit.jupiter.api.Assertions.assertTrue(watchdog.quietExceeded(t1, 1, Duration.ofHours(2)));
        // 纯查询不置 announced：随后 evaluate 仍能正常公告停滞事实
        assertNotNull(watchdog.evaluate(t1, 1, 0, Duration.ofMinutes(30)));
        org.junit.jupiter.api.Assertions.assertTrue(watchdog.quietExceeded(t1, 1, Duration.ofHours(2)),
                "公告后门禁判定不受影响");
    }
}
