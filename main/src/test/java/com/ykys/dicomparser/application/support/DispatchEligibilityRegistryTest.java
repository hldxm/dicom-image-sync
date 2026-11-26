package com.ykys.dicomparser.application.support;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 派发到期登记（2026-09-28 下载调度改造）：静默等待未到期不派发；
 * 领取窗饿死根治批起 defer 同步镜像 next_eligible_at。
 */
class DispatchEligibilityRegistryTest {

    private static final Instant T0 = Instant.parse("2026-10-19T10:00:00Z");

    @Test
    void notDeferredMeansEligibleAndPurgeKeepsMapSmall() {
        DispatchEligibilityRegistry registry = new DispatchEligibilityRegistry();
        assertTrue(registry.isEligible("xxx1/1", T0));

        registry.defer("xxx1/1", T0.plusSeconds(300));
        assertFalse(registry.isEligible("xxx1/1", T0.plusSeconds(299)));
        assertTrue(registry.isEligible("xxx1/1", T0.plusSeconds(300)));

        // 到期条目清理：清掉的是已无效值，不影响放行语义
        registry.purgeExpired(T0.plusSeconds(301));
        assertTrue(registry.isEligible("xxx1/1", T0.plusSeconds(299)));
    }

    @Test
    void nullEligibleAtIsIgnored() {
        DispatchEligibilityRegistry registry = new DispatchEligibilityRegistry();
        registry.defer("xxx1/1", null);
        assertTrue(registry.isEligible("xxx1/1", T0));
    }

    @Test
    void deferMirrorsToEligibilityColumn() {
        JobEligibilityMirror mirror = mock(JobEligibilityMirror.class);
        DispatchEligibilityRegistry registry = new DispatchEligibilityRegistry(mirror);

        registry.defer("xxx1/1", T0.plusSeconds(60));

        // 静默等待到期镜像（SQL GREATEST 单调，不覆盖更长退避）
        verify(mirror).defer("xxx1/1", T0.plusSeconds(60));
    }

    @Test
    void nullDeferDoesNotTouchMirror() {
        JobEligibilityMirror mirror = mock(JobEligibilityMirror.class);
        DispatchEligibilityRegistry registry = new DispatchEligibilityRegistry(mirror);

        registry.defer("xxx1/1", null);

        verify(mirror, never()).defer(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any());
    }
}
