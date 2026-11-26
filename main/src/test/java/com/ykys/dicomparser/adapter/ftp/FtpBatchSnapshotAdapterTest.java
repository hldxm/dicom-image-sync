package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.common.RemoteScanException;
import com.ykys.dicomparser.common.RemoteScanLimitException;
import com.ykys.dicomparser.common.TransferVerificationException;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.TransferReceipt;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.port.RemoteFileRepository;
import org.apache.commons.net.ftp.FTPFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 6.4 递归快照算法 + 5.3 下载复核语义（假 FTP 操作，无网络）：
 * 不 changeWorkingDirectory、符号链接/未知类型拒绝、任一列举失败整批失败、
 * 排序输出；下载流式 SHA-256/字节数 + SIZE 复核 + completePendingCommand 门禁；
 * 会话独占线程。
 */
class FtpBatchSnapshotAdapterTest {

    private static final FtpEndpoint ENDPOINT = FtpEndpoint.builder()
            .endpointId("e1").host("ftp.test").port(21)
            .username("u").password("p").build();

    @TempDir
    Path localDir;

    private FakeFtpOperations operations;
    private RemoteFileRepository repository;
    private com.ykys.dicomparser.application.support.ScanProgress scanProgress;
    private int sessionOpens;

    @BeforeEach
    void setUp() {
        operations = new FakeFtpOperations();
        scanProgress = new com.ykys.dicomparser.application.support.ScanProgress();
        sessionOpens = 0;
        repository = new FtpBatchSnapshotAdapter(
                endpoint -> {
                    sessionOpens++;
                    return new FtpSession(operations, endpoint);
                },
                new PathSafetyPolicy(),
                new com.ykys.dicomparser.application.support.SyncMetrics(),
                scanProgress);
    }

    // ==================== 递归扫描 ====================

    @Test
    void recursiveScanReturnsSortedFlatEntriesWithRelativeKeys() {
        operations.addDirectory("/root", dir("study1"), file("b.dcm", 200));
        operations.addDirectory("/root/study1", file("a.dcm", 100), file("z.txt", 5));

        List<RemoteFileSnapshot> entries = repository.scanTree(ENDPOINT, "/root");

        List<String> paths = new ArrayList<>();
        for (RemoteFileSnapshot entry : entries) {
            paths.add(entry.getKey().getRemoteRelativePath() + (entry.isDirectory() ? "/" : ""));
        }
        // 键相对端点根（"/"），同一检查多列根扫描不冲突
        assertEquals(java.util.Arrays.asList(
                        "root/b.dcm", "root/study1/", "root/study1/a.dcm", "root/study1/z.txt"),
                paths, "排序后的端点根相对键 + 目录占位");
        assertEquals("/root", entries.get(0).getSeriesPath(), "seriesPath 为扫描根");
    }

    @Test
    void scanTreeTouchesProgressOncePerListedDirectory() {
        // 外审 R10 心跳触碰点：每个目录列举完成一笔（根+子目录共 2 个）——
        // 块并行轮的停滞看门狗据此放行慢而正常的大检查；未绑定时零触碰
        // （下载/单层列举/测试假件等无心跳调用面不受影响）
        operations.addDirectory("/root", dir("study1"), file("b.dcm", 200));
        operations.addDirectory("/root/study1", file("a.dcm", 100), file("z.txt", 5));

        java.util.concurrent.atomic.AtomicInteger touches =
                new java.util.concurrent.atomic.AtomicInteger();
        scanProgress.bind(touches::incrementAndGet);
        try {
            repository.scanTree(ENDPOINT, "/root");
        } finally {
            scanProgress.unbind();
        }
        assertEquals(2, touches.get(), "两个目录（根+子目录）各触碰一笔");

        repository.scanTree(ENDPOINT, "/root"); // 无绑定：空操作不炸不计数
        assertEquals(2, touches.get(), "未绑定时触碰为空操作");
    }

