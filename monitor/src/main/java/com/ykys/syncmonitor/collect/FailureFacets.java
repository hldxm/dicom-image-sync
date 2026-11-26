package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.FailuresData;
import com.ykys.syncmonitor.config.MonitorProperties;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 一次医院 × 原因聚合同时提供总数和两组筛选项，不按下拉选项逐个查库。 */
final class FailureFacets {

    /** 登记侧失败类（20261014 统一口径：注册失败不进 monitor）：文件本体已同步——
     *  UK_CLAIMED=认领方作业已发布（与 sync_uk_claim 认领台账同事务落款，父作业
     *  按认领完成收口）、ATTRIBUTION_CONFLICT=文件归属另一检查（同检查另目录的
     *  作业同步）。完全不可见：不计失败存量、院计数、合计与原因下拉，也不提供
     *  下钻（注册侧裁决不属于监控失败面） */
    static final Set<String> OWNERSHIP_SIDE =
            new HashSet<>(Arrays.asList("UK_CLAIMED", "ATTRIBUTION_CONFLICT"));

    /** 源端已删类（下载面非缺陷）：医院在下载完成前删除了源文件——非系统失败，
     *  不计失败存量、院计数与合计；原因下拉单列计数、显式选该原因可下钻查看
     *  （DB 行保持原样：文件回到源端时按该落款自动复位重下，行是复位锚点） */
    static final Set<String> VANISHED_SIDE =
            new HashSet<>(Arrays.asList("SOURCE_VANISHED"));

    /** SQL 侧同口径排除片段（容忍 NULL/UNKNOWN——未知类不属于登记侧/源删侧） */
    static final String EXCLUDE_SQL =
            " AND (a.error_class IS NULL OR a.error_class NOT IN ('UK_CLAIMED','ATTRIBUTION_CONFLICT','SOURCE_VANISHED'))";

    static final class Bucket {
        final String hospital;
        final String errorClass;
        final long count;

        Bucket(String hospital, String errorClass, long count) {
            this.hospital = hospital;
            this.errorClass = errorClass;
            this.count = count;
        }
    }

    static void apply(FailuresData data, List<MonitorProperties.Hospital> hospitals,
                      List<Bucket> buckets, String hospital, String reason) {
        Map<String, String> displayCodes = new LinkedHashMap<>();
        Map<String, FailuresData.FilterCount> byHospital = new LinkedHashMap<>();
        Map<String, FailuresData.FilterCount> byReason = new LinkedHashMap<>();
        for (MonitorProperties.Hospital h : hospitals) {
            byHospital.put(h.getCode(), new FailuresData.FilterCount(h.getCode(), h.getName()));
            for (String code : h.ledgerCodes()) { displayCodes.put(code, h.getCode()); }
        }
        for (String label : ErrorClasses.displayNames()) {
            byReason.put(label, new FailuresData.FilterCount(label, label));
        }
        // 显式下钻源端已删＝回原口径（合计/院计数/明细都不再剔除）；
        // 登记侧失败类完全不可见（任何筛选项与下钻都不出现）
        boolean rawVanishedDrill = reason != null && !reason.isEmpty()
                && VANISHED_SIDE.contains(ErrorClasses.classOf(reason));
        long total = 0;
        for (Bucket bucket : buckets) {
            if (OWNERSHIP_SIDE.contains(bucket.errorClass)) { continue; }
            String code = displayCodes.getOrDefault(bucket.hospital, bucket.hospital);
            String label = ErrorClasses.displayName(bucket.errorClass);
            boolean vanished = !rawVanishedDrill && VANISHED_SIDE.contains(bucket.errorClass);
            if (!vanished) {
                byHospital.computeIfAbsent(code, key -> new FailuresData.FilterCount(key, key)).count += bucket.count;
            }
            FailuresData.FilterCount reasonCount = byReason.computeIfAbsent(label,
                    key -> new FailuresData.FilterCount(key, key));
            if (hospital != null && !hospital.isEmpty() && !hospital.equals(code)) { continue; }
            reasonCount.count += bucket.count;
            if (!vanished
                    && (reason == null || reason.isEmpty() || label.equals(ErrorClasses.displayName(ErrorClasses.classOf(reason))))) {
                total += bucket.count;
            }
        }
        data.total = total;
        data.hospitalCounts = new ArrayList<>(byHospital.values());
        data.reasonCounts = new ArrayList<>(byReason.values());
        data.reasons = new ArrayList<>(byReason.keySet());
    }
}
