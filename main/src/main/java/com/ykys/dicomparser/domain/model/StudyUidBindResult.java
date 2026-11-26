package com.ykys.dicomparser.domain.model;

/**
 * bindStudyUid（首个文件解析成功后绑定 Study UID）的结果（代码设计 6.8/8.2）。
 * 只允许首绑成功；已有不同 UID = 目录内文件归属不一致的冲突证据。
 */
public enum StudyUidBindResult {

    /** 绑定成功（原值为空） */
    BOUND,

    /** 已有相同 UID：幂等命中，无需再写 */
    ALREADY_PRESENT,

    /** 已有不同 UID：目录内 Study UID 不一致，调用方按冲突处理（QUARANTINED 路径） */
    CONFLICT,

    /**
     * 同院另一目录已绑定相同 UID：被 uk_hospital_study_uid 唯一键挡下（PR-V6a，§21 #26），
     * 后到 job 按归属冲突处理（QUARANTINED 路径）。
     */
    CROSS_JOB_CONFLICT,

    /** 行不存在 */
    NOT_FOUND
}
