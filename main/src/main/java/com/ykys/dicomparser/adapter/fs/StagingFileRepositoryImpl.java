package com.ykys.dicomparser.adapter.fs;

import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.common.TransferVerificationException;
import com.ykys.dicomparser.config.SyncFilesystemProperties;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.TaskStagingArea;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.port.StagingFileRepository;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * 任务私有暂存实现（代码设计 6.7）：
 * {@code <hospital-local-root>/.sync-staging/<jobKey>/<traceId>/<safe-name>.part|.ready}。
 * 跨尝试复用（2026-09-20 xxx5 切换提速批）：重试轮收养同 jobKey 最新既有
 * dl-* trace 目录，同键 .ready 大小与快照一致时跳过重复传输——巨检查整批
 * 回退的全量重传在带宽上是纯浪费（xxx5 首日实测同一 MRI 检查每小时重传
 * 整目录）。.part 部分成品不复用（完整性未知）。
 * 安全规则：路径必须位于医院根内且无符号链接逃逸；清理只针对任务工作区
 * 目录（深度契约 stagingRoot+2 不变，TTL 清理器形态匹配照旧），越出暂存
 * 根或深度不符一律拒绝；任何失败不删除既有最终文件。
 */
@Component
public class StagingFileRepositoryImpl implements StagingFileRepository {

    private static final String PART_SUFFIX = ".part";
    private static final String READY_SUFFIX = ".ready";

    private final SyncFilesystemProperties properties;
    private final PathSafetyPolicy pathSafetyPolicy;

    public StagingFileRepositoryImpl(SyncFilesystemProperties properties, PathSafetyPolicy pathSafetyPolicy) {
        this.properties = properties;
        this.pathSafetyPolicy = pathSafetyPolicy;
    }

    @Override
    public TaskStagingArea createTaskArea(Path hospitalLocalRoot, String jobScopedKey, String traceId) {
        Path root = hospitalLocalRoot.toAbsolutePath().normalize();
        Path stagingRoot = root.resolve(properties.getStagingDirectoryName()).normalize();
        Path jobDir = stagingRoot.resolve(safeSegment(jobScopedKey)).normalize();
        // 重试轮收养同 jobKey 最新既有 trace 目录（同键 .ready 复用见
        // findReusableReady）；任务同刻仅单执行者在写（调度单写者+强占已
        // 静默），并发重叠只剩 guard 边缘形态——其 markReady 撞既有 .ready
        // 即失败重试，无损坏面。无既有目录按原形态新建；深度保持
        // stagingRoot+2，TTL 清理器/清理门禁契约不变。
        Path areaPath = adoptNewestExistingArea(jobDir);
        if (areaPath == null) {
            areaPath = jobDir.resolve(safeSegment(traceId)).normalize();
        }
        pathSafetyPolicy.requireWithinRoot(root, areaPath);
        pathSafetyPolicy.requireNoSymlinkEscape(root, areaPath);
        try {
            Files.createDirectories(areaPath);
        } catch (IOException e) {
            throw new TransferVerificationException("暂存区创建失败: " + areaPath, e);
        }
        return new TaskStagingArea(root, stagingRoot, areaPath, jobScopedKey, traceId);
    }

    /** 收养 jobKey 目录下最新的既有 trace 目录（dl- 前缀）；无则 null 走新建 */
    private Path adoptNewestExistingArea(Path jobDir) {
        if (!Files.isDirectory(jobDir)) {
            return null;
        }
        try (Stream<Path> children = Files.list(jobDir)) {
            return children
                    .filter(child -> Files.isDirectory(child)
                            && child.getFileName().toString().startsWith("dl-"))
                    .max(Comparator.comparingLong(this::mtimeOf))
                    .map(Path::normalize)
                    .orElse(null);
        } catch (IOException e) {
            return null; // 列目录失败=无可收养，走新建
        }
    }

