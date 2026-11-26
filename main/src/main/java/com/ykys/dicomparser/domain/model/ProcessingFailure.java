package com.ykys.dicomparser.domain.model;

import lombok.Value;

/**
 * 暂存处理失败（代码设计 4.3）。内部代码分类，只用于分支、日志、指标与
 * image360 失败边界判定，绝不直接投影成新的 dcm_parse_status（9.1 冻结口径）。
 */
@Value
public class ProcessingFailure {

    Kind kind;

    String detail;

    public enum Kind {
        /** 下载/搬运失败——只允许写 transport_status=-1 */
        TRANSFER_FAILED,
        /** 已开始 DICOM 解析但失败——transport=1, parse=-1 */
        PARSE_FAILED,
        /** 超限/Zip Slip/复读失败等确定性硬失败 */
        DETERMINISTIC_INVALID,
        /** 文件可读且按兼容规则确认 SOP UID 为空（-22 候选，由编排投影状态） */
        BLANK_SOP_UID,
        /** 文件可读但 Series UID 确定性非法（v6 UNPARSEABLE 候选，6.2） */
        SERIES_UID_INVALID,
        /** 归属冲突：实际/隐含 Series UID 无法唯一归属到候选（6.3，保持观察并告警） */
        ATTRIBUTION_CONFLICT
    }
}
