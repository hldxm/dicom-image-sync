package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.nio.file.Path;
import java.time.Instant;

/**
 * 影子制品封印清单（代码设计 5.7）：单一 shadow-intent.jsonl + manifest.sha256。
 * 封印后制品只读；数量与哈希进普通日志，保留期与清理责任按 #20 冻结口径
 * 由运维执行（90 天或随切换发布附件归档，孰早）。
 */
@Value
public class ShadowArtifactManifest {

    String runId;

    Path artifactPath;

    long recordCount;

    /** shadow-intent.jsonl 的 SHA-256（manifest.sha256 文件内容即该值） */
    String artifactSha256;

    Instant sealedAt;
}
