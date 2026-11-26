package com.ykys.dicomparser.domain.model;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一条检查级台账（sync_job 行的领域视图，代码设计 4.6/8.2）。
 * 字段与 DDL 一一对应；由 SyncJobMapper 查询直接映射。
 */
@Data
public class SyncJob {

    private Long id;

    private String hospitalCode;

    /** Empty identifies the original source; never rename a configured source id. */
    private String sourceId = "";
    private Long canonicalJobId;

    /** FTP 检查目录（相对医院根，口径逐院冻结）；与 hospitalCode 构成唯一键 */
    private String remoteStudyRoot;

    /** 首个文件解析成功后绑定（bindStudyUid） */
    private String studyInstanceUid;

    private String state;

    /** 静默窗口锚点：最后一次确认源端无新增文件（注册段领取条件，7.2） */
    private LocalDateTime stableSince;

    private String claimToken;

    private LocalDateTime claimExpiresAt;

    /** keepAndExplain 短消息（脱敏中文） */
    private String message;

    private Integer observeCount;

    private Integer ftpFailureCount;

    private Integer emptyObservationCount;

    private Integer sourceMissingCount;

    /** sourceMissingCount 的证据对象标识：当前缺失集合的指纹（排序路径 SHA-256 hex）；同集连续计数、集合变化重置（审 F2） */
    private String sourceMissingFingerprint;

    private Integer parseFailureCount;

    /** 注册后只读验证备注；复核通过自动清除（12 章） */
    private String verifyRemark;

    // ===== 检查级 DICOM 元数据（PR-V4，4.7 GENERALSTUDY 血缘）=====

    private String patientId;

    /** null 时注册按旧契约以时间戳占位（4.7 复刻） */
    private String patientName;

    private java.util.Date patientBirthDate;

    private String patientSex;

    private String patientAge;

    private java.util.Date studyDate;

    /** null/空时注册按旧契约写 00:00:00（4.7 复刻） */
    private String studyTime;

    private String accessionNumber;

    private String referringPhysiciansName;

    private String studyDescription;

    private String studyId;

    private LocalDateTime firstSeenAt;

    private LocalDateTime lastStateChangedAt;

    private LocalDateTime registeredAt;

    public SyncJobState stateEnum() {
        return state == null ? null : SyncJobState.parse(state);
    }
}