    @Test
    void keysRelativeToConfiguredEndpointRoot() {
        FtpEndpoint baseScoped = FtpEndpoint.builder()
                .endpointId("e1").host("ftp.test").port(21)
                .username("u").password("p")
                .remoteRoot("/base").build();
        operations.addDirectory("/base/s1", file("1.dcm", 10));

        List<RemoteFileSnapshot> entries = repository.scanTree(baseScoped, "/base/s1");

        assertEquals("s1/1.dcm", entries.get(0).getKey().getRemoteRelativePath(),
                "键相对端点根而非扫描根");
        assertEquals("/base/s1", entries.get(0).getSeriesPath());
    }

    @Test
    void scanRootOutsideEndpointRootIsRejected() {
        operations.addDirectory("/other", file("x.dcm", 1));
        FtpEndpoint baseScoped = FtpEndpoint.builder()
                .endpointId("e1").host("ftp.test").port(21)
                .username("u").password("p")
                .remoteRoot("/base").build();
        assertThrows(RemoteScanException.class,
                () -> repository.scanTree(baseScoped, "/other"));
    }

    @Test
    void modifiedTimeIsCarriedWhenProvided() {
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        cal.clear();
        cal.set(2026, Calendar.AUGUST, 25, 1, 2, 3);
        operations.addDirectory("/root", file("a.dcm", 1, cal));

        List<RemoteFileSnapshot> entries = repository.scanTree(ENDPOINT, "/root");
        assertNotNull(entries.get(0).getModifiedTime());
        assertEquals(cal.toInstant(), entries.get(0).getModifiedTime());
    }

    @Test
    void directoryModifiedTimeIsCarriedForChunkEnumeration() {
        // 目录 mtime 是 v6.2 插队车道的输入（ChunkEnumerator → isMtimeFastlane）；
        // 曾在适配层恒置 null 致车道在生产 FTP 上失效——mock 仓储的单测测不到这条链
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        cal.clear();
        cal.set(2026, Calendar.SEPTEMBER, 8, 7, 8, 9);
        operations.addDirectory("/root", dir("2026", cal));

        List<RemoteFileSnapshot> entries = repository.listDirectory(ENDPOINT, "/root");

        assertTrue(entries.get(0).isDirectory());
        assertNotNull(entries.get(0).getModifiedTime());
        assertEquals(cal.toInstant(), entries.get(0).getModifiedTime());
    }

    @Test
    void rootPathVariantsNormalizeToSameResult() {
        operations.addDirectory("/root", file("a.dcm", 1));
        List<RemoteFileSnapshot> a = repository.scanTree(ENDPOINT, "/root");
        List<RemoteFileSnapshot> b = repository.scanTree(ENDPOINT, "\\root//");
        assertEquals(a.size(), b.size());
        assertEquals(a.get(0).getKey(), b.get(0).getKey());
    }

    @Test
    void traversalInRootIsRejected() {
        assertThrows(RemoteScanException.class,
                () -> repository.scanTree(ENDPOINT, "/root/../etc"));
        assertThrows(RemoteScanException.class,
                () -> repository.scanTree(ENDPOINT, null));
        assertThrows(RemoteScanException.class,
                () -> repository.scanTree(ENDPOINT, "/ro\0ot"));
    }

    @Test
    void symbolicLinkEntryFailsWholeSnapshot() {
        FTPFile link = new FTPFile();
        link.setType(FTPFile.SYMBOLIC_LINK_TYPE);
        link.setName("escape");
        operations.addDirectory("/root", file("a.dcm", 1), link);
        assertThrows(RemoteScanException.class, () -> repository.scanTree(ENDPOINT, "/root"));
    }

    @Test
    void unknownTypeEntryFailsWholeSnapshot() {
        FTPFile unknown = new FTPFile();
        unknown.setType(FTPFile.UNKNOWN_TYPE);
        unknown.setName("mystery");
        operations.addDirectory("/root", unknown);
        assertThrows(RemoteScanException.class, () -> repository.scanTree(ENDPOINT, "/root"));
    }

    @Test
    void listingFailureFailsWholeSnapshotNoPartialResults() {
        operations.addDirectory("/root", dir("ok"), dir("broken"));
        operations.addDirectory("/root/ok", file("a.dcm", 1));
        operations.failListingOf("/root/broken");

        assertThrows(RemoteScanException.class, () -> repository.scanTree(ENDPOINT, "/root"));
    }

