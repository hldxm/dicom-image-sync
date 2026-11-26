package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.port.SyncJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 调度可领性镜像（领取窗饿死根治批）：把进程内退避/静默等待的到期时刻
 * 镜像写回 sync_job.next_eligible_at，让 selectClaimable 在 SQL 层直接
 * 过滤等待行——退避集无论涨多大都不再占据领取窗，队尾新活永远可见。
 * （此前 8×/32× 深取帽只是把窗口开大，等待集涨破帽即结构性死区：
 * xxx1 2026-10-19 3471 等待行 > 3072 帽，185 万 DISCOVERED 队尾二次断流。）
 *
 * <p>一致性口径：内存 registry 仍是权威执行门禁（submittable 逐行判定），
 * DB 列只是 SQL 领取窗的可见性快照——镜像写库失败不阻断业务主流程
 * （异常全吞＋WARN 节流），残留旧值到期自然放行，最坏退化=回到
 * 「SQL 捞到但 submittable 拦下」的深取兜底形态，永不放大故障。
 *
 * <p>写规则（markNextEligible SQL 侧单调递增 GREATEST 语义）：
 * 退避到期与静默等待到期各自独立镜像，列值取两者较晚者——两个约束的交，
 * 不会出现静默 defer 覆盖掉更长退避的提前放行；成功/终态清除置 NULL。
 */
@Component
public class JobEligibilityMirror {

    private static final Logger log = LoggerFactory.getLogger(JobEligibilityMirror.class);

    /** 镜像写库 WARN 节流窗：失败风暴期防刷屏（写失败本身无业务影响） */
    private static final long WARN_THROTTLE_NANOS = 10_000_000_000L;

    private final SyncJobRepository repository;
    private final AtomicLong lastWarnNanos = new AtomicLong();

    public JobEligibilityMirror(SyncJobRepository repository) {
        this.repository = repository;
    }

    /** 镜像该作业下次可领时刻；eligibleAt=null 表示清除（成功/终态） */
    public void defer(String jobScopedKey, Instant eligibleAt) {
        Long id = parseJobId(jobScopedKey);
        if (id == null) {
            return;
        }
        try {
            if (eligibleAt == null) {
                repository.clearNextEligibility(id);
            } else {
                repository.markNextEligible(id, eligibleAt);
            }
        } catch (Exception e) {
            long now = System.nanoTime();
            long last = lastWarnNanos.get();
            if (now - last >= WARN_THROTTLE_NANOS
                    && lastWarnNanos.compareAndSet(last, now)) {
                log.warn("可领性镜像写库失败（无业务影响，内存门禁仍生效，旧值到期自愈）: {} 原因={}",
                        jobScopedKey, e.getMessage());
            }
        }
    }

    /** jobScopedKey（hospital/jobId）解析出 jobId；非该格式返回 null 静默跳过 */
    static Long parseJobId(String jobScopedKey) {
        if (jobScopedKey == null) {
            return null;
        }
        int idx = jobScopedKey.lastIndexOf('/');
        if (idx < 0 || idx == jobScopedKey.length() - 1) {
            return null;
        }
        try {
            return Long.valueOf(jobScopedKey.substring(idx + 1));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
