package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.support.FtpEndpointResolver;
import com.ykys.dicomparser.config.FTPConfig;
import com.ykys.dicomparser.common.RemoteScanException;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.policy.FtpFailurePolicy;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.port.RemoteFileRepository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.testsupport.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 检查快照服务（代码设计 6.4，v6 直扫）：扫描根=端点根+台账路径、无候选注入、键冲突拒绝 */
class BatchSnapshotServiceTest {

    private FakeRemoteRepository remote;
    private FtpFailurePolicy ftpFailurePolicy;
    private BatchSnapshotService service;
    private PathSafetyPolicy pathSafety;

    @BeforeEach
    void setUp() {
        remote = new FakeRemoteRepository();
        ftpFailurePolicy = Mockito.mock(FtpFailurePolicy.class);
        pathSafety = new PathSafetyPolicy();
        service = new BatchSnapshotService(remote,
                resolver("FTP", "10.0.0.1", "/"),
                ftpFailurePolicy,
                new MutableClock(Instant.now()));
    }

    @Test
    void scansLedgerRootUnderRootEndpoint() {
        // 端点根为 /：扫描根 = / + remote_study_root；条目 seriesPath=绝对扫描根
        remote.filesByRoot.put("/st/a", entries("/st/a", "st/a/1.dcm", "st/a/2.dcm"));
        BatchSnapshot snapshot = service.scan(job("st/a"), profile("FTP"));
        assertEquals(2, snapshot.fileCount());
        assertEquals(1, remote.scanCalls.size());
        assertEquals("/st/a", remote.scanCalls.get(0));
        RemoteFileSnapshot one = snapshot.getFiles().get(new RemoteFileKey("FTP", "st/a/1.dcm"));
        assertEquals("/st/a", one.getSeriesPath());
        assertTrue(one.getCandidateSeriesInstanceUids().isEmpty()); // v6 无候选注入
        verify(ftpFailurePolicy).onConnectionSuccess("FTP");
    }

    @Test
    void scansLedgerRootUnderNonRootEndpoint() {
        // xxx11 类端点：根 /remote-root，扫描根 = 端点根 + / + 台账路径
        service = new BatchSnapshotService(remote,
                resolver("SH", "10.0.0.2", "/remote-root"),
                ftpFailurePolicy,
                new MutableClock(Instant.now()));
        remote.filesByRoot.put("/remote-root/st/a", entries("/remote-root/st/a", "st/a/1.dcm"));
        BatchSnapshot snapshot = service.scan(job("st/a"), profile("SH"));
        RemoteFileSnapshot file = snapshot.getFiles().get(new RemoteFileKey("SH", "st/a/1.dcm"));
        assertEquals("/remote-root/st/a", file.getSeriesPath());
        assertEquals("/remote-root/st/a", remote.scanCalls.get(0));
    }

    @Test
    void scansLedgerRootWithDiscoveryRootConfigured() {
        // discoveryRoot 非空（2026-09-10 审核坐标割裂修复）：台账 root 相对
        // 发现根，扫描根必须拼回发现根段——否则扫错目录（错根下永远空）
        HospitalProfile scoped = HospitalProfile.builder().hospitalCode("xxx2")
                .domainId("dom").finalRoot("/data/final")
                .discovery(HospitalProfile.DiscoverySettings.builder()
                        .ftpCode("FTP").discoveryRoot("pacs").build())
                .build();
        remote.filesByRoot.put("/pacs/st/a", entries("/pacs/st/a", "pacs/st/a/1.dcm"));
        BatchSnapshot snapshot = service.scan(job("st/a"), scoped);
        assertEquals(1, snapshot.fileCount());
        assertEquals("/pacs/st/a", remote.scanCalls.get(0));
    }

