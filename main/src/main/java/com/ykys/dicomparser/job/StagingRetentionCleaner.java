package com.ykys.dicomparser.job;

import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncFilesystemProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 回收失败遗留的任务私有暂存目录（异常场景清单 G1）：
 * 下载编排对失败工作区有意不删（留给 TTL，LedgerDownloadService 兜底分支），
 * 由本清理器按 staging-retention-hours 回收
 * {@code hospitalRoot/.sync-staging/<examKey>/<traceId>} 这一固定深度。
 *
 * <p>安全边界：traceId 目录名必须符合 ProcessingTraceFactory 的
 * {@code dl-<hex>-<hex>} 形态，非该形态与符号链接一律跳过；以目录树最新
 * mtime 判 TTL，避免删到仍在写入的任务；examKey 层空壳同步移除；
 * 只处理下载角色已启用且覆盖的医院。下载角色未启用时不调度。
 */
@Component
public class StagingRetentionCleaner {

    private static final Logger log = LoggerFactory.getLogger(StagingRetentionCleaner.class);

    /** ProcessingTraceFactory 产物形态：dl-&lt;bootTag hex&gt;-&lt;序号 hex&gt; */
    private static final Pattern TRACE_ID_PATTERN = Pattern.compile("dl-[0-9a-f]+-[0-9a-f]+");

    private final HospitalProfileProperties profiles;
    private final SyncFilesystemProperties filesystem;
    private final RoleOwnershipProperties roles;
    private final Clock clock;

    public StagingRetentionCleaner(HospitalProfileProperties profiles,
                                   SyncFilesystemProperties filesystem,
                                   RoleOwnershipProperties roles,
                                   Clock clock) {
        this.profiles = profiles;
        this.filesystem = filesystem;
        this.roles = roles;
        this.clock = clock;
    }

    @Scheduled(
            fixedDelayString = "${sync.filesystem.staging-cleanup-interval-ms:600000}",
            initialDelayString = "${sync.filesystem.staging-cleanup-initial-delay-ms:60000}")
    public void scheduledCleanup() {
        if (!roles.getDownload().isEnabled()) {
            return;
        }
        cleanupOnce();
    }

    void cleanupOnce() {
        Instant cutoff = clock.instant().minus(filesystem.getStagingRetentionHours(), ChronoUnit.HOURS);
        for (HospitalProfile profile : profiles.buildProfiles().values()) {
            if (!roles.getDownload().coversHospital(profile.getHospitalCode())) {
                continue;
            }
            if (profile.getFinalRoot() == null || profile.getFinalRoot().trim().isEmpty()) {
                continue;
            }
            try {
                cleanupHospital(Paths.get(profile.getFinalRoot()), cutoff);
            } catch (RuntimeException | IOException e) {
                log.warn("暂存 TTL 清理失败，hospital={} root={} error={}",
                        profile.getHospitalCode(), profile.getFinalRoot(), e.getMessage());
            }
        }
    }

    private void cleanupHospital(Path hospitalRoot, Instant cutoff) throws IOException {
        Path root = hospitalRoot.toAbsolutePath().normalize();
        Path stagingRoot = root.resolve(filesystem.getStagingDirectoryName()).normalize();
        if (!stagingRoot.startsWith(root) || !Files.isDirectory(stagingRoot, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(stagingRoot)) {
            return;
        }
        try (Stream<Path> exams = Files.list(stagingRoot)) {
            for (Path exam : (Iterable<Path>) exams::iterator) {
                if (!Files.isDirectory(exam, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(exam)) {
                    continue;
                }
                cleanupExam(stagingRoot, exam, cutoff);
                boolean empty;
                try (Stream<Path> remaining = Files.list(exam)) {
                    empty = !remaining.findAny().isPresent();
                }
                if (empty) {
                    Files.deleteIfExists(exam);
                }
            }
        }
    }

    private void cleanupExam(Path stagingRoot, Path exam, Instant cutoff) throws IOException {
        try (Stream<Path> traces = Files.list(exam)) {
            for (Path trace : (Iterable<Path>) traces::iterator) {
                if (!isOwnedTraceDirectory(stagingRoot, trace)) {
                    continue;
                }
                Instant newest = newestModifiedTime(trace);
                if (newest.isAfter(cutoff)) {
                    continue;
                }
                deleteTree(trace);
                log.info("已清理过期暂存任务: {}", trace);
            }
        }
    }

    private boolean isOwnedTraceDirectory(Path stagingRoot, Path trace) {
        Path normalized = trace.toAbsolutePath().normalize();
        if (!normalized.startsWith(stagingRoot)
                || normalized.getNameCount() != stagingRoot.getNameCount() + 2
                || !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(normalized)) {
            return false;
        }
        if (!TRACE_ID_PATTERN.matcher(normalized.getFileName().toString()).matches()) {
            return false;
        }
        try (Stream<Path> paths = Files.walk(normalized)) {
            return paths.noneMatch(Files::isSymbolicLink);
        } catch (IOException e) {
            return false;
        }
    }

    private Instant newestModifiedTime(Path root) throws IOException {
        FileTime newest = Files.getLastModifiedTime(root, LinkOption.NOFOLLOW_LINKS);
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                FileTime modified = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS);
                if (modified.compareTo(newest) > 0) {
                    newest = modified;
                }
            }
        }
        return newest.toInstant();
    }

    private void deleteTree(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            Path[] ordered = paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new);
            for (Path path : ordered) {
                Files.deleteIfExists(path);
            }
        }
    }
}
