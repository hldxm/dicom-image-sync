package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.nio.file.Path;

/**
 * 最终文件发布决策（代码设计 4.3 / 5.3）：
 * CREATE_NEW——目标不存在，可发布；REUSE_IDENTICAL——目标存在且 SHA-256 相同，按已发布复用。
 * 目标存在但哈希不同时由 FinalFileConflictPolicy 抛 DataConflictException，不产生本决策。
 */
@Value
public class FinalFileDecision {

    Type type;

    Path finalPath;

    String stagedSha256;

    /** REUSE_IDENTICAL 时为目标实测 SHA-256；CREATE_NEW 时为 null */
    String targetSha256;

    public boolean isCreateNew() {
        return type == Type.CREATE_NEW;
    }

    public enum Type {
        CREATE_NEW,
        REUSE_IDENTICAL
    }
}
