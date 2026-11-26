package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.util.Collections;
import java.util.List;

/**
 * Oracle 单事务注册结果（代码设计 7.4 / 7.5）。complete 仅当事务内
 * 全部 ensure 与完整性验证通过；任何不确定情况都抛异常回滚而非返回不完整。
 */
@Value
public class RegistrationResult {

    boolean complete;

    /** 计划应有的 Series 数（GENERALSERIES 全部 DWD 行口径） */
    int expectedSeriesCount;

    /** 计划应有的影像数 */
    int expectedImageCount;

    /** 事务结束时已确认存在（含幂等命中）的 Series 数 */
    int confirmedSeriesCount;

    /** 事务结束时已确认存在（含幂等命中）的影像数 */
    int confirmedImageCount;

    /**
     * claimed-elsewhere 认领的 SOP 集（v3.68 uk 认领证据批）：影像行在
     * Oracle 已挂他检查系列、按认领跳过插入的行——编排补记认领台账供
     * 验证面按认领口径核对（不进本检查期望面）。非认领轮恒空。
     * 启用 reuseExistingRegistration 时包含所有经三表证据复用的既有 SOP。
     */
    List<String> claimedSopInstanceUids;

    public static RegistrationResult complete(int expectedSeriesCount, int expectedImageCount,
                                              int confirmedSeriesCount, int confirmedImageCount) {
        return new RegistrationResult(true, expectedSeriesCount, expectedImageCount,
                confirmedSeriesCount, confirmedImageCount, Collections.<String>emptyList());
    }

    public static RegistrationResult complete(int expectedSeriesCount, int expectedImageCount,
                                              int confirmedSeriesCount, int confirmedImageCount,
                                              List<String> claimedSopInstanceUids) {
        return new RegistrationResult(true, expectedSeriesCount, expectedImageCount,
                confirmedSeriesCount, confirmedImageCount,
                claimedSopInstanceUids == null
                        ? Collections.<String>emptyList() : claimedSopInstanceUids);
    }

    public boolean isComplete() {
        return complete;
    }
}
