package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.application.support.ObservationRegistry;
import com.ykys.dicomparser.application.support.RetryConditionObservationRegistry;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.testsupport.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 16.1：查询异常不计数、窗口/次数/最小跨度、非空清除、
 * 满足全部条件才判 EMPTY_SOURCE。
 */
class EmptySourceReadinessPolicyTest {

    private MutableClock clock;
    private RetryConditionObservationRegistry registry;
    private EmptySourceReadinessPolicy policy;
    private SyncJob job;
    private HospitalProfile profile;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-08-25T10:00:00Z"));
        registry = new RetryConditionObservationRegistry(new ObservationRegistry());
        policy = new EmptySourceReadinessPolicy(clock, registry, new SyncRetryProperties());
        profile = HospitalProfile.builder().hospitalCode("d1").domainId("dom").build();
        job = new SyncJob(); // firstSeenAt ~26h 前，超过 24h 等待窗口
        job.setId(200L);
        job.setHospitalCode("d1");
        job.setRemoteStudyRoot("st/a");
        job.setFirstSeenAt(LocalDateTime.of(2026, 8, 24, 0, 0));
    }

    @Test
    void queryFailureDoesNotCount() {
        policy.onQueryFailure("d1/200");
        assertFalse(registry.currentEmptySource("d1/200").isPresent(),
                "遍历失败/权限异常不得记为空目录");
    }

    @Test
    void withinWaitWindowKeepsZero() {
        job.setFirstSeenAt(LocalDateTime.of(2026, 8, 25, 9, 0)); // 1h 前
        for (int i = 0; i < 4; i++) {
            clock.advance(Duration.ofMinutes(10));
            assertFalse(policy.onSuccessfulEmptySnapshot(job, i + 1, profile)
                            .isConfirmedNoRegisterableImage(),
                    "等待窗口内只保持 0");
        }
    }

    @Test
    void insufficientCountOrSpanKeepsZero() {
        clock.advance(Duration.ofMinutes(20));
        policy.onSuccessfulEmptySnapshot(job, 1, profile);
        clock.advance(Duration.ofMinutes(5));
        EmptySourceReadinessPolicy.Decision d =
                policy.onSuccessfulEmptySnapshot(job, 2, profile);
        assertEquals(2, d.getConsecutiveCount());
        assertFalse(d.isConfirmedNoRegisterableImage(), "次数 2<3 且跨度 25m<30m，仍保持 0");
    }

    @Test
    void enoughCountExposedIndependentOfSpanForInFlightFallback() {
        // 2026-09-12 复审 P3：在途态空源回落观察只看次数——READY↔TRANSFERRING
        // 循环内跨度锚（last_state_changed_at）每轮重置、跨度判据永不可达，
        // Decision 须独立暴露"次数达标"供编排判回落
        clock.advance(Duration.ofMinutes(5));
        EmptySourceReadinessPolicy.Decision d =
                policy.onSuccessfulEmptySnapshot(job, 3, profile);
        assertTrue(d.isEnoughCount(), "次数 3≥3 已达标");
        assertFalse(d.isConfirmedNoRegisterableImage(), "跨度不足仍不终局");
    }

    @Test
    void allConditionsMetConfirmsEmptySource() {
        clock.advance(Duration.ofMinutes(20));
        policy.onSuccessfulEmptySnapshot(job, 1, profile);
        clock.advance(Duration.ofMinutes(20));
        policy.onSuccessfulEmptySnapshot(job, 2, profile);
        clock.advance(Duration.ofMinutes(20));
        EmptySourceReadinessPolicy.Decision d =
                policy.onSuccessfulEmptySnapshot(job, 3, profile);
        assertEquals(3, d.getConsecutiveCount());
        assertTrue(d.getObservedSpan().compareTo(Duration.ofMinutes(40)) >= 0);
        assertTrue(d.isConfirmedNoRegisterableImage(), "窗口+次数+跨度全满足才允许 -41");
    }

    @Test
    void nonEmptySnapshotClearsObservation() {
        policy.onSuccessfulEmptySnapshot(job, 1, profile);
        policy.onNonEmpty("d1/200");
        assertFalse(registry.currentEmptySource("d1/200").isPresent(),
                "任一非空快照清除空目录观察");
        clock.advance(Duration.ofMinutes(20));
        assertEquals(1, policy.onSuccessfulEmptySnapshot(job, 1, profile)
                .getConsecutiveCount(), "清除后从 1 重新累计");
    }

    @Test
    void ledgerStateSpanDrivesEnoughSpanAcrossRestart() {
        // P2-7：跨度判据=台账 last_state_changed_at（进入当前态起算，跨重启
        // 不丢、复活即重置）；进程内 registry 跨度尚短（重启后重数）时以
        // 台账跨度为准，不为同一事实重等一个 min-span
        clock.advance(Duration.ofMinutes(25)); // 模拟重启后首次观察：registry 跨度从零重数
        java.time.ZoneId zone = profile.getBusinessZone();
        job.setLastStateChangedAt(
                LocalDateTime.ofInstant(clock.instant(), zone).minusMinutes(45));
        EmptySourceReadinessPolicy.Decision d =
                policy.onSuccessfulEmptySnapshot(job, 3, profile);
        assertTrue(d.isConfirmedNoRegisterableImage(),
                "registry 跨度不足但台账跨度 45m≥30m：跨重启确认不重等");
    }
}
