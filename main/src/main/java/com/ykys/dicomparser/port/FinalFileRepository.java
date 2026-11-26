package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.FinalFileDecision;

import java.nio.file.Path;

/**
 * 最终文件检查端口（代码设计 5.3）。
 * inspect 只读取并判定，不写最终目录：CREATE_NEW / REUSE_IDENTICAL / DataConflictException。
 */
public interface FinalFileRepository {

    /**
     * @param readyFile     暂存成品（用于复核暂存哈希）
     * @param stagedSha256  暂存成品已计算的 SHA-256
     * @param finalPath     目标最终路径
     */
    FinalFileDecision inspect(Path readyFile, String stagedSha256, Path finalPath);

    boolean isReadableRegularFile(Path finalPath);
}
