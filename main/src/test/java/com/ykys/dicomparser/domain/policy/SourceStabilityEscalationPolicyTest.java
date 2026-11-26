package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.application.support.ObservationRegistry;
import com.ykys.dicomparser.application.support.RetryConditionObservationRegistry;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.testsupport.MutableClock;
import com.ykys.dicomparser.testsupport.TestProfiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 16.1：偶发变化普通退避、持续变化保持 0 并升级人工关注、
 * 稳定后清除、绝不投影 -41（本策略输出不含任何状态码通道）。
 */
class SourceStabilityEscalationPolicyTest {

    private MutableClock clock;
    private SourceStabilityEscalationPolicy policy;
    private String exam;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-08-25T10:00:00Z"));
        SyncRetryProperties retry = new SyncRetryProperties(); // maxBackoff 默认 24h
        policy = new SourceStabilityEscalationPolicy(clock,
                new RetryConditionObservationRegistry(new ObservationRegistry()), retry);
        exam = "d1/300";
    }

    @Test
    void occasionalChangeIsNormalBackoff() {
        clock.advance(Duration.ofMinutes(5));
        SourceStabilityEscalationPolicy.Decision d = policy.onChanged(exam, TestProfiles.profile());
        assertFalse(d.isRequiresManualAttention(), "偶发变化不升级");
        assertEquals(Duration.ZERO, d.getBackoff(), "普通退避");
    }

    @Test
    void sustainedChangeEscalatesButNeverProjectsNegative() {
        // source-unstable-alert-window 默认 24h：首末跨度达标即升级
        policy.onChanged(exam, TestProfiles.profile());
        clock.advance(Duration.ofHours(25));
        SourceStabilityEscalationPolicy.Decision d = policy.onChanged(exam, TestProfiles.profile());
        assertTrue(d.isRequiresManualAttention(), "持续变化升级人工关注");
        assertEquals(Duration.ofHours(24), d.getBackoff(), "退避延长到配置上限");
        // 决策对象没有任何状态码字段：源端明明存在文件，绝不投影 -41（编译期保证）
    }

    @Test
    void stableObservationClearsRecord() {
        policy.onChanged(exam, TestProfiles.profile());
        clock.advance(Duration.ofHours(25));
        policy.onChanged(exam, TestProfiles.profile());
        assertTrue(policy.onChanged(exam, TestProfiles.profile()).isRequiresManualAttention());

        policy.onStable(exam); // 任一稳定观察清除
        clock.advance(Duration.ofMinutes(5));
        SourceStabilityEscalationPolicy.Decision d = policy.onChanged(exam, TestProfiles.profile());
        assertFalse(d.isRequiresManualAttention(), "清除后重新计时");
        assertFalse(d.isTerminalQuarantine(), "清除后终局门同样重置");
    }

    @Test
    void sustainedChangeBeyondQuarantineGateTerminals() {
        // 终局门（2026-10-19 xxx1 领取窗饿死批）：次数≥8 且跨度≥12h（缺省门）
        // → terminalQuarantine——升级告警之外多一条有界终局，防 READY↔
        // TRANSFERRING 无限振荡堵死领取窗
        for (int i = 0; i < 8; i++) {
            policy.onChanged(exam, TestProfiles.profile());
            clock.advance(Duration.ofHours(2));
        }
        SourceStabilityEscalationPolicy.Decision d = policy.onChanged(exam, TestProfiles.profile());
        assertTrue(d.isRequiresManualAttention(), "达终局门必已升级");
        assertTrue(d.isTerminalQuarantine(), "次数与跨度双达标即终局");
        assertEquals(Duration.ofHours(24), d.getBackoff(), "退避仍为配置上限");
    }

    @Test
    void churnCountWithoutSpanStaysRetriable() {
        // 次数够但跨度不足（调度节奏抖动快速凑次数）：只升级不终局
        for (int i = 0; i < 8; i++) {
            policy.onChanged(exam, TestProfiles.profile());
            clock.advance(Duration.ofMinutes(30));
        }
        SourceStabilityEscalationPolicy.Decision d = policy.onChanged(exam, TestProfiles.profile());
        assertFalse(d.isTerminalQuarantine(), "跨度不足不终局");
    }
}
