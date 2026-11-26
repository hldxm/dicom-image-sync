package com.ykys.dicomparser.application.support;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 源端静默观察登记（代码设计 6.2）：按作业键保存规范化快照摘要与首次观察时间。
 * 摘要变化即替换观察起点；JVM 重启后归零重新观察；窗口跨调度实现，
 * 禁止占用工作线程 sleep 等待。进程内组件，不新增任何持久化。
 */
@Component
public class SourceObservationRegistry {

    private final Map<String, Observation> observations = new ConcurrentHashMap<>();

    /**
     * 记录一次观察：摘要相同则保留首次观察时间，摘要变化则重置起点。
     */
    public Observation recordObservation(String key, String digest, Instant now) {
        Observation updated = observations.compute(key, (k, existing) -> {
            if (existing != null && existing.digest.equals(digest)) {
                return new Observation(digest, existing.firstObservedAt, now);
            }
            return new Observation(digest, now, now);
        });
        return updated;
    }

    public Optional<Observation> current(String key) {
        return Optional.ofNullable(observations.get(key));
    }

    public void clear(String key) {
        observations.remove(key);
    }

    public int purgeExpired(Instant cutoff) {
        int removed = 0;
        for (Map.Entry<String, Observation> entry : observations.entrySet()) {
            if (entry.getValue().lastObservedAt.isBefore(cutoff)) {
                if (observations.remove(entry.getKey(), entry.getValue())) {
                    removed++;
                }
            }
        }
        return removed;
    }

    @lombok.Value
    public static class Observation {

        String digest;

        Instant firstObservedAt;

        Instant lastObservedAt;
    }
}
