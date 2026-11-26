package com.ykys.dicomparser.domain.model;

import lombok.AllArgsConstructor;
import lombok.Value;

import java.util.Date;

/**
 * v6 Series 归属行（代码设计 6.3 / 4.7 GENERALSERIES 血缘）：
 * 归属判定完全基于本目录已解析内容，不再有 DWD 预建候选。
 * image360 行身份（seriesInstanceUid/ftpCode）与最终路径推导使用它；
 * 文件级元数据永远取 ParsedDicomMetadata（文件头）。
 * Series 级字段（4.7）取该 UID 首文件值，同 UID 后续文件字段冲突
 * （双方非空且不同）由 SeriesCandidateIndex 首见保留 WARN 观测
 * （2026-09-20 提速批；端点码不一致或 UID 缺失仍拒绝登记）；
 * 发布事务内随 image360 落 sync_series，注册计划据此组装 Oracle 行。
 */
@Value
@AllArgsConstructor
public class ParsedSeriesMetadata {

    /** 文件内实际 SeriesInstanceUID（解析成功后登记） */
    String seriesInstanceUid;

    /** 端点码（来自 Profile discovery 配置，一目录一端点） */
    String ftpCode;

    // ===== Series 级 DICOM 头（4.7 GENERALSERIES 插入列血缘）=====

    /** (0008,0060) */
    String modality;

    /** (0020,0011)；Oracle 列为字符型（旧契约），保持 String 不做数值化 */
    String seriesNumber;

    /** (0008,0021) */
    Date seriesDate;

    /** (0008,0031) */
    String seriesTime;

    /** (0008,103E) */
    String seriesDescription;

    /** (0018,5100) */
    String patientPosition;

    /** (0018,1030) */
    String protocolName;

    /** (0008,1050) */
    String performingPhysiciansName;

    /** (0008,1072) */
    String operatorsName;

    /** (0018,0015) */
    String bodyPartExamined;

    /** (0020,0060) */
    String laterality;

    /** (0018,0088) SpacingBetweenSlices */
    String slicesSpacing;

    /** (0008,0080) */
    String institutionName;

    /** 归属登记用的紧凑构造（Series 级字段缺失，容忍旧调用方/测试夹具） */
    public ParsedSeriesMetadata(String seriesInstanceUid, String ftpCode) {
        this(seriesInstanceUid, ftpCode, null, null, null, null, null, null,
                null, null, null, null, null, null, null);
    }

    /** 解析器产出（ftpCode 为空）补端点码成归属行；其余字段原样保留 */
    public ParsedSeriesMetadata withFtpCode(String ftpCode) {
        return new ParsedSeriesMetadata(seriesInstanceUid, ftpCode, modality,
                seriesNumber, seriesDate, seriesTime, seriesDescription, patientPosition,
                protocolName, performingPhysiciansName, operatorsName, bodyPartExamined,
                laterality, slicesSpacing, institutionName);
    }

    /** 行 UID 权威改写（存量接管，2026-09-22）：Series UID 以 image360 行集
     *  为准——旧链行是 DWD/工具A 归属 ID 空间（第 3 段恒换字面量 933），与
     *  文件内设备 UID 属两套编号，比对/换算都不可行；其余解析字段原样保留 */
    public ParsedSeriesMetadata withSeriesInstanceUid(String seriesInstanceUid) {
        return new ParsedSeriesMetadata(seriesInstanceUid, ftpCode, modality,
                seriesNumber, seriesDate, seriesTime, seriesDescription, patientPosition,
                protocolName, performingPhysiciansName, operatorsName, bodyPartExamined,
                laterality, slicesSpacing, institutionName);
    }
}
