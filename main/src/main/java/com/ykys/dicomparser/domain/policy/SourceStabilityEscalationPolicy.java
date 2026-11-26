package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.application.support.ObservationRegistry;
import com.ykys.dicomparser.application.support.RetryConditionObservationRegistry;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import lombok.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * 源端持续变化升级策略（代码设计 6.2）：统计前后快照不一致的持续时间（v6 jobKey）。
 * 偶发变化普通退避；超过 source-unstable-alert-window 后仍保持原状态——源端明明
 * 存在文件，绝不判"无可注册影像"的 EMPTY_SOURCE（现网负码 -41）——固定消息升级
 * 人工关注，退避延长到配置上限。
 * 任一稳定观察清除连续变化记录。
 * 连续变化达终局门（次数×跨度，2026-10-19 xxx1 领取窗饿死批）：无限振荡重试
 * 无界且已实证堵死调度——终态 QUARANTINED 转人工裁决，医院恢复后 SQL 复位重开。
 */
@Component
public class SourceStabilityEscalationPolicy {

    @Value
    public static class Decision {
        /** false=偶发变化普通退避；true=持续变化升级人工关注 */
        boolean requiresManualAttention;
        /** 建议退避时长；升级时为配置上限 */
        Duration backoff;
        /** 持续变化达终局门（次数∧跨度）：转 QUARANTINED 人工裁决 */
        boolean terminalQuarantine;
        /** 本次累计的连续变化跨度（消息/日志用） */
        Duration sustainedSpan;
    }

    private final Clock clock;
    private final RetryConditionObservationRegistry registry;
    private final SyncRetryProperties retry;

    public SourceStabilityEscalationPolicy(Clock clock,
                                           RetryConditionObservationRegistry registry,
                                           SyncRetryProperties retry) {
        this.clock = clock;
        this.registry = registry;
        this.retry = retry;
    }

    /** 第二次扫描与首次不一致：登记并判定是否升级/终局（jobKey=v6 台账作业 scoped 键） */
    public Decision onChanged(String jobKey, HospitalProfile profile) {
        ObservationRegistry.Observation obs =
                registry.recordSourceChanged(jobKey, clock.instant());

        if (obs.count() >= retry.getSourceChurnQuarantineAfter()
                && obs.span().compareTo(retry.getSourceChurnQuarantineMinSpan()) >= 0) {
            // 持续变化达终局门：无限振荡已实证堵死调度（xxx1 801 行 41 天），转人工
            return new Decision(true, retry.getDeterministicFailureMaxBackoff(),
                    true, obs.span());
        }
        if (obs.span().compareTo(profile.getSourceUnstableAlertWindow()) >= 0) {
            // 持续变化：保持非终态 + 人工关注 + 退避到配置上限
            return new Decision(true, retry.getDeterministicFailureMaxBackoff(),
                    false, obs.span());
        }
        return new Decision(false, Duration.ZERO, false, obs.span());
    }

    /** 前后快照一致：清除连续变化记录 */
    public void onStable(String jobKey) {
        registry.clearSourceChanged(jobKey);
    }
}