    @Test
    void duplicateFileKeysFailWholeScan() {
        // 扫描结果键重复 = 上游适配器违约，拒绝进快照（不让静默覆盖）
        List<RemoteFileSnapshot> dup = new ArrayList<>();
        dup.add(entry("/st/a", "st/a/1.dcm"));
        dup.add(entry("/st/a", "st/a/1.dcm"));
        remote.filesByRoot.put("/st/a", dup);
        assertThrows(RemoteScanException.class,
                () -> service.scan(job("st/a"), profile("FTP")));
    }

    @Test
    void blankLedgerRootFailsFast() {
        assertThrows(RemoteScanException.class,
                () -> service.scan(job(" "), profile("FTP")));
    }

    @Test
    void missingFtpCodeFailsWholeScan() {
        assertThrows(RemoteScanException.class,
                () -> service.scan(job("st/a"), profile(" ")));
    }

    @Test
    void scanUsesStudyEntryCeilingNotChunkDefault() {
        // 外审 R2：下载侧扫描根恒为检查根，条目上限=检查层天花板（与发现层
        // 准入同口径），不得回落 20 万块上限——de12ceb 放行的大检查入账后
        // 下载双扫仍撞旧上限＝永远做不完快照
        com.ykys.dicomparser.config.SyncDiscoveryProperties props =
                new com.ykys.dicomparser.config.SyncDiscoveryProperties();
        props.setStudyEntryCeiling(1_234_567);
        service = new BatchSnapshotService(remote,
                resolver("FTP", "10.0.0.1", "/"),
                ftpFailurePolicy,
                new MutableClock(Instant.now()),
                props);
        remote.filesByRoot.put("/st/a", entries("/st/a", "st/a/1.dcm"));
        service.scan(job("st/a"), profile("FTP"));
        assertEquals(Arrays.asList(1_234_567), remote.scanLimits,
                "上限必须取 study-entry-ceiling 配置值");
    }

    @Test
    void scanDefaultsToTwoMillionStudyCeiling() {
        // 缺省配置下也是 200 万检查层天花板（块上限 20 万是另一档）
        remote.filesByRoot.put("/st/a", entries("/st/a", "st/a/1.dcm"));
        service.scan(job("st/a"), profile("FTP"));
        assertEquals(Arrays.asList(2_000_000), remote.scanLimits);
    }

    @Test
    void downloadScanReusesCompleteDiscoveryLedgerWithoutFtpList() {
        SyncArtifactRepository artifacts = Mockito.mock(SyncArtifactRepository.class);
        SyncArtifact artifact = new SyncArtifact();
        artifact.setJobId(7L);
        artifact.setRemotePath("series/1.dcm");
        artifact.setFileSize(42L);
        artifact.setSourceMtime(LocalDateTime.of(2026, 10, 18, 10, 20, 30));
        Map<Long, List<SyncArtifact>> byJob = new HashMap<>();
        byJob.put(7L, Arrays.asList(artifact));
        when(artifacts.findByJobIds(Mockito.anyCollection())).thenReturn(byJob);

        service = new BatchSnapshotService(remote,
                resolver("FTP", "10.0.0.1", "/"),
                ftpFailurePolicy,
                new MutableClock(Instant.parse("2026-10-18T03:00:00Z")),
                new com.ykys.dicomparser.config.SyncDiscoveryProperties(), artifacts);

        BatchSnapshot snapshot = service.scanForDownload(job("st/a"), profile("FTP"));
        RemoteFileSnapshot file = snapshot.getFiles().get(
                new RemoteFileKey("FTP", "st/a/series/1.dcm"));
        assertEquals(42L, file.getSize());
        assertEquals("/st/a", file.getSeriesPath());
        assertEquals(Instant.parse("2026-10-18T02:20:30Z"), file.getModifiedTime());
        assertEquals(0, remote.scanCalls.size());
    }

