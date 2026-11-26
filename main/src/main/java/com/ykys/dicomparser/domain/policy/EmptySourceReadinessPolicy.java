package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.application.support.ObservationRegistry;
import com.ykys.dicomparser.application.support.RetryConditionObservationRegistry;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.SyncJob;
import lombok.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * 源端空目录就绪策略（代码设计 6.2，v6）：只统计"FTP 递归查询成功且稳定返回空"的观察。
 * 等待窗口内、连续次数不足或最小跨度不足时保持非终态；满足全部条件后才进入 EMPTY_SOURCE。
 * 查询异常、目录遍历失败和权限异常不能记为空目录（调用方不得在异常路径调用登记方法）。
 *
 * <p>v6 证据分两层：连续次数持久在 sync_job.empty_observation_count（跨重启不丢，
 * 由编排经 LedgerStatusWriter 递增后传入）；等待窗口锚=台账 first_seen_at（目录
 * 首见起算）；观察跨度=台账 last_state_changed_at（进入当前态起算——复活/失败
 * 回落即重置、跨重启不丢，同态接管不动该列长观察不被打断；行内 null 防御回落
 * 进程内 registry 跨度，宁可晚判不误判（EMPTY_SOURCE 可自动复活，误判代价可控）。
 */
@Component
public class EmptySourceReadinessPolicy {

    @Value
    public static class Decision {
        boolean confirmedNoRegisterableImage;
        /** 连续空观察已达确认次数（不含跨度/等待窗）——在途态空源回落观察的触发判据（2026-09-12 复审 P3） */
        boolean enoughCount;
        /** 已过首见等待窗（2026-10-13 生产修复批）：纯附件目录确认只差等待窗时，
         *  编排据此在确定性失败阈值到达后仍保持观察，防止 5 连击先于 24h 窗落兜底 */
        boolean pastWaitWindow;
        int consecutiveCount;
        Duration observedSpan;
    }

    private final Clock clock;
    private final RetryConditionObservationRegistry registry;
    private final SyncRetryProperties retry;

    public EmptySourceReadinessPolicy(Clock clock,
                                      RetryConditionObservationRegistry registry,
                                      SyncRetryProperties retry) {
        this.clock = clock;
        this.registry = registry;
        this.retry = retry;
    }

    /** FTP 查询异常/遍历失败/权限异常：不计数（对称保留，语义见类注释） */
    public void onQueryFailure(String jobKey) {
        // 明确空操作
    }

    /**
     * 递归查询成功且快照为空：判定 EMPTY_SOURCE 确认条件。
     * 确认窗判据（等待窗+次数+跨度）本身与证据来源无关：纯附件目录无可注册
     * 影像确认（2026-09-28 QUAR 裁决批）复用本方法，persistentCount 传
     * parse_failure_count 递增后的值——空目录计数每轮被非空快照清零不可用。
     *
     * @param persistentCount 台账 empty_observation_count 递增后的值（编排负责递增；
     *                        纯附件路径为 parse_failure_count 递增后的值）
     */
    public Decision onSuccessfulEmptySnapshot(SyncJob job, int persistentCount,
                                              HospitalProfile profile) {
        ObservationRegistry.Observation obs =
                registry.recordEmptySource(scopedKey(job), clock.instant());

        boolean pastWaitWindow = job.getFirstSeenAt() == null || !clock.instant().isBefore(
                job.getFirstSeenAt()
                        .plus(profile.getEmptySourceWaitWindow())
                        .atZone(profile.getBusinessZone())
                        .toInstant());
        boolean enoughCount = persistentCount >= retry.getEmptySourceConfirmations();
        boolean enoughSpan = effectiveSpan(job, profile, obs, clock.instant())
                .compareTo(retry.getEmptySourceConfirmationMinSpan()) >= 0;

        return new Decision(pastWaitWindow && enoughCount && enoughSpan, enoughCount,
                pastWaitWindow, persistentCount, obs.span());
    }

    /**
     * 跨度判据（P2-7）：优先台账 last_state_changed_at（进入当前态起算——
     * 复活/失败回落即重置、跨重启不丢，同态接管不动该列）；行内 null
     * 防御回落进程内 registry 跨度（重启后重数，宁可晚判）。
     */
    private Duration effectiveSpan(SyncJob job, HospitalProfile profile,
                                   ObservationRegistry.Observation obs, Instant now) {
        if (job.getLastStateChangedAt() != null) {
            return Duration.between(job.getLastStateChangedAt()
                    .atZone(profile.getBusinessZone()).toInstant(), now);
        }
        return obs.span();
    }

    /** 任一非空快照：清除空目录观察（进程内跨度重数；台账计数由编排 clearCounter） */
    public void onNonEmpty(String jobKey) {
        registry.clearEmptySource(jobKey);
    }

    static String scopedKey(SyncJob job) {
        return job.getHospitalCode() + "/" + job.getId();
    }
}
