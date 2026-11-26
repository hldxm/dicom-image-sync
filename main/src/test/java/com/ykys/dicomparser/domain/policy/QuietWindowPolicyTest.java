package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.SyncJob;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 注册静默窗口判定（代码设计 7.2 / 9.2，v6）：锚点 NULL 不领取、
 * 窗口内静默让位、到期可领取；空/零/负窗口不饿死；锚点按系统时区换算。
 */
class QuietWindowPolicyTest {

    private static final Instant NOW = Instant.parse("2026-08-26T01:00:00Z");

    @Test
    void nullAnchorIsNeverClaimed() {
        SyncJob job = job(null);
        assertEquals(QuietWindowPolicy.Outcome.NO_ANCHOR,
                QuietWindowPolicy.evaluate(job, profile(Duration.ofMinutes(10)), NOW));
    }

    @Test
    void anchorWithinWindowHoldsSilently() {
        SyncJob job = job(minutesAgo(5)); // 10 分钟窗口内
        assertEquals(QuietWindowPolicy.Outcome.WINDOW_ACTIVE,
                QuietWindowPolicy.evaluate(job, profile(Duration.ofMinutes(10)), NOW));
    }

    @Test
    void anchorExactlyAtBoundaryExpires() {
        // now == anchoredAt + window：不早于 → 到期（边界归到期，不饿死）
        SyncJob job = job(minutesAgo(10));
        assertEquals(QuietWindowPolicy.Outcome.EXPIRED,
                QuietWindowPolicy.evaluate(job, profile(Duration.ofMinutes(10)), NOW));
    }

    @Test
    void staleAnchorExpires() {
        SyncJob job = job(minutesAgo(30));
        assertEquals(QuietWindowPolicy.Outcome.EXPIRED,
                QuietWindowPolicy.evaluate(job, profile(Duration.ofMinutes(10)), NOW));
    }

    @Test
    void nullWindowNeverStarves() {
        SyncJob job = job(minutesAgo(0));
        assertEquals(QuietWindowPolicy.Outcome.EXPIRED,
                QuietWindowPolicy.evaluate(job, profile(null), NOW));
    }

    @Test
    void zeroOrNegativeWindowExpiresImmediately() {
        SyncJob job = job(minutesAgo(0));
        assertEquals(QuietWindowPolicy.Outcome.EXPIRED,
                QuietWindowPolicy.evaluate(job, profile(Duration.ZERO), NOW));
        assertEquals(QuietWindowPolicy.Outcome.EXPIRED,
                QuietWindowPolicy.evaluate(job, profile(Duration.ofMinutes(-5)), NOW));
    }

    @Test
    void anchorIsInterpretedInSystemTimeZone() {
        // stable_since 是库钟 LocalDateTime：与应用钟同按系统时区换算才可比
        LocalDateTime anchor = NOW.atZone(ZoneId.systemDefault()).toLocalDateTime();
        SyncJob job = job(anchor);
        assertEquals(QuietWindowPolicy.Outcome.WINDOW_ACTIVE,
                QuietWindowPolicy.evaluate(job, profile(Duration.ofMinutes(1)), NOW),
                "锚点=now 时任何正窗口都应保持静默");
    }

    // ==================== 夹具 ====================

    private HospitalProfile profile(Duration quietWindow) {
        return HospitalProfile.builder()
                .hospitalCode("xxx2")
                .quietWindow(quietWindow)
                .build();
    }

    private SyncJob job(LocalDateTime stableSince) {
        SyncJob job = new SyncJob();
        job.setId(1L);
        job.setHospitalCode("xxx2");
        job.setState("PARSED");
        job.setStableSince(stableSince);
        return job;
    }

    private LocalDateTime minutesAgo(long minutes) {
        return NOW.atZone(ZoneId.systemDefault()).toLocalDateTime().minusMinutes(minutes);
    }
}