    @Test
    void dotAndDotDotEntriesAreSkipped() {
        operations.addDirectory("/root", dotEntry("."), dotEntry(".."), file("a.dcm", 1));
        assertEquals(1, repository.scanTree(ENDPOINT, "/root").size());
    }

    // ==================== 条目上限（v6.1 可恢复超限） ====================

    @Test
    void entryLimitOverflowThrowsRecoverableLimitSignal() {
        // 三个文件把 out 撑过 limit=2，下钻 d 时抛限信号——
        // 调用方（分块扫描）捕获后 SPLIT 劈子块，不当医院级失败
        operations.addDirectory("/root",
                file("1.dcm", 1), file("2.dcm", 1), file("3.dcm", 1), dir("d"));
        operations.addDirectory("/root/d", file("4.dcm", 1));

        RemoteScanLimitException failure = assertThrows(RemoteScanLimitException.class,
                () -> repository.scanTree(ENDPOINT, "/root", 2));
        assertEquals(2, failure.getEntryLimit(), "限信号必须携带触发上限");
    }

    @Test
    void entriesWithinLimitScanNormally() {
        operations.addDirectory("/root", file("1.dcm", 1), file("2.dcm", 1));
        assertEquals(2, repository.scanTree(ENDPOINT, "/root", 2).size(),
                "恰好等于上限不算超限");
    }

    @Test
    void nonPositiveLimitIsRejected() {
        operations.addDirectory("/root", file("a.dcm", 1));
        assertThrows(RemoteScanException.class,
                () -> repository.scanTree(ENDPOINT, "/root", 0));
        assertThrows(RemoteScanException.class,
                () -> repository.scanTree(ENDPOINT, "/root", -1));
    }

    // ==================== 单层列举（v6.1 块枚举） ====================

    @Test
    void listDirectoryReturnsSingleLevelSortedEntries() {
        operations.addDirectory("/root", file("z.dcm", 5), dir("a"), file("m.dcm", 6));
        operations.addDirectory("/root/a", file("deep.dcm", 1)); // 不得下钻

        List<RemoteFileSnapshot> entries = repository.listDirectory(ENDPOINT, "/root");

        List<String> paths = new ArrayList<>();
        for (RemoteFileSnapshot entry : entries) {
            paths.add(entry.getKey().getRemoteRelativePath()
                    + (entry.isDirectory() ? "/" : ""));
        }
        assertEquals(java.util.Arrays.asList("root/a/", "root/m.dcm", "root/z.dcm"),
                paths, "单层、排序、键相对端点根、目录带斜杠占位");
        assertEquals("/root", entries.get(0).getSeriesPath());
    }

    @Test
    void listDirectoryOutsideEndpointRootIsRejected() {
        FtpEndpoint baseScoped = FtpEndpoint.builder()
                .endpointId("e1").host("ftp.test").port(21)
                .username("u").password("p")
                .remoteRoot("/base").build();
        operations.addDirectory("/other", file("x.dcm", 1));
        assertThrows(RemoteScanException.class,
                () -> repository.listDirectory(baseScoped, "/other"));
    }

    @Test
    void listDirectoryRejectsSymlinkAndDotEntries() {
        FTPFile link = new FTPFile();
        link.setType(FTPFile.SYMBOLIC_LINK_TYPE);
        link.setName("escape");
        operations.addDirectory("/root", dotEntry("."), dotEntry(".."), link);
        assertThrows(RemoteScanException.class,
                () -> repository.listDirectory(ENDPOINT, "/root"));
    }

    @Test
    void listDirectoryFailureThrowsWithoutPartialResults() {
        operations.addDirectory("/root", file("a.dcm", 1));
        operations.failListingOf("/root");
        assertThrows(RemoteScanException.class,
                () -> repository.listDirectory(ENDPOINT, "/root"));
    }

    // ==================== 下载（F-06 批会话） ====================

