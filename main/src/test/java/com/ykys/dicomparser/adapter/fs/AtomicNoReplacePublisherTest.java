package com.ykys.dicomparser.adapter.fs;

import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.config.SyncFilesystemProperties;
import com.ykys.dicomparser.domain.model.PublishedFile;
import com.ykys.dicomparser.port.NoReplaceCapability;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 16.1 AtomicNoReplacePublisherTest（6.7.1/6.7.2）：
 * 硬链接策略能力探测、目标已存在、两线程/两进程竞争、TOCTOU、失败不改变目标字节。
 * 普通 ATOMIC_MOVE 不得作为实现——本类只验证 createLink 目录项级 no-replace 语义。
 */
class AtomicNoReplacePublisherTest {

    @TempDir
    Path dir;

    private SyncFilesystemProperties properties;
    private HardLinkNoReplacePublisher publisher;

    @BeforeEach
    void setUp() {
        properties = new SyncFilesystemProperties();
        publisher = new HardLinkNoReplacePublisher(properties);
    }

    // ==================== 能力探测 ====================

    @Test
    void strategyNoneBlocksCapability() throws IOException {
        properties.getNoReplace().setStrategy("none");
        NoReplaceCapability capability = publisher.probe(Files.getFileStore(dir));
        assertFalse(capability.isSupported(), "strategy=none 禁止下载角色");
        assertEquals(NoReplaceCapability.Strategy.NONE, capability.getStrategy());
    }

    @Test
    void hardLinkStrategyProbesSupportedOnLocalFileStore() throws IOException {
        properties.getNoReplace().setStrategy("hard-link");
        NoReplaceCapability capability = publisher.probe(Files.getFileStore(dir));
        String os = System.getProperty("os.name", "").toLowerCase();
        // NTFS/Linux 主流文件系统均支持 createLink；FAT 系按策略拒绝
        assumeHardLinkSupport(os);
        assertTrue(capability.isSupported(), "应支持: " + capability.getReason());
        assertEquals(NoReplaceCapability.Strategy.HARD_LINK, capability.getStrategy());
        assertNotEquals("", capability.getFileStoreType());
    }

    @Test
    void probeBindsOsProviderAndFileStore() throws IOException {
        properties.getNoReplace().setStrategy("hard-link");
        NoReplaceCapability capability = publisher.probe(Files.getFileStore(dir));
        assertEquals(System.getProperty("os.name"), capability.getOs());
        assertEquals(System.getProperty("java.vendor"), capability.getJdkProvider());
    }

    // ==================== 发布语义 ====================

    @Test
    void publishToAbsentTargetCreatesAndDeletesStagingEntry() throws IOException {
        Path ready = write("1.ready", "content-A");
        Path target = dir.resolve("final").resolve("1.dcm");
        Files.createDirectories(target.getParent());

        PublishedFile published = publisher.publishCreateNew(ready, sha("content-A"), target);

        assertTrue(published.isCreatedThisAttempt());
        assertEquals("content-A", read(target));
        assertFalse(Files.exists(ready), "成功后暂存链接删除（目标持有数据）");
    }

    @Test
    void publishCreatesMissingFinalParentDirectories() throws IOException {
        // 回归（2026-08-26 本地全链路实测发现）：全新落点的多级父目录不存在时，
        // 发布必须自建目录而不是 NoSuchFileException 无限重试
        Path ready = write("1.ready", "content-A");
        Path target = dir.resolve("hospital/anchor/exam/series/1.dcm");

        PublishedFile published = publisher.publishCreateNew(ready, sha("content-A"), target);

        assertTrue(published.isCreatedThisAttempt());
        assertEquals("content-A", read(target));
        assertFalse(Files.exists(ready), "成功后暂存链接删除（目标持有数据）");
    }

    @Test
    void publishOntoExistingIdenticalConvertsToReuse() throws IOException {
        Path ready = write("1.ready", "same");
        Path target = write("final/1.dcm", "same");

        PublishedFile published = publisher.publishCreateNew(ready, sha("same"), target);

        assertFalse(published.isCreatedThisAttempt(), "同哈希转复用");
        assertEquals("same", read(target));
        // 回归（2026-08-26 本地全链路实测）：复用成立后暂存成品同样删除——
        // 目标已持有同字节，暂存件留着只会在失败重试轮次累积残留
        assertFalse(Files.exists(ready), "复用后暂存成品删除");
    }

