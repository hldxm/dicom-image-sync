package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.nio.file.Path;

/**
 * 暂存处理结果（代码设计 4.3 冻结形状 + attributedSeries 补充，v6 6.3）。
 * readyPath 始终是本次任务私有工作区中的成品；intendedFinalPath 是尚未发布的
 * 现有契约路径。attributedSeries 是归属判定（6.3）已确认的 Series——
 * v6 归属源=同目录已解析内容（ParsedSeriesMetadata），不再有 DWD 候选；
 * image360 的 seriesInstanceUid/ftpCode 与最终路径生成都依赖它，归属未确认的
 * 暂存结果不得进入发布计划。
 */
@Value
@lombok.AllArgsConstructor
public class StagedFileResult {

    /** Non-null only after MultiSourceIdentityService has verified/reserved the identity. */
    ImageIdentity imageIdentity;

    public StagedFileResult(RemoteFileSnapshot source, FileCategory category, boolean transferSucceeded,
            boolean parseSucceeded, Path readyPath, Path intendedFinalPath, long stagedSize,
            String stagedSha256, ParsedDicomMetadata dicom, ParsedStudyMetadata studyTags,
            ProcessingFailure failure, ParsedSeriesMetadata attributedSeries) {
        this(null, source, category, transferSucceeded, parseSucceeded, readyPath, intendedFinalPath,
                stagedSize, stagedSha256, dicom, studyTags, failure, attributedSeries);
    }

    RemoteFileSnapshot source;

    FileCategory category;

    boolean transferSucceeded;

    boolean parseSucceeded;

    Path readyPath;

    Path intendedFinalPath;

    long stagedSize;

    String stagedSha256;

    ParsedDicomMetadata dicom;

    /** 检查级头（4.7）：仅干净成功的 DICOM 携带，发布事务聚合落 sync_job 列 */
    ParsedStudyMetadata studyTags;

    ProcessingFailure failure;

    ParsedSeriesMetadata attributedSeries;
}
