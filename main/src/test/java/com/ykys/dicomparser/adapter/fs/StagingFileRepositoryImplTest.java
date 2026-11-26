package com.ykys.dicomparser.adapter.fs;

import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.TransferVerificationException;
import com.ykys.dicomparser.config.SyncFilesystemProperties;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.TaskStagingArea;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 任务私有暂存区（代码设计 6.7 / 16.1）：
 * 布局 .sync-staging/&lt;examKey&gt;/&lt;traceId&gt;、.part 防碰撞、大小复核、
 * markReady、SHA-256、清理只作用于本任务工作区。
 */
class StagingFileRepositoryImplTest {

    private static final String KEY = "1.3.6.1.4.1.10000.001.001.1.2/42";

    private static com.ykys.dicomparser.domain.model.RemoteFileKey key(String relativePath) {
        return new com.ykys.dicomparser.domain.model.RemoteFileKey("e1", relativePath);
    }

    @TempDir
    Path hospitalRoot;

    private StagingFileRepositoryImpl repository;

    @BeforeEach
    void setUp() {
        repository = new StagingFileRepositoryImpl(new SyncFilesystemProperties(), new PathSafetyPolicy());
    }

    @Test
    void taskAreaLayoutFollowsContract() {
        TaskStagingArea area = repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        Path expected = hospitalRoot.resolve(".sync-staging")
                .resolve(KEY.replace('/', '_'))
                .resolve("trace-1");
        assertEquals(expected.toAbsolutePath().normalize(), area.getAreaPath().toAbsolutePath().normalize());
        assertTrue(Files.isDirectory(area.getAreaPath()));
        assertEquals(hospitalRoot.toAbsolutePath().normalize(), area.getHospitalLocalRoot());
    }

    @Test
    void createTaskAreaIsIdempotent() {
        repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        TaskStagingArea again = repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        assertTrue(Files.isDirectory(again.getAreaPath()));
    }

    @Test
    void partPathsForSameLeafDifferentDirsDoNotCollide() {
        TaskStagingArea area = repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        Path partA = repository.createPartPath(area, key("s1/1.dcm"));
        Path partB = repository.createPartPath(area, key("s2/1.dcm"));
        assertFalse(partA.equals(partB), "不同远端目录的同名文件必须有不同 .part");
        assertTrue(partA.getFileName().toString().endsWith(".part"));
        assertTrue(partA.getFileName().toString().contains("1.dcm"), "保留原文件名可读性");
    }

    @Test
    void partPathIsDeterministicForRetryWithinAttempt() {
        TaskStagingArea area = repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        assertEquals(repository.createPartPath(area, key("s1/1.dcm")),
                repository.createPartPath(area, key("s1/1.dcm")));
    }

    @Test
    void chineseRemoteLeafIsPreserved() {
        TaskStagingArea area = repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        Path part = repository.createPartPath(area, key("研究/影像001.dcm"));
        assertTrue(part.getFileName().toString().contains("影像001.dcm"));
    }

    @Test
    void verifySizeRejectsMismatch() throws IOException {
        Path file = hospitalRoot.resolve("x.part");
        Files.write(file, new byte[10]);
        repository.verifySize(file, 10);
        assertThrows(TransferVerificationException.class, () -> repository.verifySize(file, 11));
        assertThrows(TransferVerificationException.class, () -> repository.verifySize(hospitalRoot.resolve("no-such"), 1));
    }

    @Test
    void markReadyRenamesPartToReadySibling() throws IOException {
        TaskStagingArea area = repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        Path part = repository.createPartPath(area, key("s1/1.dcm"));
        Files.write(part, "hello".getBytes(StandardCharsets.UTF_8));
        Path ready = repository.markReady(part);
        assertTrue(ready.getFileName().toString().endsWith(".ready"));
        assertFalse(Files.exists(part), ".part 改名后不复存在");
        assertEquals("hello", new String(Files.readAllBytes(ready), StandardCharsets.UTF_8));
        assertThrows(TransferVerificationException.class, () -> repository.markReady(ready));
    }