    @Test
    void publishOntoExistingDifferentThrowsAndKeepsTargetBytes() throws IOException {
        Path ready = write("1.ready", "content-NEW");
        Path target = write("final/1.dcm", "content-OLD");

        assertThrows(DataConflictException.class,
                () -> publisher.publishCreateNew(ready, sha("content-NEW"), target));
        assertEquals("content-OLD", read(target), "目标原字节必须完全不变");
        assertTrue(Files.exists(ready), "失败的 .ready 交由 TTL 清理");
    }

    @Test
    void sameSizeDifferentContentStillConflicts() throws IOException {
        Path ready = write("1.ready", "AAAAAAAA");
        Path target = write("final/1.dcm", "BBBBBBBB");
        assertThrows(DataConflictException.class,
                () -> publisher.publishCreateNew(ready, sha("AAAAAAAA"), target));
        assertEquals("BBBBBBBB", read(target));
    }

    // ==================== 0 字节空残骸覆盖（9-10 事故残留收容，2026-09-24） ====================

    @Test
    void publishOntoEmptyTargetReplacesResidue() throws IOException {
        Path ready = write("1.ready", "recovered-content");
        Path target = write("final/1.dcm", "");

        PublishedFile published = publisher.publishCreateNew(ready, sha("recovered-content"), target);

        assertTrue(published.isCreatedThisAttempt(), "0 字节残骸无内容可损失，按创建覆盖");
        assertEquals("recovered-content", read(target));
        assertFalse(Files.exists(ready), "覆盖后暂存成品删除");
    }

    @Test
    void emptyStagedHashIsRejectedBeforeAnyTargetJudgement() throws IOException {
        Path ready = write("1.ready", "");
        Path emptyTarget = write("final/1.dcm", "");
        // 空 .ready 对空目标：绝不允许以“复用相同哈希”名义发布 0 字节成品
        assertThrows(IllegalArgumentException.class,
                () -> publisher.publishCreateNew(ready, IntegrityDigest.SHA256_OF_EMPTY, emptyTarget));
        assertEquals(0, Files.size(emptyTarget));
    }

    // ==================== 两线程竞争 ====================

    @Test
    void twoThreadsRaceExactlyOneWinnerSameContent() throws Exception {
        Path readyA = write("a.ready", "shared-content");
        Path readyB = write("b.ready", "shared-content"); // 竞争双方内容相同
        Path target = dir.resolve("final").resolve("x.dcm");
        Files.createDirectories(target.getParent());

        List<Outcome> outcomes = raceTwoThreads(readyA, readyB, target, "shared-content");
        long created = outcomes.stream().filter(o -> o.created).count();
        long reused = outcomes.stream().filter(o -> !o.created && !o.failed).count();
        assertEquals(1, created, "恰好一个创建者");
        assertEquals(1, reused, "另一个转为复用");
        assertEquals("shared-content", read(target));
    }

    @Test
    void twoThreadsRaceDifferentContentLoserNeverTouchesTarget() throws Exception {
        Path readyA = write("a.ready", "winner-content");
        Path readyB = write("b.ready", "loser-content-ZZZ");
        Path target = dir.resolve("final").resolve("y.dcm");
        Files.createDirectories(target.getParent());

        List<Outcome> outcomes = raceTwoThreads(readyA, readyB, target, null);
        assertEquals(1, outcomes.stream().filter(o -> o.created).count(), "恰好一个创建者");
        assertEquals(1, outcomes.stream().filter(o -> o.failed).count(),
                "内容不同的后到者必须以冲突失败");
        String finalContent = read(target);
        assertTrue(finalContent.equals("winner-content") || finalContent.equals("loser-content-ZZZ"),
                "目标属于先到者: " + finalContent);
        assertEquals(IntegrityDigest.sha256(target), sha(finalContent), "目标字节自洽");
    }

    // ==================== TOCTOU ====================

    @Test
    void toctouPreCheckThenForeignCreateStillNoReplace() throws Exception {
        // A：检查目标不存在（inspect 得 CREATE_NEW）；B：抢先创建不同内容；A：发布
        Path readyA = write("a.ready", "content-A");
        Path readyB = write("b.ready", "content-BBB");
        Path target = dir.resolve("final").resolve("t.dcm");
        Files.createDirectories(target.getParent());

        // A 的存在性预检——目标确实不存在
        assertFalse(Files.exists(target));
        // B 抢先发布（不同内容）
        publisher.publishCreateNew(readyB, sha("content-BBB"), target);
        // A 在陈旧的“不存在”认知下发布：必须失败且 B 的字节不变
        assertThrows(DataConflictException.class,
                () -> publisher.publishCreateNew(readyA, sha("content-A"), target));
        assertEquals("content-BBB", read(target), "TOCTOU 用例：抢先者字节完全不变");
        assertEquals(sha("content-BBB"), IntegrityDigest.sha256(target));
    }