    @Test
    void downloadStreamsContentWithReceipt() throws IOException {
        byte[] content = "dicom-bytes-123".getBytes(StandardCharsets.UTF_8);
        operations.fileContent.put("/root/s1/1.dcm", content);
        RemoteFileSnapshot source = snapshotOf("root/s1/1.dcm");
        Path part = localDir.resolve("1.part");

        TransferReceipt receipt;
        try (RemoteFileRepository.DownloadSession session =
                     repository.openDownloadSession(ENDPOINT)) {
            receipt = session.download(source, part);
        }

        assertEquals(content.length, receipt.getBytesTransferred());
        assertEquals(IntegrityDigest.sha256(content), receipt.getSha256());
        assertEquals(IntegrityDigest.sha256(part), receipt.getSha256(),
                "落盘字节与回执一致");
        assertEquals(1, sessionOpens, "单文件也只登录一次");
    }

    @Test
    void batchDownloadReusesSingleLoginAcrossFiles() throws IOException {
        operations.fileContent.put("/root/s1/1.dcm", "a".getBytes(StandardCharsets.UTF_8));
        operations.fileContent.put("/root/s1/2.dcm", "bb".getBytes(StandardCharsets.UTF_8));

        try (RemoteFileRepository.DownloadSession session =
                     repository.openDownloadSession(ENDPOINT)) {
            session.download(snapshotOf("root/s1/1.dcm"), localDir.resolve("1.part"));
            session.download(snapshotOf("root/s1/2.dcm"), localDir.resolve("2.part"));
        }

        assertEquals(1, sessionOpens, "一批多文件复用同一条连接（F-06）");
    }

    @Test
    void sessionClosedWithoutDownloadNeverLogsIn() throws IOException {
        RemoteFileRepository.DownloadSession session = repository.openDownloadSession(ENDPOINT);
        session.close();
        session.close(); // 幂等
        assertEquals(0, sessionOpens, "惰性建连：无下载则零登录");
    }

    @Test
    void staleConnectionReconnectsOnceAndRetriesCurrentFile() throws IOException {
        operations.fileContent.put("/root/s1/1.dcm", "x".getBytes(StandardCharsets.UTF_8));
        operations.retrieveFailuresRemaining = 1; // 首次 RETR 断线，重连后成功

        TransferReceipt receipt;
        try (RemoteFileRepository.DownloadSession session =
                     repository.openDownloadSession(ENDPOINT)) {
            receipt = session.download(snapshotOf("root/s1/1.dcm"), localDir.resolve("r.part"));
        }

        assertEquals(1, receipt.getBytesTransferred(), "断线文件重传成功");
        assertEquals(2, sessionOpens, "失效重连恰好一次");
    }

    @Test
    void downloadSizeMismatchFails() throws IOException {
        operations.fileContent.put("/root/s1/1.dcm",
                "actual-content".getBytes(StandardCharsets.UTF_8));
        operations.sizeOverride.put("/root/s1/1.dcm", 999L); // 服务器 SIZE 与流不一致

        assertThrows(TransferVerificationException.class, () -> {
            try (RemoteFileRepository.DownloadSession session =
                         repository.openDownloadSession(ENDPOINT)) {
                session.download(snapshotOf("root/s1/1.dcm"), localDir.resolve("1.part"));
            }
        });
    }

    @Test
    void downloadIncompletePendingCommandFails() throws IOException {
        operations.fileContent.put("/root/s1/1.dcm", "x".getBytes(StandardCharsets.UTF_8));
        operations.completePendingResult = false;

        assertThrows(TransferVerificationException.class, () -> {
            try (RemoteFileRepository.DownloadSession session =
                         repository.openDownloadSession(ENDPOINT)) {
                session.download(snapshotOf("root/s1/1.dcm"), localDir.resolve("1.part"));
            }
        });
    }

    @Test
    void downloadMissingFileFails() {
        RemoteFileSnapshot source = snapshotOf("root/s1/nope.dcm");
        try (RemoteFileRepository.DownloadSession session =
                     repository.openDownloadSession(ENDPOINT)) {
            assertThrows(TransferVerificationException.class,
                    () -> session.download(source, localDir.resolve("x.part")));
        }
        assertEquals(2, sessionOpens, "确定性失败也走一次重连重传，随后按原语义上抛");
    }

    // ==================== 会话独占 ====================

