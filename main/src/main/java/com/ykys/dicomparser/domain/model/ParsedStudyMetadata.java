package com.ykys.dicomparser.domain.model;

import lombok.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Date;

/**
 * 检查级 DICOM 元数据（代码设计 4.7 GENERALSTUDY 血缘，v6 PR-V4）。
 * DWD Study 退役后，Oracle Study 行的患者/检查字段直接取自本系统解析的
 * DICOM 头：检查内首文件值建立，后续文件冲突按首见保留（WARN 观测，
 * 2026-09-28 QUAR 裁决批旧链对齐——原拒绝任取整批回滚，设备字段漂移
 * 是现网复发形态）。发布事务内聚合落 sync_job 检查级列，
 * 注册计划工厂只读台账——不回读文件、不依赖任何外部中转表。
 */
@Value
public class ParsedStudyMetadata {

    private static final Logger log =
            LoggerFactory.getLogger(ParsedStudyMetadata.class);

    /** (0010,0020) */
    String patientId;

    /** (0010,0010)；null 时注册按旧契约以时间戳占位（4.7 复刻） */
    String patientName;

    /** (0010,0030) */
    Date patientBirthDate;

    /** (0010,0040) */
    String patientSex;

    /** (0010,1010) */
    String patientAge;

    /** (0008,0020) */
    Date studyDate;

    /** (0008,0030)；null/空时注册按旧契约写 00:00:00（4.7 复刻） */
    String studyTime;

    /** (0008,0050) */
    String accessionNumber;

    /** (0008,0090) */
    String referringPhysiciansName;

    /** (0008,1030) */
    String studyDescription;

    /** (0020,0010) */
    String studyId;

    /**
     * 聚合吸收后续文件的检查级字段：null/空不覆盖既有值（首文件缺失时
     * 允许后续文件补齐，最大化行集完整度）；双方非空且不同按首见保留
     * （WARN 观测，2026-09-28 QUAR 裁决批旧链对齐）——原实现抛
     * DataConflictException 整批回滚，xxx5 实测设备字段漂移（StudyTime
     * 秒位乱码/PatientBirthDate 变体）复发不停，370 笔检查影像被挡在
     * 发布事务外零行落库；Series 级字段 2026-09-20 提速批已同款首见
     * 保留。检查身份判据不在这些字段（Study UID 一致性由批内多 Study
     * 门禁/首绑唯一键/锚定独立把守），告警不带字段值（患者数据脱敏）。
     * 日期按毫秒值比较（解析层不产时分秒以下精度）。
     */
    public ParsedStudyMetadata absorb(ParsedStudyMetadata later) {
        if (later == null) {
            return this;
        }
        return new ParsedStudyMetadata(
                absorbField(patientId, later.patientId, "PatientID"),
                absorbField(patientName, later.patientName, "PatientName"),
                absorbDate(patientBirthDate, later.patientBirthDate, "PatientBirthDate"),
                absorbField(patientSex, later.patientSex, "PatientSex"),
                absorbField(patientAge, later.patientAge, "PatientAge"),
                absorbDate(studyDate, later.studyDate, "StudyDate"),
                absorbField(studyTime, later.studyTime, "StudyTime"),
                absorbField(accessionNumber, later.accessionNumber, "AccessionNumber"),
                absorbField(referringPhysiciansName, later.referringPhysiciansName,
                        "ReferringPhysiciansName"),
                absorbField(studyDescription, later.studyDescription, "StudyDescription"),
                absorbField(studyId, later.studyId, "StudyID"));
    }

    private static String absorbField(String current, String incoming, String tagName) {
        if (incoming == null || incoming.trim().isEmpty()) {
            return current;
        }
        if (current != null && !current.equals(incoming)) {
            log.warn("同检查字段冲突，首见保留（旧链对齐）: 字段={}", tagName);
            return current;
        }
        return incoming;
    }

    private static Date absorbDate(Date current, Date incoming, String tagName) {
        if (incoming == null) {
            return current;
        }
        if (current != null && current.getTime() != incoming.getTime()) {
            log.warn("同检查字段冲突，首见保留（旧链对齐）: 字段={}", tagName);
            return current;
        }
        return incoming;
    }

    /** 全字段空值判断：非 DICOM 载荷不产生检查级聚合 */
    public boolean isBlank() {
        return patientId == null && patientName == null && patientBirthDate == null
                && patientSex == null && patientAge == null && studyDate == null
                && studyTime == null && accessionNumber == null
                && referringPhysiciansName == null && studyDescription == null
                && studyId == null;
    }
}
