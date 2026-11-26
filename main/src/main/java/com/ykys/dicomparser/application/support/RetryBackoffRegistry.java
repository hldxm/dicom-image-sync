package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.config.SyncRetryProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 检查级指数退避登记（代码设计 6.7 / 18.3）：
 * 一期无跨尝试文件缓存，失败整批重新下载，重复传输压力由检查级指数退避控制。
 * 退避 = initial * 2^(失败次数-1)，封顶 max；成功或终态清除。
 * 冷却主账本在进程内（重启丢失重攒）；领取窗饿死根治批起，写入/清除同时
 * 经 {@link JobEligibilityMirror} 镜像到 sync_job.next_eligible_at，
 * SQL 领取窗（selectClaimable）直接过滤等待行——退避集不再占据深取窗口。
 */
@Component
public class RetryBackoffRegistry {

    private final SyncRetryProperties properties;

    /** 可空：单测旧构造/未接线时不镜像（进程内行为与历史完全一致） */
    private final JobEligibilityMirror mirror;

    private final Map<String, Backoff> backoffs = new ConcurrentHashMap<>();

    public RetryBackoffRegistry(SyncRetryProperties properties) {
        this(properties, null);
    }

    @Autowired
    public RetryBackoffRegistry(SyncRetryProperties properties, JobEligibilityMirror mirror) {
        this.properties = properties;
        this.mirror = mirror;
    }

    /** 记录一次整批失败，进入下一档冷却 */
    public Instant recordFailure(String key, Instant now) {
        Backoff backoff = backoffs.compute(key, (k, existing) -> {
            int nextCount = existing == null ? 1 : existing.failures.get() + 1;
            return new Backoff(nextCount, now);
        });
        Instant nextAllowed = now.plus(backoffFor(backoff.failures.get()));
        if (mirror != null) {
            mirror.defer(key, nextAllowed);
        }
        return nextAllowed;
    }

    /** 成功发布后清除冷却 */
    public void recordSuccess(String key) {
        backoffs.remove(key);
        if (mirror != null) {
            mirror.defer(key, null);
        }
    }

    public void clear(String key) {
        backoffs.remove(key);
        if (mirror != null) {
            mirror.defer(key, null);
        }
    }

    /** 当前冷却是否已满足（无失败记录视为允许） */
    public boolean isAllowed(String key, Instant now) {
        Backoff backoff = backoffs.get(key);
        if (backoff == null) {
            return true;
        }
        return !now.isBefore(backoff.lastFailedAt.plus(backoffFor(backoff.failures.get())));
    }

    public Instant nextAllowedAt(String key) {
        Backoff backoff = backoffs.get(key);
        if (backoff == null) {
            return Instant.MIN;
        }
        return backoff.lastFailedAt.plus(backoffFor(backoff.failures.get()));
    }

    public int failureCount(String key) {
        Backoff backoff = backoffs.get(key);
        return backoff == null ? 0 : backoff.failures.get();
    }

    private Duration backoffFor(int failures) {
        Duration initial = properties.getDeterministicFailureInitialBackoff();
        Duration max = properties.getDeterministicFailureMaxBackoff();
        // initial * 2^(n-1)，封顶 max；防止 failures 很大时 long 溢出
        long shifts = Math.min(failures - 1, 40);
        long millis = initial.toMillis() << shifts;
        if (millis <= 0) {
            return max;
        }
        Duration candidate = Duration.ofMillis(millis);
        return candidate.compareTo(max) > 0 ? max : candidate;
    }

    private static final class Backoff {

        final AtomicInteger failures;
        final Instant lastFailedAt;

        Backoff(int failures, Instant lastFailedAt) {
            this.failures = new AtomicInteger(failures);
            this.lastFailedAt = lastFailedAt;
        }
    }
}