    @Test
    void sessionRejectsCrossThreadUse() throws Exception {
        FtpSession session = new FtpSession(operations, ENDPOINT);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> result = pool.submit((Callable<Object>) () ->
                    session.downloadTo("/root/1.dcm", localDir.resolve("cross.part")));
            java.util.concurrent.ExecutionException failure =
                    assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> result.get(10, TimeUnit.SECONDS));
            assertEquals(IllegalStateException.class, failure.getCause().getClass(),
                    "非属主线程必须被拒绝");
        } finally {
            pool.shutdownNow();
        }
    }

    // ==================== helpers ====================

    /** 构造下载用快照条目：键相对端点根 "/"（绝对路径 = "/" + relative） */
    private RemoteFileSnapshot snapshotOf(String relative) {
        return new com.ykys.dicomparser.domain.model.RemoteFileSnapshot(
                new com.ykys.dicomparser.domain.model.RemoteFileKey("e1", relative),
                new java.util.TreeSet<>(),
                "/root",
                0L,
                null,
                null,
                false);
    }

    private static FTPFile file(String name, long size) {
        FTPFile f = new FTPFile();
        f.setType(FTPFile.FILE_TYPE);
        f.setName(name);
        f.setSize(size);
        return f;
    }

    private static FTPFile file(String name, long size, Calendar timestamp) {
        FTPFile f = file(name, size);
        f.setTimestamp(timestamp);
        return f;
    }

    private static FTPFile dir(String name) {
        FTPFile f = new FTPFile();
        f.setType(FTPFile.DIRECTORY_TYPE);
        f.setName(name);
        return f;
    }

    private static FTPFile dir(String name, Calendar timestamp) {
        FTPFile f = dir(name);
        f.setTimestamp(timestamp);
        return f;
    }

    private static FTPFile dotEntry(String name) {
        FTPFile f = new FTPFile();
        f.setType(FTPFile.DIRECTORY_TYPE);
        f.setName(name);
        return f;
    }

    /** 内存 FTP：目录树 + 文件内容 + 可注入失败 */
    private static final class FakeFtpOperations implements FtpOperations {

        final Map<String, FTPFile[]> directories = new HashMap<>();
        final Map<String, byte[]> fileContent = new HashMap<>();
        final Map<String, Long> sizeOverride = new HashMap<>();
        final List<String> brokenListings = new ArrayList<>();
        boolean completePendingResult = true;
        int retrieveFailuresRemaining;
        long restartOffset;

        void addDirectory(String path, FTPFile... entries) {
            directories.put(path, entries);
        }

        void addDirectoryIfAbsent(String path) {
            if (!directories.containsKey(path)) {
                directories.put(path, new FTPFile[0]);
            }
        }

        void failListingOf(String path) {
            brokenListings.add(path);
        }

        @Override
        public void connectAndLogin(FtpEndpoint endpoint) throws IOException {
            // 假实现：无条件成功
        }

        @Override
        public FTPFile[] listFiles(String remoteDirectory) throws IOException {
            if (brokenListings.contains(remoteDirectory)) {
                throw new IOException("LIST failed (550 permission denied): " + remoteDirectory);
            }
            FTPFile[] entries = directories.get(remoteDirectory);
            if (entries == null) {
                throw new IOException("no such directory: " + remoteDirectory);
            }
            return entries;
        }

        @Override
        public InputStream openRetrieveStream(String remotePath) throws IOException {
            if (retrieveFailuresRemaining > 0) {
                retrieveFailuresRemaining--;
                throw new IOException("connection reset during RETR: " + remotePath);
            }
            byte[] content = fileContent.get(remotePath);
            if (content == null) {
                throw new IOException("RETR failed (550 permission denied): " + remotePath);
            }
            if (restartOffset > 0 && restartOffset < content.length) {
                return new ByteArrayInputStream(
                        Arrays.copyOfRange(content, (int) restartOffset, content.length));
            }
            return new ByteArrayInputStream(content);
        }

        @Override
        public boolean completePendingCommand() throws IOException {
            return completePendingResult;
        }

        @Override
        public void setRestartOffset(long offset) {
            restartOffset = offset;
        }

        @Override
        public long size(String remotePath) throws IOException {
            Long override = sizeOverride.get(remotePath);
            if (override != null) {
                return override;
            }
            byte[] content = fileContent.get(remotePath);
            return content == null ? -1L : content.length;
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public void closeQuietly() {
        }
    }
}
