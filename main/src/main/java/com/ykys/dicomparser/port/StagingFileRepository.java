package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.TaskStagingArea;

import java.nio.file.Path;

/**
 * 任务私有暂存端口（代码设计 5.3）。
 * 暂存区位于最终目录同一文件系统但与业务目录隔离；同 jobKey 重试轮收养
 * 既有 trace 目录，.ready 成品大小与快照一致时可跨尝试复用（2026-09-20
 * xxx5 切换提速批），.part 不复用。
 */
public interface StagingFileRepository {

    /** 创建本次尝试的工作区（幂等：目录已存在直接返回；重试轮收养最新既有 dl-* 目录） */
    TaskStagingArea createTaskArea(Path hospitalLocalRoot, String jobScopedKey, String traceId);

    /** 为远端键生成本任务唯一的 .part 路径（含防碰撞哈希后缀） */
    Path createPartPath(TaskStagingArea area, RemoteFileKey sourceKey);

    /** 校验文件实际大小与快照一致，不一致抛 TransferVerificationException */
    void verifySize(Path file, long expectedSize);

    /** 探测同键 .ready 成品可复用（存在且为常规文件且大小与快照一致）；
     *  大小不符的过期成品就地清除让位下载；否则 null */
    Path findReusableReady(Path partFile, long expectedSize);

    /** .part → 同目录 .ready（任务区内私有改名） */
    Path markReady(Path partFile);

    /** 成品 SHA-256（流式） */
    String sha256(Path readyFile);

    /** 清理本任务工作区（仅允许清理 traceId 归属的目录） */
    void cleanupOwnedArea(TaskStagingArea area);
}
