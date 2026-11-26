package com.ykys.dicomparser.domain.model;

/**
 * 文件级台账状态（代码设计 8.2 DDL 注释冻结）：
 * PENDING=发现入账待下载；DOWNLOADED=已落暂存；VERIFIED=校验通过；
 * PUBLISHED=已发布到最终路径；REUSED=目标已存在且 SHA-256 相同复用；FAILED=处置失败（error_class 记内部异常名）。
 */
public enum ArtifactState {

    PENDING,

    DOWNLOADED,

    VERIFIED,

    PUBLISHED,

    REUSED,

    FAILED;

    public static ArtifactState parse(String value) {
        for (ArtifactState state : values()) {
            if (state.name().equals(value)) {
                return state;
            }
        }
        throw new IllegalArgumentException("未知文件台账状态: " + value);
    }
}
