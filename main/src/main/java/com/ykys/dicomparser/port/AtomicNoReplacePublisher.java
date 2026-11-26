package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.PublishedFile;

import java.nio.file.FileStore;
import java.nio.file.Path;

/**
 * 原子 no-replace 发布端口（代码设计 5.3 / 6.7.2）。
 * 契约强于普通原子移动：目标不存在时把一个已经完整校验的 .ready 原子暴露为最终路径；
 * 目标在任何竞态时刻已经存在，都必须保留目标原字节并按哈希区分“复用/冲突”。
 * 普通 Files.move(ATOMIC_MOVE)、普通复制、JVM 锁均不得作为实现（6.7.1）。
 */
public interface AtomicNoReplacePublisher {

    /** 探测必须绑定操作系统、JDK Provider、FileStore 与部署期冻结的策略 */
    NoReplaceCapability probe(FileStore fileStore);

    /**
     * 发布 .ready 到最终路径。
     * 成功创建返回 createdThisAttempt=true；目标已存在且哈希相同返回复用；
     * 目标已存在且哈希不同抛 DataConflictException——目标字节必须完全不变。
     */
    PublishedFile publishCreateNew(Path readyFile, String stagedSha256, Path finalPath);
}