    // ==================== 两进程竞争 ====================

    @Test
    void twoProcessesRaceExactlyOneCreator() throws Exception {
        Path readyA = write("a.ready", "proc-content-A");
        Path readyB = write("b.ready", "proc-content-B");
        Path target = dir.resolve("final").resolve("p.dcm");
        Files.createDirectories(target.getParent());

        Callable<Integer> child = () -> runSecondProcess(readyB, target);
        Callable<Integer> parent = () -> {
            try {
                Files.createLink(target, readyA);
                return 0;
            } catch (FileAlreadyExistsException e) {
                return 3;
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> childResult = pool.submit(child);
            Future<Integer> parentResult = pool.submit(parent);
            int childExit = childResult.get(60, TimeUnit.SECONDS);
            int parentExit = parentResult.get(60, TimeUnit.SECONDS);

            assertTrue(childExit == 0 || childExit == 3, "子进程退出码语义内: " + childExit);
            assertTrue(parentExit == 0 || parentExit == 3, "父进程退出码语义内: " + parentExit);
            assertFalse(childExit == 0 && parentExit == 0, "两个进程不能同时创建成功");
            assertFalse(childExit == 3 && parentExit == 3, "目标初始不存在，必有一方创建");
            String content = read(target);
            assertTrue(content.equals("proc-content-A") || content.equals("proc-content-B"));
        } finally {
            pool.shutdownNow();
        }
    }

    // ==================== helpers ====================

    private static final class Outcome {
        boolean created;
        boolean failed;
        String error;
    }

    private List<Outcome> raceTwoThreads(Path readyA, Path readyB, Path target,
                                         String sharedContent) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Outcome> outcomes = new ArrayList<>();
        try {
            Callable<Outcome> taskA = raceTask(readyA, target, sharedContent, start);
            Callable<Outcome> taskB = raceTask(readyB, target, sharedContent, start);
            List<Future<Outcome>> futures = new ArrayList<>();
            futures.add(pool.submit(taskA));
            futures.add(pool.submit(taskB));
            start.countDown();
            for (Future<Outcome> future : futures) {
                outcomes.add(future.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        return outcomes;
    }

    private Callable<Outcome> raceTask(Path ready, Path target, String content,
                                       CountDownLatch start) {
        return () -> {
            Outcome outcome = new Outcome();
            start.await();
            try {
                PublishedFile published = publisher.publishCreateNew(
                        ready, sha(content != null ? content : read(ready)), target);
                outcome.created = published.isCreatedThisAttempt();
            } catch (RuntimeException e) {
                outcome.failed = true;
                outcome.error = String.valueOf(e);
            }
            return outcome;
        };
    }

    private int runSecondProcess(Path ready, Path target) throws Exception {
        String classpath = testClassLocation();
        ProcessBuilder builder = new ProcessBuilder(
                System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
                "-cp", classpath,
                CreateLinkMain.class.getName(),
                ready.toAbsolutePath().toString(),
                target.toAbsolutePath().toString());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        // 消费输出防阻塞
        byte[] output = new byte[4096];
        while (process.getInputStream().read(output) >= 0) {
            // drain
        }
        boolean finished = process.waitFor(60, TimeUnit.SECONDS);
        assertTrue(finished, "子进程 60s 内必须退出");
        return process.exitValue();
    }

    private static String testClassLocation() throws Exception {
        ProtectionDomain domain = CreateLinkMain.class.getProtectionDomain();
        URL location = domain.getCodeSource().getLocation();
        Path path = Paths.get(location.toURI());
        assertTrue(Files.isDirectory(path), "surefire 测试类目录: " + path);
        return path.toAbsolutePath().toString();
    }

    private static void assumeHardLinkSupport(String os) {
        // 本机 NTFS / Linux ext4/xfs 均支持；不支持的环境由 probe 语义阻断，这里直接失败暴露
        org.junit.jupiter.api.Assumptions.assumeTrue(
                !os.contains("fat") && !os.contains("exfat"),
                "文件系统不支持硬链接，跳过 supported 断言");
    }

    private Path write(String name, String content) throws IOException {
        Path p = dir.resolve(name);
        Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    private String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    private String sha(String content) {
        return IntegrityDigest.sha256(content.getBytes(StandardCharsets.UTF_8));
    }
}
