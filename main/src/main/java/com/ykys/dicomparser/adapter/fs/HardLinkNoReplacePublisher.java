package com.ykys.dicomparser.adapter.fs;

import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.FinalPathContentConflictException;
import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.config.SyncFilesystemProperties;
import com.ykys.dicomparser.domain.model.PublishedFile;
import com.ykys.dicomparser.port.AtomicNoReplacePublisher;
import com.ykys.dicomparser.port.NoReplaceCapability;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 硬链接 no-replace 发布器（代码设计 6.7.2 首选实现）：
 * Files.createLink(target, ready)——目标目录项不存在时创建指向同一 inode 的链接，
 * 目录项已存在时失败且原目标字节不变；该语义由文件系统保证，TOCTOU 安全。
 *
 * 前置条件（调用方编排）：.ready 已完整、完成大小/SHA-256 校验，且与目标同一 FileStore
 * （暂存区与最终目录同医院根）。成功后删除暂存链接（目标持有数据）。
 * 目标已存在时无论异常形态如何都重算目标 SHA-256：相同转复用，不同按冲突停止（6.7 步骤 5）；
 * 目标为 0 字节空残骸（哈希=空文件指纹）例外：无内容可损失，删除空目录项后按 no-replace
 * 重建——与计划期 FinalFileConflictPolicy 同判据，两道防线不漂移。
 *
 * 部署边界（6.7.3）：两进程竞争/挂载异常等属隔离环境部署预检硬门禁，
 * 本类单测覆盖单进程两线程竞争与 TOCTOU。
 */
@Slf4j
@Component
public class HardLinkNoReplacePublisher implements AtomicNoReplacePublisher {

    private final SyncFilesystemProperties properties;

    public HardLinkNoReplacePublisher(SyncFilesystemProperties properties) {
        this.properties = properties;
    }

    @Override
    public NoReplaceCapability probe(FileStore fileStore) {
        String os = System.getProperty("os.name", "unknown");
        String provider = System.getProperty("java.vendor", "unknown");
        String type = fileStore == null ? "unknown" : fileStore.type();
        if (!properties.getNoReplace().isHardLink()) {
            return NoReplaceCapability.blocked(
                    "部署期策略未冻结为 hard-link（当前 " + properties.getNoReplace().getStrategy() + "）");
        }
        // 不支持硬链接的文件系统在 createLink 时抛 IOException；此处拒绝已知不支持类型，
        // 其余类型能力结论仍以部署预检（.sync-preflight）实测为准
        String lowerType = type.toLowerCase();
        if (lowerType.contains("fat") || lowerType.contains("exfat")) {
            return NoReplaceCapability.blocked("FileStore 不支持硬链接: " + type);
        }
        return new NoReplaceCapability(true, NoReplaceCapability.Strategy.HARD_LINK,
                os, provider, type, "createLink 目录项级 no-replace");
    }

    @Override
    public PublishedFile publishCreateNew(Path readyFile, String stagedSha256, Path finalPath) {
        if (stagedSha256 == null || stagedSha256.isEmpty()) {
            throw new IllegalArgumentException("暂存哈希缺失: " + readyFile);
        }
        if (IntegrityDigest.SHA256_OF_EMPTY.equals(stagedSha256)) {
            throw new IllegalArgumentException("暂存成品为 0 字节，禁止发布: " + readyFile);
        }
        try {
            Path parent = finalPath.getParent();
            if (parent != null) {
                // 最终目录属共享结构：缺失则创建，已存在无害（不影响文件级 no-replace 语义）。
                // 回归：2026-08-26 本地全链路实测发现全新落点发布因父目录缺失无限重试
                Files.createDirectories(parent);
            }
            Files.createLink(finalPath, readyFile);
        } catch (FileAlreadyExistsException e) {
            return convertExistingToDecision(readyFile, stagedSha256, finalPath);
        } catch (IOException e) {
            throw new UncheckedIOException("no-replace 发布失败（目标保持原状）: " + finalPath, e);
        }
        // createLink 成功即目标与 .ready 同一 inode；删除暂存目录项后目标持有数据
        try {
            Files.deleteIfExists(readyFile);
        } catch (IOException e) {
            // 暂存链接残留只影响磁盘整洁（TTL 清理器处理），不影响已发布目标
            log.warn("暂存链接删除失败，交由 TTL 清理: {}", readyFile, e);
        }
        return new PublishedFile(finalPath, stagedSha256, true);
    }

    /**
     * 目标已存在：无论以何种形态发现（异常或预检），都必须重算目标字节得出结论。
     */
    private PublishedFile convertExistingToDecision(Path readyFile, String stagedSha256, Path finalPath) {
        String targetSha256;
        try {
            targetSha256 = IntegrityDigest.sha256(finalPath);
        } catch (IOException e) {
            throw new DataConflictException("目标已存在且不可读，按冲突停止: " + finalPath);
        }
        if (!stagedSha256.equals(targetSha256)) {
            if (IntegrityDigest.SHA256_OF_EMPTY.equals(targetSha256)) {
                return replaceEmptyTarget(readyFile, stagedSha256, finalPath);
            }
            throw new FinalPathContentConflictException("目标已存在不同内容，保留原目标并停止: " + finalPath
                    + " 暂存 " + stagedSha256 + " 目标 " + targetSha256);
        }
        // 复用成立：暂存成品与目标字节一致，删除暂存目录项（与新建成功同口径）。
        // 回归（2026-08-26 本地全链路实测发现）：复用路径不删暂存成品，
        // 失败重试轮次会在任务工作区累积 .ready/.normalized 残留
        try {
            Files.deleteIfExists(readyFile);
        } catch (IOException e) {
            // 暂存残留只影响磁盘整洁（TTL 清理器处理），不影响已发布目标
            log.warn("暂存链接删除失败，交由 TTL 清理: {}", readyFile, e);
        }
        return new PublishedFile(finalPath, targetSha256, false);
    }

    /**
     * 目标 0 字节空残骸：无内容可损失，删除空目录项后按 no-replace 重建。
     * 删除与重建间目标短暂缺失属自愈窗口（下一轮按 CREATE_NEW 正常补发布）；
     * 重建撞已存在（外部瞬时并发写入，非本进程锁域）按冲突停止，不二次删除。
     */
    private PublishedFile replaceEmptyTarget(Path readyFile, String stagedSha256, Path finalPath) {
        try {
            Files.deleteIfExists(finalPath);
            Files.createLink(finalPath, readyFile);
        } catch (FileAlreadyExistsException e) {
            throw new DataConflictException(
                    "0 字节目标替换期间被并发重建，按冲突停止: " + finalPath);
        } catch (IOException e) {
            throw new UncheckedIOException("0 字节目标替换失败（目标保持缺失）: " + finalPath, e);
        }
        log.warn("最终路径 0 字节空残骸已覆盖: {} 暂存 {}", finalPath, stagedSha256);
        try {
            Files.deleteIfExists(readyFile);
        } catch (IOException e) {
            // 暂存残留只影响磁盘整洁（TTL 清理器处理），不影响已发布目标
            log.warn("暂存链接删除失败，交由 TTL 清理: {}", readyFile, e);
        }
        return new PublishedFile(finalPath, stagedSha256, true);
    }
}
