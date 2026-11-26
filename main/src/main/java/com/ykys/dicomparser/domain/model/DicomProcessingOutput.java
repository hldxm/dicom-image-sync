package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.nio.file.Path;
import java.util.List;

/**
 * DICOM 处理输出（代码设计 5.4 / 6.8.8 / 4.7 血缘）。
 * 三类结局必须可区分：
 * 1. parseSucceeded=false —— 读取或解压未成功，无法确定 UID 是否真实为空，保持 0；
 * 2. parseSucceeded=true 且 SOP UID 为空 —— 文件可正常读取且确认 UID 为空，-22 候选；
 * 3. parseSucceeded=true 且 UID 齐全 —— 进入归属与发布判定（违例由调用方用
 *    DicomValidationPolicy 判定，不在处理器内投影状态）。
 *
 * <p>v6 检查/Series 级头（4.7 Oracle 行集血缘）随输出携带：studyTags 用于
 * 检查级聚合（sync_job 列），seriesTags（ftpCode 空）由调用方补端点码成归属行。
 * 解析失败时两者为 null。
 */
@Value
public class DicomProcessingOutput {

    boolean parseSucceeded;

    /** 读取/解压失败原因（仅 parseSucceeded=false 时有值，进入结构化日志） */
    String failureReason;

    ParsedDicomMetadata metadata;

    /** 规范化成品（任务私有暂存区内）；解析失败时为 null */
    Path normalizedFile;

    /** 成品重新打开复读且三个 UID 与首次解析一致（6.8.10） */
    boolean readbackVerified;

    /** 过程性提示（字符集本地化等），不构成失败 */
    List<String> notes;

    /** 检查级 DICOM 头（4.7 GENERALSTUDY 血缘）；解析失败时为 null */
    ParsedStudyMetadata studyTags;

    /** Series 级 DICOM 头（4.7 GENERALSERIES 血缘，ftpCode 空）；解析失败时为 null */
    ParsedSeriesMetadata seriesTags;
}
