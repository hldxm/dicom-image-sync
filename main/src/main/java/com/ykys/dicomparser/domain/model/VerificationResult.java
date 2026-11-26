package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.util.Collections;
import java.util.List;

/**
 * 一次可见性验证的结果（代码设计 12 章）：passed 只影响告警、指标与
 * 检查备注（dcm_parse_msg 固定前缀，复核通过自愈），绝不回退状态 3。
 * failures 为简短中文事实描述，
 * 不含患者姓名/患者 ID/完整 UID 集——明细靠 reportId 关联日志。
 */
@Value
public class VerificationResult {

    boolean passed;

    /** 声明等级（调用方传入，未降级执行） */
    VerificationLevel declaredLevel;

    /** 实际执行等级（VIEWER 无探针时降为 FILE） */
    VerificationLevel executedLevel;

    String reportId;

    /** 未通过的事实清单（空 = 通过） */
    List<String> failures;

    /** 非失败性说明（如 VIEWER 探针未接入） */
    List<String> notes;

    int checkedSeries;

    int checkedImages;

    public static VerificationResult pass(VerificationLevel declared, VerificationLevel executed,
                                          String reportId, List<String> notes,
                                          int checkedSeries, int checkedImages) {
        return new VerificationResult(true, declared, executed, reportId,
                Collections.<String>emptyList(), notes == null
                        ? Collections.<String>emptyList() : notes,
                checkedSeries, checkedImages);
    }

    public static VerificationResult fail(VerificationLevel declared, VerificationLevel executed,
                                          String reportId, List<String> failures,
                                          int checkedSeries, int checkedImages) {
        return new VerificationResult(false, declared, executed, reportId,
                failures == null ? Collections.<String>emptyList() : failures,
                Collections.<String>emptyList(), checkedSeries, checkedImages);
    }
}
