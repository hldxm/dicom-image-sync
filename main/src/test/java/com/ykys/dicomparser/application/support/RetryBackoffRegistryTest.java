package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.config.SyncRetryProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检查级指数退避（代码设计 6.7 / 18.3）：失败整批重试由指数冷却控制；
 * 退避 = initial * 2^(n-1) 封顶 max；成功清除。
 */
class RetryBackoffRegistryTest {

    private static final Instant T0 = Instant.parse("2026-08-25T10:00:00Z");

    private SyncRetryProperties properties;
    private RetryBackoffRegistry registry;

    @BeforeEach
    void setUp() {
        properties = new SyncRetryProperties();
        properties.setDeterministicFailureInitialBackoff(Duration.ofMinutes(30));
        properties.setDeterministicFailureMaxBackoff(Duration.ofHours(24));
        registry = new RetryBackoffRegistry(properties);
    }

    @Test
    void noFailureMeansAllowed() {
        assertTrue(registry.isAllowed("d1/1", T0));
        assertEquals(0, registry.failureCount("d1/1"));
    }

    @Test
    void backoffGrowsExponentiallyPerAttempt() {
        String key = "d1/1";
        // initial * 2^(n-1)：30m -> 1h -> 2h -> 4h
        assertEquals(T0.plus(Duration.ofMinutes(30)), registry.recordFailure(key, T0));
        assertEquals(T0.plus(Duration.ofHours(1)), registry.recordFailure(key, T0));
        assertEquals(T0.plus(Duration.ofHours(2)), registry.recordFailure(key, T0));
        assertEquals(T0.plus(Duration.ofHours(4)), registry.recordFailure(key, T0));
        assertEquals(4, registry.failureCount(key));
    }

    @Test
    void isAllowedRespectsCooldownWindow() {
        String key = "d1/1";
        registry.recordFailure(key, T0);
        assertFalse(registry.isAllowed(key, T0.plus(Duration.ofMinutes(29))),
                "冷却期内不允许重试");
        assertTrue(registry.isAllowed(key, T0.plus(Duration.ofMinutes(30))),
                "冷却期满允许");
    }

    @Test
    void backoffCapsAtMaximum() {
        String key = "d1/1";
        for (int i = 0; i < 20; i++) {
            registry.recordFailure(key, T0);
        }
        assertEquals(T0.plus(Duration.ofHours(24)), registry.nextAllowedAt(key),
                "退避封顶 24h");
    }

    @Test
    void successClearsCooldown() {
        String key = "d1/1";
        registry.recordFailure(key, T0);
        registry.recordFailure(key, T0);
        registry.recordSuccess(key);
        assertTrue(registry.isAllowed(key, T0.plusSeconds(1)), "成功后立即可再执行");
        assertEquals(0, registry.failureCount(key));
    }

    @Test
    void keysAreIsolated() {
        String a = "d1/1";
        String b = "d1/2";
        registry.recordFailure(a, T0);
        assertFalse(registry.isAllowed(a, T0.plusSeconds(1)));
        assertTrue(registry.isAllowed(b, T0.plusSeconds(1)), "其他检查不受污染");
    }

    // ==================== 可领性镜像（领取窗饿死根治批） ====================

    @Test
    void failureMirrorsNextEligibleAt() {
        JobEligibilityMirror mirror = org.mockito.Mockito.mock(JobEligibilityMirror.class);
        RetryBackoffRegistry mirrored = new RetryBackoffRegistry(properties, mirror);

        Instant next = mirrored.recordFailure("d1/1", T0);

        // 退避到期必须同步镜像到 DB（GREATEST 单调由 SQL 承担）
        org.mockito.Mockito.verify(mirror).defer("d1/1", T0.plus(Duration.ofMinutes(30)));
        assertEquals(T0.plus(Duration.ofMinutes(30)), next);
    }

    @Test
    void successAndClearMirrorEligibilityClear() {
        JobEligibilityMirror mirror = org.mockito.Mockito.mock(JobEligibilityMirror.class);
        RetryBackoffRegistry mirrored = new RetryBackoffRegistry(properties, mirror);

        mirrored.recordFailure("d1/1", T0);
        mirrored.recordSuccess("d1/1");
        mirrored.clear("d1/1");

        // 成功/显式清除都要镜像置 NULL（立即可领）
        org.mockito.Mockito.verify(mirror, org.mockito.Mockito.times(2)).defer("d1/1", null);
    }

    @Test
    void legacyConstructorWithoutMirrorKeepsInProcessSemantics() {
        // 旧构造（单测/未接线）不镜像：进程内行为与历史完全一致
        RetryBackoffRegistry legacy = new RetryBackoffRegistry(properties);
        legacy.recordFailure("d1/1", T0);
        assertFalse(legacy.isAllowed("d1/1", T0.plusSeconds(1)));
        assertTrue(legacy.isAllowed("d1/1", T0.plus(Duration.ofMinutes(30))));
    }
}