    private long mtimeOf(Path dir) {
        try {
            return Files.getLastModifiedTime(dir).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    @Override
    public Path createPartPath(TaskStagingArea area, RemoteFileKey sourceKey) {
        String remotePath = sourceKey.getRemoteRelativePath();
        String safeName = safeSegment(leafName(remotePath));
        // 远端全路径哈希后缀保证不同远端文件不会碰撞到同一个 .part；保留完整原名便于排查
        String uniqueness = IntegrityDigest.sha256(
                (sourceKey.getFtpEndpointId() + "/" + remotePath).getBytes(StandardCharsets.UTF_8))
                .substring(0, 12);
        Path partFile = area.getAreaPath().resolve(safeName + "__" + uniqueness + PART_SUFFIX);
        pathSafetyPolicy.requireWithinRoot(area.getHospitalLocalRoot(), partFile);
        return partFile;
    }

    @Override
    public void verifySize(Path file, long expectedSize) {
        try {
            long actual = Files.size(file);
            if (actual != expectedSize) {
                throw new TransferVerificationException(
                        "暂存文件大小与快照不符: " + file + " 实际 " + actual + " 期望 " + expectedSize);
            }
        } catch (IOException e) {
            throw new TransferVerificationException("暂存文件不可读: " + file, e);
        }
    }

    @Override
    public Path findReusableReady(Path partFile, long expectedSize) {
        String name = partFile.getFileName().toString();
        if (!name.endsWith(PART_SUFFIX)) {
            throw new TransferVerificationException("非 .part 路径不得探测复用: " + partFile);
        }
        Path readyFile = partFile.resolveSibling(
                name.substring(0, name.length() - PART_SUFFIX.length()) + READY_SUFFIX);
        try {
            if (!Files.isRegularFile(readyFile)) {
                return null;
            }
            if (Files.size(readyFile) == expectedSize) {
                return readyFile;
            }
            // 大小不符=源已变化，过期成品就地让位（任务区私有文件，删除安全，
            // 否则 markReady 撞既有 .ready 即整文件退避）
            Files.deleteIfExists(readyFile);
            return null;
        } catch (IOException e) {
            return null; // 不可读视作无可复用，走正常下载
        }
    }

    @Override
    public Path markReady(Path partFile) {
        String name = partFile.getFileName().toString();
        if (!name.endsWith(PART_SUFFIX)) {
            throw new TransferVerificationException("非 .part 文件不得 markReady: " + partFile);
        }
        Path readyFile = partFile.resolveSibling(
                name.substring(0, name.length() - PART_SUFFIX.length()) + READY_SUFFIX);
        try {
            Files.move(partFile, readyFile);
        } catch (IOException e) {
            throw new TransferVerificationException("markReady 失败: " + partFile + " -> " + readyFile, e);
        }
        return readyFile;
    }

    @Override
    public String sha256(Path readyFile) {
        try {
            return IntegrityDigest.sha256(readyFile);
        } catch (IOException e) {
            throw new TransferVerificationException("暂存成品不可读: " + readyFile, e);
        }
    }

    @Override
    public void cleanupOwnedArea(TaskStagingArea area) {
        Path stagingRoot = area.getStagingRoot().normalize();
        Path areaPath = area.getAreaPath().normalize();
        pathSafetyPolicy.requireWithinRoot(stagingRoot, areaPath);
        // 防御：只清理 stagingRoot/<jobKey>/<traceId> 形态的目录，绝不触碰更上层
        if (areaPath.getNameCount() != stagingRoot.getNameCount() + 2) {
            throw new DataConflictException("清理目标不是任务工作区形态: " + areaPath);
        }
        if (!Files.exists(areaPath)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(areaPath)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new TransferVerificationException("暂存清理失败: " + p, e);
                }
            });
        } catch (IOException e) {
            throw new TransferVerificationException("暂存清理遍历失败: " + areaPath, e);
        }
        removeEmptyExamHusk(stagingRoot, areaPath);
    }

    /**
     * 成功清理任务工作区后，jobKey 层目录可能只剩空壳（失败重试后成功、
     * 或同检查最后一个任务结束）——空目录一并移除，避免长期累积。
     * 只动 stagingRoot 直接下级且已为空的目录；非空（并发任务在写）或删除
     * 失败都无害地保留（TTL 清理器兜底），与并发 createDirectories 重建互不冲突。
     */
    private void removeEmptyExamHusk(Path stagingRoot, Path areaPath) {
        Path examDir = areaPath.getParent();
        if (examDir == null || !examDir.startsWith(stagingRoot)
                || examDir.getNameCount() != stagingRoot.getNameCount() + 1) {
            return;
        }
        try (Stream<Path> remaining = Files.list(examDir)) {
            if (!remaining.findAny().isPresent()) {
                Files.deleteIfExists(examDir);
            }
        } catch (IOException e) {
            // 空壳保留无碍，交由 TTL 清理器处理
        }
    }

    /** 路径段安全化：非法字符替换为 '_'，保留中文等 Unicode；空段拒绝 */
    private String safeSegment(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new TransferVerificationException("路径段为空");
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?'
                    || c == '"' || c == '<' || c == '>' || c == '|' || c < 0x20 || c == 0x7f) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        String segment = sb.toString().trim();
        if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
            throw new TransferVerificationException("路径段规范化后非法: " + raw);
        }
        return segment;
    }

    private String leafName(String remotePath) {
        int slash = remotePath.lastIndexOf('/');
        return slash >= 0 ? remotePath.substring(slash + 1) : remotePath;
    }
}