    @Test
    void sha256MatchesKnownVector() throws IOException {
        TaskStagingArea area = repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        Path part = repository.createPartPath(area, key("s1/1.dcm"));
        Files.write(part, "abc".getBytes(StandardCharsets.UTF_8));
        Path ready = repository.markReady(part);
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                repository.sha256(ready));
    }

    @Test
    void cleanupRemovesWholeTaskAreaOnly() throws IOException {
        TaskStagingArea mine = repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        TaskStagingArea other = repository.createTaskArea(hospitalRoot, KEY, "trace-2");
        Files.write(repository.createPartPath(mine, key("a.dcm")), new byte[]{1});
        Path otherPart = repository.createPartPath(other, key("a.dcm"));
        Files.write(otherPart, new byte[]{2});

        repository.cleanupOwnedArea(mine);
        assertFalse(Files.exists(mine.getAreaPath()), "本任务工作区整体清理");
        assertTrue(Files.exists(otherPart), "其他任务工作区不受影响");
        assertTrue(Files.exists(other.getAreaPath().getParent()),
                "examKey 目录还有其他任务时不移除");
    }

    @Test
    void cleanupRemovesEmptyExamHusk() throws IOException {
        // 回归（2026-08-26 本地全链路实测）：成功清理后 examKey 层只剩空壳目录，
        // 长期累积成 .sync-staging 垃圾；最后一个任务结束时空壳应一并移除
        TaskStagingArea mine = repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        Files.write(repository.createPartPath(mine, key("a.dcm")), new byte[]{1});

        repository.cleanupOwnedArea(mine);

        assertFalse(Files.exists(mine.getAreaPath()), "本任务工作区整体清理");
        assertFalse(Files.exists(mine.getAreaPath().getParent()), "空的 examKey 壳目录一并移除");
    }

    @Test
    void cleanupRejectsNonTaskAreaShape() {
        TaskStagingArea area = repository.createTaskArea(hospitalRoot, KEY, "trace-1");
        TaskStagingArea forged = new TaskStagingArea(
                area.getHospitalLocalRoot(), area.getStagingRoot(),
                area.getStagingRoot().resolve("not-deep-enough"), KEY, "x");
        assertThrows(DataConflictException.class, () -> repository.cleanupOwnedArea(forged));
        TaskStagingArea outside = new TaskStagingArea(
                area.getHospitalLocalRoot(), area.getStagingRoot(),
                hospitalRoot.resolveSibling("elsewhere").resolve("a").resolve("b"), KEY, "x");
        assertThrows(IllegalArgumentException.class, () -> repository.cleanupOwnedArea(outside));
    }

    // ==================== 跨尝试收养与成品复用（2026-09-20 xxx5 切换提速批）====================

    @Test
    void retryAdoptsExistingDlAreaInsteadOfCreatingNew() throws IOException {
        // 重试轮收养同 jobKey 最新既有 dl-* trace 目录：同键 .part 路径稳定，
        // .ready 成品才可复用；traceId 字段仍是本轮值（事件/日志归属不变）
        TaskStagingArea first = repository.createTaskArea(hospitalRoot, KEY, "dl-aaaa-1");
        Files.write(repository.createPartPath(first, key("s1/1.dcm")), new byte[]{1});

        TaskStagingArea retry = repository.createTaskArea(hospitalRoot, KEY, "dl-bbbb-2");

        assertEquals(first.getAreaPath().toAbsolutePath().normalize(),
                retry.getAreaPath().toAbsolutePath().normalize(), "收养既有 dl-* 目录不新建");
        assertEquals("dl-bbbb-2", retry.getTraceId());
        // 收养后同键 .part 与首轮完全一致（复用前提）
        assertEquals(repository.createPartPath(first, key("s1/1.dcm")),
                repository.createPartPath(retry, key("s1/1.dcm")));
    }

    @Test
    void adoptionPicksNewestAmongMultipleDlAreas() throws IOException {
        TaskStagingArea older = repository.createTaskArea(hospitalRoot, KEY, "dl-aaaa-1");
        TaskStagingArea newer = repository.createTaskArea(hospitalRoot, KEY, "dl-bbbb-2");
        // mtime 显式定序，排除创建耗时同秒抖动
        java.nio.file.attribute.FileTime old = java.nio.file.attribute.FileTime.fromMillis(
                System.currentTimeMillis() - 60_000);
        Files.setLastModifiedTime(older.getAreaPath(), old);

        TaskStagingArea retry = repository.createTaskArea(hospitalRoot, KEY, "dl-cccc-3");

        assertEquals(newer.getAreaPath().toAbsolutePath().normalize(),
                retry.getAreaPath().toAbsolutePath().normalize(), "收养最新 dl-* 目录");
    }

    @Test
    void nonDlSiblingDirectoryIsNotAdopted() throws IOException {
        // 只收养 dl-* 形态（traceId 契约）；残留的非 dl 目录不收养走新建
        TaskStagingArea foreign = repository.createTaskArea(hospitalRoot, KEY, "trace-x");
        Files.write(repository.createPartPath(foreign, key("a.dcm")), new byte[]{1});

        TaskStagingArea fresh = repository.createTaskArea(hospitalRoot, KEY, "dl-aaaa-1");

        assertEquals(foreign.getAreaPath().getParent().resolve("dl-aaaa-1")
                        .toAbsolutePath().normalize(),
                fresh.getAreaPath().toAbsolutePath().normalize());
        assertTrue(Files.exists(foreign.getAreaPath()), "非 dl 目录不受收养影响");
    }

    @Test
    void reusedAreaCleanupStillFollowsDepthContract() throws IOException {
        // 收养目录=stagingRoot+2 深度，清理门禁与 TTL 清理器形态匹配照旧
        TaskStagingArea first = repository.createTaskArea(hospitalRoot, KEY, "dl-aaaa-1");
        Files.write(repository.createPartPath(first, key("a.dcm")), new byte[]{1});
        TaskStagingArea retry = repository.createTaskArea(hospitalRoot, KEY, "dl-bbbb-2");

        repository.cleanupOwnedArea(retry);

        assertFalse(Files.exists(retry.getAreaPath()), "收养区整目录清理");
    }

    @Test
    void findReusableReadyMatchesSizeAndExistence() throws IOException {
        TaskStagingArea area = repository.createTaskArea(hospitalRoot, KEY, "dl-aaaa-1");
        Path part = repository.createPartPath(area, key("s1/1.dcm"));
        Path ready = part.resolveSibling(
                part.getFileName().toString().replace(".part", ".ready"));
        Files.write(ready, new byte[100]);

        assertEquals(ready, repository.findReusableReady(part, 100));
        assertNull(repository.findReusableReady(part, 99), "大小不符=源已变化，不复用");
        assertFalse(Files.exists(ready), "过期成品就地让位（否则 markReady 撞名整文件退避）");
        assertNull(repository.findReusableReady(part, 101));
        assertNull(repository.findReusableReady(
                part.resolveSibling("no-such.part"), 100), "成品不存在不复用");
        assertThrows(TransferVerificationException.class,
                () -> repository.findReusableReady(ready, 100), "非 .part 路径拒绝探测");
    }
}
