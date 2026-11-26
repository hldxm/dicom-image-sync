package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.util.List;

/**
 * 最终文件发布计划（代码设计 4.3）：决策在暂存区算 SHA-256 后生成，
 * 冲突（同路径不同哈希）在计划期即抛 DataConflictException，绝不带冲突进入发布。
 */
@Value
public class FilePublicationPlan {

    StudyJobKey jobKey;

    List<StagedFileResult> stagedFiles;

    /** CREATE_NEW 或 REUSE_IDENTICAL，与 stagedFiles 按 finalPath 对应 */
    List<FinalFileDecision> decisions;
}
