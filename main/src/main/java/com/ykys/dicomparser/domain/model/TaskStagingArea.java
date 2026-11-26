package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.nio.file.Path;

/**
 * 一次下载尝试的任务私有暂存区（代码设计 6.7）：
 * {@code <hospital-local-root>/.sync-staging/<jobKey>/<traceId>}。
 * 重试轮收养同 jobKey 既有 trace 目录（2026-09-20 xxx5 切换提速批：
 * .ready 成品跨尝试复用，traceId 字段仍为本轮值）；清理按目录归属 +
 * TTL 清理器执行，深度契约 stagingRoot+2 不变。
 */
@Value
public class TaskStagingArea {

    Path hospitalLocalRoot;

    /** 医院本地根下的暂存根目录（.sync-staging） */
    Path stagingRoot;

    /** 本任务工作区：stagingRoot/<examKey>/<traceId> */
    Path areaPath;

    String jobKey;

    String traceId;
}
