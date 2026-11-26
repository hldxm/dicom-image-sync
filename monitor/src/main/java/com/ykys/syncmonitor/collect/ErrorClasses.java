package com.ykys.syncmonitor.collect;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内部失败分类 → 运维展示名（20261014 统一口径：失败＝下载/解析面）。
 * 固定域已按写侧核对：主服务 ProcessingFailure.Kind 可见六类（TRANSFER_FAILED /
 * PARSE_FAILED / DETERMINISTIC_INVALID / BLANK_SOP_UID / SERIES_UID_INVALID /
 * UNATTRIBUTED）加 SOURCE_VANISHED（源端已删，单独分桶可下钻），经
 * markFailedArtifacts 写入 sync_artifact.error_class，不列任何表里读不出来
 * 的分类；NULL 与写侧防御值 UNKNOWN 归并为「未知」，未知为动态选项、仅在
 * 实际存在此类行时出现。
 * 注册侧失败类（UK_CLAIMED / ATTRIBUTION_CONFLICT）不进本域：文件本体已
 * 同步、登记侧裁决不体现在 monitor（见 FailureFacets.OWNERSHIP_SIDE，类名
 * 不配展示名＝连下拉都不可选）。
 * UNATTRIBUTED：归属不明且无在库证据（image360 无该 SOP 成功行＝文件本体
 * 可能未同步）——文件侧真缺口、进失败明细。
 */
public final class ErrorClasses {

    private static final Map<String, String> MAPPING = new LinkedHashMap<String, String>();

    static {
        MAPPING.put("TRANSFER_FAILED", "传输失败");
        MAPPING.put("PARSE_FAILED", "解析失败");
        MAPPING.put("DETERMINISTIC_INVALID", "文件损坏（确定性）");
        MAPPING.put("BLANK_SOP_UID", "数据缺陷（SOP标识缺失）");
        MAPPING.put("SERIES_UID_INVALID", "数据缺陷（序列标识非法）");
        MAPPING.put("UNATTRIBUTED", "归属不明（文件可能未同步）");
        MAPPING.put("SOURCE_VANISHED", "源端已删");
    }

    private ErrorClasses() { }

    public static String displayName(String errorClass) {
        if (errorClass == null || "UNKNOWN".equals(errorClass)) {
            return "未知";
        }
        String name = MAPPING.get(errorClass);
        return name != null ? name : errorClass;
    }

    /** 运维展示名 → 内部失败分类（失败明细页筛选参数反查；未命中按原样返回）。 */
    public static String classOf(String displayName) {
        if (displayName == null) {
            return null;
        }
        for (Map.Entry<String, String> e : MAPPING.entrySet()) {
            if (e.getValue().equals(displayName)) {
                return e.getKey();
            }
        }
        return displayName;
    }

    /** 全量展示名（失败明细筛选下拉用固定分类域，替代大表 DISTINCT 扫描）。 */
    public static List<String> displayNames() {
        return new ArrayList<String>(MAPPING.values());
    }
}
