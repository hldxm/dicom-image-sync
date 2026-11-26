package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.FinalPathContentConflictException;
import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.domain.model.FinalFileDecision;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/**
 * 最终文件冲突判定（代码设计 5.3 / 6.7 发布步骤 2、5）：
 * 目标不存在 → CREATE_NEW；目标存在且重算 SHA-256 相同 → REUSE_IDENTICAL；
 * 目标存在但哈希不同 → FinalPathContentConflictException（子类，计划期可按
 * 无主残骸吸收，2026-09-24）；目标不可读无法证明相同 → DataConflictException。
 * 两类都整批发布前阻断。
 * 目标为 0 字节空残骸（哈希=空文件指纹）例外：无内容可损失，视同路径空闲按 CREATE_NEW
 * 放行，发布器在竞态分支复核同一判据后删除空目录项重建——两道防线同判据不漂移。
 * 暂存成品自身为 0 字节（空文件指纹）是下载侧完整性缺陷，直接拒绝进入发布判定。
 * 任何场景不得仅凭路径和大小认定两份文件内容相同，绝不覆盖既有最终文件（空残骸除外）。
 */
@Component
public class FinalFileConflictPolicy {

    public FinalFileDecision decide(Path finalPath, String stagedSha256,
                                    boolean targetExists, String targetSha256) {
        if (stagedSha256 == null || stagedSha256.isEmpty()) {
            throw new IllegalArgumentException("暂存成品哈希缺失，不得进入发布判定: " + finalPath);
        }
        if (IntegrityDigest.SHA256_OF_EMPTY.equals(stagedSha256)) {
            throw new IllegalArgumentException("暂存成品为 0 字节，不得进入发布判定: " + finalPath);
        }
        if (!targetExists) {
            return new FinalFileDecision(FinalFileDecision.Type.CREATE_NEW, finalPath, stagedSha256, null);
        }
        if (targetSha256 == null || !targetSha256.equals(stagedSha256)) {
            if (IntegrityDigest.SHA256_OF_EMPTY.equals(targetSha256)) {
                return new FinalFileDecision(FinalFileDecision.Type.CREATE_NEW,
                        finalPath, stagedSha256, null);
            }
            if (targetSha256 == null) {
                throw new DataConflictException("最终路径已存在且内容不可证（不可读或非普通文件）: "
                        + finalPath);
            }
            throw new FinalPathContentConflictException("最终路径已存在不同内容: " + finalPath
                    + " 暂存 " + stagedSha256 + " 目标 " + targetSha256);
        }
        return new FinalFileDecision(FinalFileDecision.Type.REUSE_IDENTICAL,
                finalPath, stagedSha256, targetSha256);
    }
}
