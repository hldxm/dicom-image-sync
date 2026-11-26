package com.ykys.dicomparser.domain.model;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一条文件级台账（sync_artifact 行视图，代码设计 8.2）。
 * 发现层只写 PENDING 行（uk 幂等）；处置状态流转归下载段。
 */
@Data
public class SyncArtifact {

    private Long id;

    private Long jobId;

    private Long imageIdentityId;

    /** 相对检查目录的路径+文件名 */
    private String remotePath;

    private String state;

    private LocalDateTime sourceMtime;

    private Long fileSize;

    private String sha256;

    private String finalPath;

    /** 内部异常名，仅日志/排查用，不进任何状态字段 */
    private String errorClass;

    public ArtifactState stateEnum() {
        return state == null ? null : ArtifactState.parse(state);
    }
}
