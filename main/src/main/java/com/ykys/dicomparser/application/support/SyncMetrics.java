package com.ykys.dicomparser.application.support;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 进程内指标（代码设计 13.2 一期）：以现有日志体系暴露，不新建业务表、
 * 不引入监控依赖。计数器名与标签按设计清单命名（sync_*_total 等），
 * 报告由 MetricsReporter 周期输出；进程重启归零——长期统计由运维从
 * 日志采集侧聚合，本组件只承载进程内增量。
 */
@Component
public class SyncMetrics {

    private final ConcurrentHashMap<String, LongAdder> counters = new ConcurrentHashMap<String, LongAdder>();

    /** 计数 +1：labels 形如 "hospital=xxx2","outcome=success" */
    public void increment(String metric, String... labels) {
        add(metric, 1L, labels);
    }

    /** 计数 +delta（字节数等）；delta < 0 忽略 */
    public void add(String metric, long delta, String... labels) {
        if (delta < 0) {
            return;
        }
        counters.computeIfAbsent(key(metric, labels), k -> new LongAdder()).add(delta);
    }

    /** 当前快照（键规范化排序，报告与测试共用） */
    public Map<String, Long> snapshot() {
        Map<String, Long> snapshot = new LinkedHashMap<String, Long>();
        for (Map.Entry<String, LongAdder> entry : counters.entrySet()) {
            snapshot.put(entry.getKey(), entry.getKey().isEmpty()
                    ? 0L : entry.getValue().sum());
        }
        return snapshot;
    }

    /** 规范键：name{k1=v1, k2=v2}，标签按字典序稳定输出（", " 分隔便于日志阅读） */
    private static String key(String metric, String... labels) {
        if (labels == null || labels.length == 0) {
            return metric;
        }
        StringBuilder sb = new StringBuilder(metric == null ? "" : metric)
                .append('{');
        String[] sorted = labels.clone();
        java.util.Arrays.sort(sorted);
        for (int i = 0; i < sorted.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(sorted[i]);
        }
        return sb.append('}').toString();
    }
}
