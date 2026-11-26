package com.ykys.dicomparser.application.support;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 派发到期登记（2026-09-28 下载调度改造）：静默观察未放行等"正常等待"类
 * 释放租约时登记下次值得再派发的时刻（next_eligible_at 的进程内小改版），
 * 派发候选过滤用——未到期作业不再反复占据领取窗，等待期间不挡新活。
 * 领取窗饿死根治批起，defer 同时经 {@link JobEligibilityMirror} 镜像到
 * sync_job.next_eligible_at（GREATEST 单调写，不会覆盖更长退避），
 * SQL 领取窗直接过滤等待行——注释里的"进程内小改版"就此转正。
 *
 * <p>边界口径：静默观察持有登记自然到期时刻；空源确认/FTP 故障确认不登记
 * 自然到期——两类终局判据（次数×跨度）靠观察密度累计，登记到期会拉长确认
 * 跨度；但完成即补位下这两个出口由分发层统一登记 60s 量级的最短再领间隔
 * （比 cron 节奏更密，不会拉长确认跨度），防补位轮对同一作业热重领。
 * 到期时刻只是调度提示不是放行证明：到期后重新领取仍走
 * 原门禁重新观察/判稳，误放行面为零。JVM 重启即失=重新观察（保守变慢
 * 方向，不会提前）。进程内主账本重启丢失；DB 镜像列残留旧值到期自然放行。
 * 条目过期即为无效值，派发轮顺手清理防慢增长。
 */
@Component
public class DispatchEligibilityRegistry {

    private final Map<String, Instant> eligibleAtByKey = new ConcurrentHashMap<>();

    /** 可空：单测旧构造/未接线时不镜像（进程内行为与历史完全一致） */
    private final JobEligibilityMirror mirror;

    public DispatchEligibilityRegistry() {
        this(null);
    }

    @Autowired
    public DispatchEligibilityRegistry(JobEligibilityMirror mirror) {
        this.mirror = mirror;
    }

    /** 登记该作业下次值得派发的时刻（新评估直接覆盖旧值——观察起点按最新快照重置） */
    public void defer(String key, Instant eligibleAt) {
        if (eligibleAt == null) {
            return;
        }
        eligibleAtByKey.put(key, eligibleAt);
        if (mirror != null) {
            mirror.defer(key, eligibleAt);
        }
    }

    /** 到期（或从未登记）才可派发 */
    public boolean isEligible(String key, Instant now) {
        Instant eligibleAt = eligibleAtByKey.get(key);
        return eligibleAt == null || !now.isBefore(eligibleAt);
    }

    /** 清掉已到期条目：到期条目本就是 isEligible=true 的无效值，清理只为防慢增长 */
    public int purgeExpired(Instant now) {
        int removed = 0;
        for (Map.Entry<String, Instant> entry : eligibleAtByKey.entrySet()) {
            if (!now.isBefore(entry.getValue())) {
                if (eligibleAtByKey.remove(entry.getKey(), entry.getValue())) {
                    removed++;
                }
            }
        }
        return removed;
    }
}