    @Test
    void downloadScanFallsBackToFtpWhenLedgerFactIsIncomplete() {
        SyncArtifactRepository artifacts = Mockito.mock(SyncArtifactRepository.class);
        SyncArtifact artifact = new SyncArtifact();
        artifact.setJobId(7L);
        artifact.setRemotePath("series/1.dcm");
        artifact.setFileSize(null);
        Map<Long, List<SyncArtifact>> byJob = new HashMap<>();
        byJob.put(7L, Arrays.asList(artifact));
        when(artifacts.findByJobIds(Mockito.anyCollection())).thenReturn(byJob);
        service = new BatchSnapshotService(remote,
                resolver("FTP", "10.0.0.1", "/"),
                ftpFailurePolicy,
                new MutableClock(Instant.now()),
                new com.ykys.dicomparser.config.SyncDiscoveryProperties(), artifacts);
        remote.filesByRoot.put("/st/a", entries("/st/a", "st/a/1.dcm"));

        service.scanForDownload(job("st/a"), profile("FTP"));
        assertEquals(Arrays.asList("/st/a"), remote.scanCalls);
    }

    // ==================== 夹具 ====================

    private FtpEndpointResolver resolver(String code, String host, String remotePath) {
        FTPConfig config = new FTPConfig();
        FTPConfig.FTPItem item = new FTPConfig.FTPItem();
        item.setName(code);
        item.setCode(code);
        item.setServer(host);
        item.setPort(21);
        item.setUsername("u");
        item.setPassword("p");
        item.setRemotePath(remotePath);
        item.setIgnoreLogin(true);
        List<FTPConfig.FTPItem> items = new ArrayList<FTPConfig.FTPItem>();
        items.add(item);
        config.setFtps(items);
        return new FtpEndpointResolver(config, pathSafety);
    }

    private SyncJob job(String remoteStudyRoot) {
        SyncJob job = new SyncJob();
        job.setId(7L);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot(remoteStudyRoot);
        job.setState("OBSERVING");
        return job;
    }

    private HospitalProfile profile(String ftpCode) {
        return HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .finalRoot("/data/final")
                .discovery(HospitalProfile.DiscoverySettings.builder()
                        .ftpCode(ftpCode).build())
                .build();
    }

    private List<RemoteFileSnapshot> entries(String seriesRoot, String... relativePaths) {
        List<RemoteFileSnapshot> out = new ArrayList<RemoteFileSnapshot>();
        for (String relative : relativePaths) {
            out.add(entry(seriesRoot, relative));
        }
        return out;
    }

    private RemoteFileSnapshot entry(String seriesRoot, String relativePath) {
        return new RemoteFileSnapshot(new RemoteFileKey(
                seriesRoot.startsWith("/remote-root") ? "SH" : "FTP", relativePath),
                new TreeSet<String>(), seriesRoot, 10L, null, null, false);
    }

    /** 记录调用的远端仓储假实现：按扫描根返回预置条目 */
    private static final class FakeRemoteRepository implements RemoteFileRepository {
        final Map<String, List<RemoteFileSnapshot>> filesByRoot = new HashMap<>();
        final List<String> scanCalls = new ArrayList<>();
        final List<Integer> scanLimits = new ArrayList<>();

        public List<RemoteFileSnapshot> scanTree(
                com.ykys.dicomparser.domain.model.FtpEndpoint endpoint, String remoteRoot,
                int entryLimit) {
            scanCalls.add(remoteRoot);
            scanLimits.add(entryLimit);
            List<RemoteFileSnapshot> files = filesByRoot.get(remoteRoot);
            return files == null ? new ArrayList<RemoteFileSnapshot>() : files;
        }

        public List<RemoteFileSnapshot> listDirectory(
                com.ykys.dicomparser.domain.model.FtpEndpoint endpoint, String absoluteDir) {
            throw new UnsupportedOperationException();
        }

        public RemoteFileRepository.DownloadSession openDownloadSession(
                com.ykys.dicomparser.domain.model.FtpEndpoint endpoint) {
            throw new UnsupportedOperationException();
        }
    }
}
