package com.ykys.dicomparser.application.support;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内通用观察骨架（代码设计 3.2）：按观察类型隔离键空间、窗口与重置规则，
 * 供 DwdMissingObservationRegistry / RetryConditionObservationRegistry 等语义视图共用；
 * 不同类型的计数与清除互不污染。
 *
 * <p>生命周期规则（代码设计 3.2 末段）：
 * 检查成功放行或写入任一终态后，立即删除该检查的全部观察记录；
 * 领取/扫描时核对记录的适用状态，与数据库当前状态不符（含人工改 0/2 重抽）一律丢弃重新累计；
 * 按最长观察窗口的安全倍数做过期清理，防止记录无限增长。JVM 重启归零是兜底。
 * 本类不做任何持久化——一期零新增持久化执行态。
 */
@org.springframework.stereotype.Component
public final class ObservationRegistry {

    /** 观察类型：键空间与语义互相隔离 */
    public enum Type {
        /** DWD Series 连续缺失（下载侧，适用状态 0） */
        DWD_MISSING_SERIES,
        /** DWD Study 连续缺失（注册侧，适用状态 2） */
        DWD_MISSING_STUDY,
        /** 应有影像的 Series 持续缺图（注册侧，适用状态 2） */
        PARTIAL_SERIES_MISSING,
        /** 源端持续空目录（适用状态 0） */
        EMPTY_SOURCE,
        /** FTP 端点持续故障（按端点而非检查计数） */
        FTP_OUTAGE,
        /** 前后快照持续不一致（适用状态 0） */
        SOURCE_UNSTABLE
    }

    /** 一次观察累计：连续次数与首末观察时间 */
    public static final class Observation {
        private final int count;
        private final Instant firstSeen;
        private final Instant lastSeen;

        public Observation(int count, Instant firstSeen, Instant lastSeen) {
            this.count = count;
            this.firstSeen = firstSeen;
            this.lastSeen = lastSeen;
        }

        public int count() {
            return count;
        }

        public Instant firstSeen() {
            return firstSeen;
        }

        public Instant lastSeen() {
            return lastSeen;
        }

        /** 首末观察跨度 */
        public Duration span() {
            return Duration.between(firstSeen, lastSeen);
        }
    }

    private static final class Record {
        private final int applicableStatus;
        private Instant firstSeen;
        private Instant lastSeen;
        private int count;

        Record(int applicableStatus, Instant now) {
            this.applicableStatus = applicableStatus;
            this.firstSeen = now;
            this.lastSeen = now;
            this.count = 1;
        }
    }

    private final Map<Type, ConcurrentHashMap<String, Record>> byType = new EnumMap<>(Type.class);

    public ObservationRegistry() {
        for (Type type : Type.values()) {
            byType.put(type, new ConcurrentHashMap<String, Record>());
        }
    }

    /** 记一次成功观察，返回累计状态 */
    public Observation record(Type type, String scopeKey, Instant now, int applicableStatus) {
        ConcurrentHashMap<String, Record> records = byType.get(type);
        Record observed = records.compute(scopeKey, (k, r) -> {
            if (r == null || r.applicableStatus != applicableStatus) {
                // 新观察或适用状态变化（人工改状态重抽）：重新累计
                return new Record(applicableStatus, now);
            }
            r.count++;
            r.lastSeen = now;
            return r;
        });
        return new Observation(observed.count, observed.firstSeen, observed.lastSeen);
    }

    /** 当前累计（不新增计数） */
    public Optional<Observation> current(Type type, String scopeKey) {
        Record r = byType.get(type).get(scopeKey);
        return r == null ? Optional.<Observation>empty()
                : Optional.of(new Observation(r.count, r.firstSeen, r.lastSeen));
    }

    /** 清除该类型该键的观察（如任一成功非空结果清除缺失观察） */
    public void clear(Type type, String scopeKey) {
        byType.get(type).remove(scopeKey);
    }

    /** 检查进入终态（3/-11/-21/-22/-31/-40/-41）：删除该检查全部类型的观察 */
    public void clearAllFor(String scopeKey) {
        for (ConcurrentHashMap<String, Record> records : byType.values()) {
            records.remove(scopeKey);
        }
    }

    /**
     * 领取/扫描时核对适用状态：该键任一记录的适用状态与数据库当前状态不符，丢弃重新累计。
     * 返回是否仍存在有效记录。
     */
    public boolean verifyApplicable(String scopeKey, int currentStatus) {
        boolean anyLeft = false;
        for (ConcurrentHashMap<String, Record> records : byType.values()) {
            Record r = records.get(scopeKey);
            if (r != null) {
                if (r.applicableStatus != currentStatus) {
                    records.remove(scopeKey);
                } else {
                    anyLeft = true;
                }
            }
        }
        return anyLeft;
    }

    /** 过期清理：最后观察时间早于 cutoff 的记录删除，返回清理条数 */
    public int purgeExpired(Instant cutoff) {
        int removed = 0;
        for (ConcurrentHashMap<String, Record> records : byType.values()) {
            for (Map.Entry<String, Record> e : records.entrySet()) {
                if (e.getValue().lastSeen.isBefore(cutoff)) {
                    if (records.remove(e.getKey(), e.getValue())) {
                        removed++;
                    }
                }
            }
        }
        return removed;
    }
}
