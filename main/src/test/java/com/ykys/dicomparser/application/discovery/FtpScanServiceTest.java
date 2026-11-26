package com.ykys.dicomparser.application.discovery;

import com.ykys.dicomparser.application.discovery.ChunkEnumerator.ChunkRef;
import com.ykys.dicomparser.application.discovery.ChunkEnumerator.Enumeration;
import com.ykys.dicomparser.application.discovery.LedgerUpsertService.DiscoveryLedgerResult;
import com.ykys.dicomparser.application.support.FtpEndpointResolver;
import com.ykys.dicomparser.application.support.ScanProgress;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.common.RemoteScanLimitException;
import com.ykys.dicomparser.config.SyncDiscoveryProperties;
import com.ykys.dicomparser.domain.model.DiscoveryDiff;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.ScanChunk;
import com.ykys.dicomparser.domain.model.ScanCursor;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.policy.FileTypePolicy;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.port.RemoteFileRepository;
import com.ykys.dicomparser.port.ScanChunkRepository;
import com.ykys.dicomparser.port.ScanCursorRepository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 扫描编排单测（4.4，v6.1 分块版）：归组/diff 用真对象，仓储/FTP/枚举器 mock——
 * 覆盖块分诊（新鲜/首扫/和解/跳过/目录 mtime 插队）、预算选择、水位过滤与推进
 * （增量语义不变）、超限劈分与检查层 FAILED、单块失败不炸整轮、空发现事件。
 */
class FtpScanServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Instant T1 = Instant.parse("2026-08-28T01:00:00Z");
    private static final Instant T2 = Instant.parse("2026-08-28T02:00:00Z");
    private static final LocalDateTime NOW = LocalDateTime.ofInstant(T2, ZONE);

    private RemoteFileRepository remoteFileRepository;
    private FtpEndpointResolver endpointResolver;
    private SyncJobRepository jobRepository;
    private SyncArtifactRepository artifactRepository;
    private SyncEventRepository eventRepository;
    private ScanCursorRepository cursorRepository;
    private ScanChunkRepository chunkRepository;
    private ChunkEnumerator chunkEnumerator;
    private LedgerUpsertService ledgerUpsert;
    private SyncMetrics metrics;
    private ScanProgress scanProgress;
    private FtpScanService service;

    @BeforeEach
    void setUp() {
        remoteFileRepository = mock(RemoteFileRepository.class);
        endpointResolver = mock(FtpEndpointResolver.class);
        jobRepository = mock(SyncJobRepository.class);
        artifactRepository = mock(SyncArtifactRepository.class);
        eventRepository = mock(SyncEventRepository.class);
        cursorRepository = mock(ScanCursorRepository.class);
        chunkRepository = mock(ScanChunkRepository.class);
        chunkEnumerator = mock(ChunkEnumerator.class);
        ledgerUpsert = mock(LedgerUpsertService.class);
        metrics = new SyncMetrics();
        scanProgress = new ScanProgress();
        service = new FtpScanService(remoteFileRepository, endpointResolver,
                new StudyDirectoryPolicy(), new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator,
                new SyncDiscoveryProperties(), metrics, scanProgress, Clock.fixed(T2, ZONE));
        when(endpointResolver.resolve("ftp1")).thenReturn(endpoint());
        when(chunkRepository.findByHospital("xxx12")).thenReturn(Collections.emptyList());
        when(chunkEnumerator.enumerate(anyString(), any(), anyString(), anyInt(), anyInt(), anySet(), anySet()))
                .thenReturn(enumeration(0));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), anyString(), anyInt()))
                .thenReturn(Collections.emptyList());
        when(remoteFileRepository.listDirectory(any(FtpEndpoint.class), anyString()))
                .thenReturn(Collections.emptyList());
        when(ledgerUpsert.apply(anyString(), any(DiscoveryDiff.class), any(), anyInt()))
                .thenReturn(new DiscoveryLedgerResult(0, 0, 0, 0, 0));
        when(artifactRepository.findByJobIds(any())).thenReturn(Collections.emptyMap());
        when(jobRepository.selectKnownRoots(anyString(), anyString()))
                .thenReturn(Collections.emptySet());
        when(jobRepository.findByHospitalRoot(anyString(), anyString())).thenReturn(Optional.empty());
        // 扫描批查（2026-09-28，SIX-1 收口后配对形态）：块内目录集合批查返回
        // 请求根→行 Map（键=请求拼写）——未打桩用例=全未知键
        when(jobRepository.findByHospitalRoots(anyString(), any())).thenReturn(Collections.emptyMap());
    }

    @Test
    void profileWithoutDiscoveryIsNoOp() {
        service.scanHospital(profile(null));

        verify(cursorRepository, never()).markScanAttempted(anyString());
        verify(chunkEnumerator, never()).enumerate(anyString(), any(), anyString(), anyInt(), anyInt(), anySet(), anySet());
        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class), anyString(), anyInt());
    }

    @Test
    void fullModeScansChunksWithoutWatermarkFilterAndAdvancesWatermark() {
        HospitalProfile profile = profile(settings("FULL", "incoming", 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        stubEnumeration(chunk("S1", 1), chunk("S2", 1));
        stubChunkFiles("/data/incoming/S1", file("incoming/S1/f1.dcm", 10L, T1));
        stubChunkFiles("/data/incoming/S2", file("incoming/S2/f2.dcm", 20L, T1));

        service.scanHospital(profile);

        // FULL：逐块整扫，不咨询已知键集（无水位过滤）；两块各自过 diff
        verify(jobRepository, never()).selectKnownRoots(anyString(), anyString());
        ArgumentCaptor<DiscoveryDiff> fullCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert, times(2)).apply(eq("xxx12"), fullCaptor.capture(), any(), anyInt());
        assertTrue(allNewStudyRoots(fullCaptor).contains("S1")
                        && allNewStudyRoots(fullCaptor).contains("S2"),
                "FULL 模式两块的新目录都要进 diff");
        verify(chunkRepository).markScanSuccess("xxx12", "S1", 1);
        verify(chunkRepository).markScanSuccess("xxx12", "S2", 1);
        // 水位推进到本轮最大检查目录；不可信 mtime 不维护 mtime 半水位
        verify(cursorRepository).advanceWatermark("xxx12", "S2", null);
        verify(cursorRepository).markScanSuccess("xxx12");
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.SCAN_COMPLETED), anyString());
    }

    @Test
    void incrementalModeFiltersByPathWatermarkWithinChunk() {
        HospitalProfile profile = profile(settings("INCREMENTAL", "incoming", 1, 1));
        // 水位 = S2（相对发现根目录口径）：已知目录 S1 整目录被裁，
        // S2 同目录重入（水位目录本身不裁——pathReuse 观察，不漏不重处理）
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", "S2", null)));
        stubEnumeration(chunk("S1", 1), chunk("S2", 1));
        stubChunkFiles("/data/incoming/S1", file("incoming/S1/f1.dcm", 10L, T1));
        stubChunkFiles("/data/incoming/S2", file("incoming/S2/f2.dcm", 20L, T1));
        when(jobRepository.selectKnownRoots("xxx12", "S1/"))
                .thenReturn(new HashSet<>(Collections.singletonList("S1")));
        when(jobRepository.selectKnownRoots("xxx12", "S2/"))
                .thenReturn(new HashSet<>(Collections.singletonList("S2")));
        when(jobRepository.findByHospitalRoots(eq("xxx12"), any()))
                .thenReturn(Collections.singletonMap("S2", job(2L, "DISCOVERED", "S2")));

        service.scanHospital(profile);

        // 已知键集按块前缀取（S1 整目录在水位内被裁、S2 水位目录重入）
        verify(jobRepository).selectKnownRoots("xxx12", "S1/");
        verify(jobRepository).selectKnownRoots("xxx12", "S2/");
        // diff 只看到 S2 的 f2（S1 被水位裁掉）——通过 upsert 无新目录验证
        ArgumentCaptor<DiscoveryDiff> diffCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert, times(2)).apply(eq("xxx12"), diffCaptor.capture(), any(), anyInt());
        assertEquals(0, countNewStudies(diffCaptor.getAllValues()));
        // 水位推进到本轮最大目录
        verify(cursorRepository).advanceWatermark("xxx12", "S2", null);
    }

    @Test
    void incrementalLoadsLedgerByBatchQueryNotPerRoot() {
        // 扫描批查（2026-09-28 提速）：块内目录台账装载走一次批查
        // （findByHospitalRoots，块粒度），不再逐根点查——千目录块上
        // 省掉 N-1 次数据库往返；Map 键=请求拼写（配对判等在 SQL 侧）
        HospitalProfile profile = profile(settings("INCREMENTAL", "incoming", 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("S1", 1), chunk("S2", 1));
        stubChunkFiles("/data/incoming/S1", file("incoming/S1/f1.dcm", 10L, T1));
        stubChunkFiles("/data/incoming/S2", file("incoming/S2/f2.dcm", 20L, T1));
        when(jobRepository.selectKnownRoots(anyString(), anyString()))
                .thenReturn(new HashSet<>(Arrays.asList("S1", "S2")));
        Map<String, SyncJob> ledger = new LinkedHashMap<String, SyncJob>();
        ledger.put("S1", job(1L, "DISCOVERED", "S1"));
        ledger.put("S2", job(2L, "DISCOVERED", "S2"));
        when(jobRepository.findByHospitalRoots(eq("xxx12"), any())).thenReturn(ledger);

        service.scanHospital(profile);

        verify(jobRepository).findByHospitalRoots(eq("xxx12"),
                eq(new HashSet<>(Collections.singletonList("S1"))));
        verify(jobRepository).findByHospitalRoots(eq("xxx12"),
                eq(new HashSet<>(Collections.singletonList("S2"))));
        verify(jobRepository, never()).findByHospitalRoot(anyString(), anyString());
    }

    @Test
    void batchLedgerMapKeysFollowScanSpellingNotEntitySpelling() {
        // 外审 SIX-1（2026-09-28）收口后的接缝契约：配对判等在仓储/SQL 侧完成
        // （selectRootJobPairs 逐请求根等值查询，见 SyncJobRepositoryImplTest），
        // 本服务只透传仓储返回的 Map——键恒=请求拼写（=扫描拼写），实体保留
        // 库内拼写。桩即配对产物形态：键 studya、实体拼写 StudyA（ci 等值类
        // 命中）。键若被实体拼写替换，下游 diff 精确查找落空，REGISTERED 目录
        // 误判新检查（insertDiscovered 撞 uk 只补 PENDING 事实，REGISTERED→
        // APPENDING 永不触发，新文件进不了追加链且每轮重复）
        HospitalProfile profile = profile(settings("INCREMENTAL", "incoming", 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("studya", 1));
        stubChunkFiles("/data/incoming/studya", file("incoming/studya/f1.dcm", 10L, T1));
        when(jobRepository.selectKnownRoots(anyString(), anyString()))
                .thenReturn(new HashSet<>(Collections.singletonList("studya")));
        when(jobRepository.findByHospitalRoots(eq("xxx12"), any()))
                .thenReturn(Collections.singletonMap("studya", job(7L, "REGISTERED", "StudyA")));

        service.scanHospital(profile);

        ArgumentCaptor<DiscoveryDiff> diffCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Map<String, SyncJob>> ledgerCaptor =
                ArgumentCaptor.forClass((Class) java.util.Map.class);
        verify(ledgerUpsert).apply(eq("xxx12"), diffCaptor.capture(),
                ledgerCaptor.capture(), anyInt());
        // 台账 Map 键=扫描拼写（仓储配对保证），实体拼写不得残留为键
        assertTrue(ledgerCaptor.getValue().keySet()
                        .equals(Collections.singleton("studya")),
                "配对产物键=扫描拼写作键");
        // REGISTERED 目录不误入 newStudies，新文件走已知目录追加分支
        // （changedStudies 载荷=追加触发事实，落账侧据此 CAS 转 APPENDING）
        assertTrue(diffCaptor.getValue().getNewStudies().isEmpty(),
                "REGISTERED 目录不得误判新检查");
        assertTrue(diffCaptor.getValue().getChangedStudies().containsKey("studya"),
                "新文件须进已知目录追加分支");
    }

    @Test
    void ledgerMapMayBindSeveralRequestKeysToSameRow() {
        // 外审 SIX-1 情景 A（同一行多请求拼写）：ci 等值类下两个扫描目录
        // StudyA/studya 都配对到同一台账行（点查时代行为=各键各占一项）。
        // 服务侧不按实体拼写重推键——两键都要在 diff 里按各自拼写走追加
        // 分支，任何一个被实体拼写顶掉都会重复误判新检查
        HospitalProfile profile = profile(settings("INCREMENTAL", "incoming", 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("StudyA", 1), chunk("studya", 1));
        stubChunkFiles("/data/incoming/StudyA", file("incoming/StudyA/f1.dcm", 10L, T1));
        stubChunkFiles("/data/incoming/studya", file("incoming/studya/f2.dcm", 20L, T1));
        when(jobRepository.selectKnownRoots(anyString(), anyString()))
                .thenReturn(new HashSet<>(Arrays.asList("StudyA", "studya")));
        Map<String, SyncJob> paired = new LinkedHashMap<String, SyncJob>();
        SyncJob row = job(7L, "REGISTERED", "StudyA");
        paired.put("StudyA", row);
        paired.put("studya", row);
        when(jobRepository.findByHospitalRoots(eq("xxx12"), any())).thenReturn(paired);

        service.scanHospital(profile);

        ArgumentCaptor<DiscoveryDiff> diffCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert, times(2)).apply(eq("xxx12"), diffCaptor.capture(), any(), anyInt());
        assertTrue(diffCaptor.getAllValues().get(0).getNewStudies().isEmpty()
                        && diffCaptor.getAllValues().get(1).getNewStudies().isEmpty(),
                "两拼写都是已知键，不得误判新检查");
        assertTrue(diffCaptor.getAllValues().get(0).getChangedStudies().containsKey("StudyA")
                        && diffCaptor.getAllValues().get(1).getChangedStudies().containsKey("studya"),
                "各拼写的新文件各自进追加分支");
    }

    @Test
    void incrementalFreshMtimeRescuesEntriesBeforePathWatermark() {
        HospitalProfile profile = profileBuilder(settings("INCREMENTAL", "incoming", 1, 1))
                .trustedModifiedTime(true)
                .build();
        // 水位 = S2（相对发现根目录，mtime=T1），S0/S1/S3 均为已知目录：
        // S0 路径+mtime 都在水位内 → 裁；S1 路径在水位内但 mtime 新 → 留；S3 路径过水位 → 留
        when(cursorRepository.findByHospital("xxx12")).thenReturn(Optional.of(cursor("INCREMENTAL",
                "S2", LocalDateTime.ofInstant(T1, ZONE))));
        stubEnumeration(chunk("S0", 1), chunk("S1", 1), chunk("S3", 1));
        stubChunkFiles("/data/incoming/S0", file("incoming/S0/f0.dcm", 10L, T1));
        stubChunkFiles("/data/incoming/S1", file("incoming/S1/f1.dcm", 10L, T2));
        stubChunkFiles("/data/incoming/S3", file("incoming/S3/f3.dcm", 10L, T1));
        when(jobRepository.selectKnownRoots(eq("xxx12"), anyString()))
                .thenAnswer(invocation -> new HashSet<>(Collections.singletonList(
                        invocation.getArgument(1, String.class).replace("/", ""))));

        service.scanHospital(profile);

        ArgumentCaptor<DiscoveryDiff> diffCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert, times(3)).apply(eq("xxx12"), diffCaptor.capture(), any(), anyInt());
        assertTrue(allNewStudyRoots(diffCaptor).contains("S1"),
                "mtime 新鲜的老路径目录要进 diff");
        assertTrue(!allNewStudyRoots(diffCaptor).contains("S0"),
                "路径与 mtime 都在水位内的条目被裁掉");
        // 可信院 mtime 半水位推到本轮尾部最大 mtime（T2）
        verify(cursorRepository).advanceWatermark("xxx12", "S3",
                LocalDateTime.ofInstant(T2, ZONE));
    }

    @Test
    void incrementalUnknownRootBypassesWatermarkAsInvariant() {
        HospitalProfile profile = profile(settings("INCREMENTAL", "incoming", 1, 1));
        // 水位 = Z、mtime 不可信：新目录 A 字典序远早于水位，但台账无行——
        // 未知键不过滤不变量（§21 #28）：A 必须进 diff/upsert，否则永久漏发现
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", "Z", null)));
        stubEnumeration(chunk("A", 1), chunk("B", 1));
        stubChunkFiles("/data/incoming/A", file("incoming/A/a1.dcm", 10L, T1));
        stubChunkFiles("/data/incoming/B", file("incoming/B/b1.dcm", 10L, T1));
        when(jobRepository.selectKnownRoots("xxx12", "A/"))
                .thenReturn(Collections.emptySet());
        when(jobRepository.selectKnownRoots("xxx12", "B/"))
                .thenReturn(new HashSet<>(Collections.singletonList("B")));

        service.scanHospital(profile);

        ArgumentCaptor<DiscoveryDiff> diffCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert, times(2)).apply(eq("xxx12"), diffCaptor.capture(), any(), anyInt());
        assertTrue(allNewStudyRoots(diffCaptor).contains("A"),
                "未知目录不受水位裁剪，必须进 diff（DISCOVERED）");
        assertTrue(!allNewStudyRoots(diffCaptor).contains("B"),
                "已知目录的旧条目仍按水位裁剪（水位只做已知对象的重复扫描优化）");
    }

    @Test
    void incrementalKeepsEmptiedKnownRootForClearedSourceSignal() {
        // E13：REGISTERED 检查目录被清空只剩目录条目——归组出的空桶是清空信号，
        // 不能被增量轮水位过滤吞掉，必须以空列表进 diff（转 APPENDING 的载荷）
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", "zzz", null)));
        stubEnumeration(chunk("day1", 2));
        stubChunkFiles("/data/day1", dir("day1/S1"));
        when(jobRepository.selectKnownRoots("xxx12", "day1/"))
                .thenReturn(new HashSet<>(Collections.singletonList("day1/S1")));
        when(jobRepository.findByHospitalRoots(eq("xxx12"), any()))
                .thenReturn(Collections.singletonMap("day1/S1", job(7L, "REGISTERED", "day1/S1")));

        service.scanHospital(profile);

        ArgumentCaptor<DiscoveryDiff> diffCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert, times(1)).apply(eq("xxx12"), diffCaptor.capture(), any(), anyInt());
        DiscoveryDiff diff = diffCaptor.getAllValues().get(0);
        assertTrue(diff.getChangedStudies().containsKey("day1/S1"),
                "清空的 REGISTERED 目录必须以空列表进 diff");
        assertTrue(diff.getChangedStudies().get("day1/S1").isEmpty());
        assertEquals(0, diff.getNewStudies().size());
    }

    @Test
    void incrementalDropsKnownRootWhoseFilesAreAllBelowWatermark() {
        // 对照组：空桶放行只救"源端真空"——有文件但全被水位裁掉的目录
        // 维持原丢弃语义（重复扫描优化不变）
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", "zzz", null)));
        stubEnumeration(chunk("day1", 2));
        stubChunkFiles("/data/day1",
                dir("day1/S1"),
                file("day1/S1/f1.dcm", 10L, T1));
        when(jobRepository.selectKnownRoots("xxx12", "day1/"))
                .thenReturn(new HashSet<>(Collections.singletonList("day1/S1")));
        when(jobRepository.findByHospitalRoots(eq("xxx12"), any()))
                .thenReturn(Collections.singletonMap("day1/S1", job(7L, "REGISTERED", "day1/S1")));

        service.scanHospital(profile);

        ArgumentCaptor<DiscoveryDiff> diffCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert, times(1)).apply(eq("xxx12"), diffCaptor.capture(), any(), anyInt());
        DiscoveryDiff diff = diffCaptor.getAllValues().get(0);
        assertTrue(!diff.getChangedStudies().containsKey("day1/S1"),
                "非真空的被裁目录不进 changed");
        assertTrue(!diff.getUnchangedRoots().contains("day1/S1"),
                "水位裁剪发生在 diff 之前，被裁目录不应出现在任何 diff 集合里");
    }

    @Test
    void flatChunkRootEmptiedGetsInjectedBucket() {
        // 平面型（块深=检查深）：扫描根自身不进条目清单，清空后零条目——
        // processChunk 补空桶让清空信号过 diff
        HospitalProfile profile = profile(settings("INCREMENTAL", "incoming", 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", "Z", null)));
        stubEnumeration(chunk("S1", 1));
        stubChunkFiles("/data/incoming/S1");
        when(jobRepository.findByHospitalRoots(eq("xxx12"), any()))
                .thenReturn(Collections.singletonMap("S1", job(7L, "REGISTERED", "S1")));

        service.scanHospital(profile);

        ArgumentCaptor<DiscoveryDiff> diffCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert, times(1)).apply(eq("xxx12"), diffCaptor.capture(), any(), anyInt());
        DiscoveryDiff diff = diffCaptor.getAllValues().get(0);
        assertTrue(diff.getChangedStudies().containsKey("S1"),
                "平面型块根被清空也要发清空信号");
        assertTrue(diff.getChangedStudies().get("S1").isEmpty());
    }

    @Test
    void freshCalendarChunkRescansWithoutWatermarkFilter() {
        // 日历块新鲜窗（缺省 30 天）：整块重扫不做水位过滤——罩住
        // 无补零月份字典序错位与块内迟到文件
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", "Z", null)));
        stubEnumeration(chunk("D/2026/08/27", 2));
        stubChunkFiles("/data/D/2026/08/27", file("D/2026/08/27/S1/f1.dcm", 10L, T1));
        // 该块昨天已成功（不触发和解），但日历新鲜 → 仍入选且走整块语义
        ScanChunk row = chunkRow("D/2026/08/27", 2);
        row.setLastSuccessAt(NOW.minusDays(1));
        row.setLastScanAt(NOW.minusDays(1));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                eq("/data/D/2026/08/27"), anyInt());
        verify(jobRepository, never()).selectKnownRoots(anyString(), anyString());
        ArgumentCaptor<DiscoveryDiff> diffCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert).apply(eq("xxx12"), diffCaptor.capture(), any(), anyInt());
        // study-dir-depth=2：检查目录 = D/2026（块内首两层），水位 Z 以下的它仍要进 diff
        assertTrue(diffCaptor.getValue().getNewStudies().containsKey("D/2026"),
                "新鲜块内水位以下的目录也要进 diff");
    }

    @Test
    void recentlySucceededNonFreshChunkIsSkipped() {
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("D/2026/01/15", 2));
        ScanChunk row = chunkRow("D/2026/01/15", 2);
        row.setLastSuccessAt(NOW.minusHours(1));
        row.setLastScanAt(NOW.minusHours(1));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class), anyString(), anyInt());
        verify(chunkRepository, never()).markScanSuccess(anyString(), anyString(), anyInt());
        // 稳态轮（无未扫对象）不算空发现，也照常落轮成功
        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.SCAN_EMPTY_DISCOVERY), anyString());
        verify(cursorRepository).markScanSuccess("xxx12");
    }

    @Test
    void retryGuardSkipsChunkScannedMinutesAgo() {
        // 防热循环（D15-0002 教训）：刚失败/刚扫过的块 10 分钟内不再入选，
        // 即使和解条件早已满足
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("G1", 1));
        ScanChunk row = chunkRow("G1", 1);
        row.setLastSuccessAt(NOW.minusDays(10));
        row.setLastScanAt(NOW.minusMinutes(5));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class), anyString(), anyInt());
    }

    @Test
    void retryGuardWindowHonorsConfiguredSeconds() {
        // 守卫窗可配（缺省 600 不动生产）：配 1s 后，5 分钟前扫过的块不再被守卫拦
        // ——黑盒测试集 1s 节奏下"用例内二次发现"（同目录追加/重投）的前提
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setChunkRetryGuardSeconds(1);
        service = new FtpScanService(remoteFileRepository, endpointResolver,
                new StudyDirectoryPolicy(), new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator, properties, metrics, scanProgress,
                Clock.fixed(T2, ZONE));
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("G1", 1));
        ScanChunk row = chunkRow("G1", 1);
        row.setLastSuccessAt(NOW.minusDays(10));
        row.setLastScanAt(NOW.minusMinutes(5));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository).scanTree(any(FtpEndpoint.class), eq("/data/G1"), anyInt());
    }

    @Test
    void retryGuardNonPositiveFallsBackToDefault() {
        // 非正值回落缺省 600：不存在"配 0 关守卫"通道（关掉=D15-0002 热循环复活）
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setChunkRetryGuardSeconds(0);
        assertEquals(600, properties.getChunkRetryGuardSeconds());
    }

    @Test
    void reconcilePicksAtMostTwoChunksPerRound() {
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("G1", 1), chunk("G2", 1), chunk("G3", 1));
        List<ScanChunk> rows = new ArrayList<ScanChunk>();
        for (String name : Arrays.asList("G1", "G2", "G3")) {
            ScanChunk row = chunkRow(name, 1);
            row.setLastSuccessAt(NOW.minusDays(10));
            row.setLastScanAt(NOW.minusHours(2));
            rows.add(row);
        }
        when(chunkRepository.findByHospital("xxx12")).thenReturn(rows);

        service.scanHospital(profile);

        verify(remoteFileRepository, times(2)).scanTree(any(FtpEndpoint.class), anyString(), anyInt());
        verify(chunkRepository, times(2)).markScanSuccess(anyString(), anyString(), anyInt());
    }

    @Test
    void reconcileChunkWithNewEvidenceEmitsEvent() {
        // 和解块 = 7 天前完整扫过的已知地盘，捞到新文件 = 实时层漏网显形：
        // 已知 REGISTERED 目录来了新路径 f2（f1 原样重见），事件带计数打标
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("G1", 1));
        ScanChunk row = chunkRow("G1", 1);
        row.setLastSuccessAt(NOW.minusDays(10));
        row.setLastScanAt(NOW.minusHours(2));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));
        stubChunkFiles("/data/G1",
                file("G1/f1.dcm", 10L, T1), file("G1/f2.dcm", 20L, T1));
        when(jobRepository.findByHospitalRoots(eq("xxx12"), any()))
                .thenReturn(Collections.singletonMap("G1", job(2L, "REGISTERED", "G1")));
        when(artifactRepository.findByJobIds(any()))
                .thenReturn(Collections.singletonMap(2L,
                        Collections.singletonList(artifact("f1.dcm", 10L, T1))));
        when(ledgerUpsert.apply(eq("xxx12"), any(DiscoveryDiff.class), any(), anyInt()))
                .thenReturn(new DiscoveryLedgerResult(0, 1, 0, 0, 0));

        service.scanHospital(profile);

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.RECONCILE_NEW_EVIDENCE), detail.capture());
        assertTrue(detail.getValue().contains("changed=1")
                        && detail.getValue().contains("appending=1"),
                "事件带新证据计数: " + detail.getValue());
    }

    @Test
    void reconcileChunkWithoutNewEvidenceEmitsNoEvent() {
        // 稳态和解块：内容与台账完全一致（含 mtime/size 原样重见）→ 不打标
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("G1", 1));
        ScanChunk row = chunkRow("G1", 1);
        row.setLastSuccessAt(NOW.minusDays(10));
        row.setLastScanAt(NOW.minusHours(2));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));
        stubChunkFiles("/data/G1", file("G1/f1.dcm", 10L, T1));
        when(jobRepository.findByHospitalRoots(eq("xxx12"), any()))
                .thenReturn(Collections.singletonMap("G1", job(2L, "DISCOVERED", "G1")));
        when(artifactRepository.findByJobIds(any()))
                .thenReturn(Collections.singletonMap(2L,
                        Collections.singletonList(artifact("f1.dcm", 10L, T1))));

        service.scanHospital(profile);

        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.RECONCILE_NEW_EVIDENCE), anyString());
    }

    @Test
    void freshChunkNewEvidenceDoesNotEmitReconcileEvent() {
        // 新鲜日历块/首扫块的新证据是常态发现，不打和解标（只有优先级 3 打）
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", "Z", null)));
        stubEnumeration(chunk("D/2026/08/27", 2));
        stubChunkFiles("/data/D/2026/08/27", file("D/2026/08/27/S1/f1.dcm", 10L, T1));
        ScanChunk row = chunkRow("D/2026/08/27", 2);
        row.setLastSuccessAt(NOW.minusDays(1));
        row.setLastScanAt(NOW.minusDays(1));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(jobRepository, never()).selectKnownRoots(anyString(), anyString());
        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.RECONCILE_NEW_EVIDENCE), anyString());
    }

    // ==================== v6.1.1：目录 mtime 插队车道 ====================

    @Test
    void mtimeFastlaneRescansOutdatedChunkWithNewerDirectoryMtime() {
        // 插队车道：新鲜窗外（1 月块）且不满和解窗（5 天前才成功，本该整块跳过）
        // 的块，枚举带目录 mtime 晚于 last_scan_at → 当轮优先级 1 整块重扫
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2, true));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("D/2026/01/15", 2, T2));
        ScanChunk row = chunkRow("D/2026/01/15", 2);
        row.setLastSuccessAt(NOW.minusDays(5));
        row.setLastScanAt(NOW.minusDays(5));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                eq("/data/D/2026/01/15"), anyInt());
        verify(chunkRepository).markScanSuccess("xxx12", "D/2026/01/15", 0);
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_MTIME_FASTLANE), detail.capture());
        assertTrue(detail.getValue().contains("path=D/2026/01/15")
                        && detail.getValue().contains("lastScan="),
                "插队事件带块路径与两侧时间: " + detail.getValue());
    }

    @Test
    void mtimeFastlaneOffKeepsLegacySkipExactly() {
        // 开关缺省关 = 零行为变化：同样的"mtime 更新但不满和解窗"走老路整块跳过
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("D/2026/01/15", 2, T2));
        ScanChunk row = chunkRow("D/2026/01/15", 2);
        row.setLastSuccessAt(NOW.minusDays(5));
        row.setLastScanAt(NOW.minusDays(5));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class),
                anyString(), anyInt());
        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.CHUNK_MTIME_FASTLANE), anyString());
    }

    // ==================== 10-15 xxx1 扣留根治：块卡死看门狗 ====================

    @Test
    void chunkStallWatchdogReleasesRoundAndRecordsEvent() throws Exception {
        // 单块卡死（scanTree 永不返回＝控制通道读无响应的半开连接形态）：
        // 看门狗 stallTimeout 到点放行本轮——上抛走医院级失败退避（守卫释放、
        // 下轮重试）＋打 CHUNK_SCAN_WATCHDOG 事件；旧行为 take() 无限等＝
        // 医院扫描面停摆＋块池泄漏（生产 896/1078 池残留实证）
        SyncDiscoveryProperties props = new SyncDiscoveryProperties();
        props.setChunkStallTimeoutSeconds(1);
        FtpScanService watchdogService = new FtpScanService(remoteFileRepository,
                endpointResolver, new StudyDirectoryPolicy(),
                new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator,
                props, metrics, scanProgress, Clock.fixed(T2, ZONE));
        HospitalProfile profile = profileBuilder(
                settings("FULL", "incoming", 1, 1).toBuilder().scanConcurrency(4).build())
                .build();
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        stubEnumeration(chunk("S1", 1));
        final CountDownLatch hold = new CountDownLatch(1);
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), anyString(), anyInt()))
                .thenAnswer(invocation -> {
                    hold.await(); // 模拟 socketRead0 永卡：不响应 interrupt
                    return Collections.emptyList();
                });

        long startNanos = System.nanoTime();
        try {
            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                    () -> watchdogService.scanHospital(profile));
            assertTrue(thrown.getMessage().contains("看门狗"),
                    "异常带看门狗语义: " + thrown.getMessage());
            assertTrue(System.nanoTime() - startNanos < 30_000_000_000L,
                    "秒级放行（stall=1s），非无限等");
            ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
            verify(eventRepository).record(isNull(), eq("xxx12"),
                    eq(SyncEventTypes.CHUNK_SCAN_WATCHDOG), detail.capture());
            assertTrue(detail.getValue().contains("stallTimeoutSeconds=1")
                            && detail.getValue().contains("active=1"),
                    "事件带卡死现场: " + detail.getValue());
        } finally {
            hold.countDown(); // 放行卡住线程（shutdownNow 的 interrupt 已可结束它）
        }
    }

    @Test
    void chunkStallWatchdogNotTriggeredWhenChunkCompletesInTime() {
        // 帽内正常完成零行为变化：看门狗不触发、无事件、正常返回
        SyncDiscoveryProperties props = new SyncDiscoveryProperties();
        props.setChunkStallTimeoutSeconds(60);
        FtpScanService watchdogService = new FtpScanService(remoteFileRepository,
                endpointResolver, new StudyDirectoryPolicy(),
                new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator,
                props, metrics, scanProgress, Clock.fixed(T2, ZONE));
        HospitalProfile profile = profileBuilder(
                settings("FULL", "incoming", 1, 1).toBuilder().scanConcurrency(4).build())
                .build();
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        stubEnumeration(chunk("S1", 1));
        stubChunkFiles("/data/incoming/S1", file("incoming/S1/f1.dcm", 10L, T1));

        watchdogService.scanHospital(profile);

        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.CHUNK_SCAN_WATCHDOG), anyString());
        verify(chunkRepository).markScanSuccess("xxx12", "S1", 1);
    }

    @Test
    void lateWorkerSuccessIsFencedAfterRoundCancelled() throws Exception {
        // 外审 R3 写栅栏（迟到成功面）：看门狗放行本轮后，卡住的块线程才跑完
        // 列举并成功返回——旧轮已作废，apply/markScanSuccess 都不得落账（旧快照
        // 与新轮并发落账＝覆盖竞态），块留待下轮重扫。卡住线程用不响应 interrupt
        // 的自旋模拟 socketRead0 永卡（reap 窗 1s 内不退＝生产真实形态，只靠
        // 写栅栏兜底）；放行后线程必须能跑完栅栏 return 正常退出
        SyncDiscoveryProperties props = new SyncDiscoveryProperties();
        props.setChunkStallTimeoutSeconds(1);
        props.setChunkPoolReapSeconds(1);
        FtpScanService fencedService = new FtpScanService(remoteFileRepository,
                endpointResolver, new StudyDirectoryPolicy(),
                new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator,
                props, metrics, scanProgress, Clock.fixed(T2, ZONE));
        HospitalProfile profile = profileBuilder(
                settings("FULL", "incoming", 1, 1).toBuilder().scanConcurrency(4).build())
                .build();
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        stubEnumeration(chunk("S1", 1));
        final AtomicBoolean release = new AtomicBoolean(false);
        final AtomicReference<Thread> worker = new AtomicReference<Thread>();
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), anyString(), anyInt()))
                .thenAnswer(invocation -> {
                    worker.set(Thread.currentThread());
                    while (!release.get()) {
                        LockSupport.parkNanos(50_000_000L); // 自旋等＝不响应 interrupt
                    }
                    Thread.interrupted(); // 吃掉 shutdownNow 置的中断位（迟到成功面）
                    return Collections.singletonList(file("incoming/S1/f1.dcm", 10L, T1));
                });

        try {
            assertThrows(IllegalStateException.class,
                    () -> fencedService.scanHospital(profile));
        } finally {
            release.set(true); // 放行迟到线程，让其带成功结果走完扫描路径
        }
        Thread late = worker.get();
        assertNotNull(late, "块线程应已起跑（看门狗超时前提=块在途）");
        late.join(5000);
        assertTrue(!late.isAlive(), "迟到线程放行后应退出（栅栏丢弃结果即 return）");

        verify(ledgerUpsert, never()).apply(anyString(), any(DiscoveryDiff.class), any(), anyInt());
        verify(chunkRepository, never()).markScanSuccess(eq("xxx12"), anyString(), anyInt());
        assertEquals(1L, metrics.snapshot().get(
                        "sync_chunk_scan_total{hospital=xxx12, outcome=abandoned}"),
                "迟到成功由写栅栏丢弃并记 abandoned（下轮重扫）");
    }

    @Test
    void lateWorkerFailureIsFencedAfterRoundCancelled() throws Exception {
        // 外审 R3 写栅栏（迟到失败面）：看门狗放行后块线程才炸出失败——旧轮已
        // 作废，失败计数/失败事件/劈分都不得落账：迟到失败非块自身问题，污染
        // fail_count 会误触 STALLED 告警与连续失败劈分（把可下轮重扫的块劈成
        // 退役父块）
        SyncDiscoveryProperties props = new SyncDiscoveryProperties();
        props.setChunkStallTimeoutSeconds(1);
        props.setChunkPoolReapSeconds(1);
        FtpScanService fencedService = new FtpScanService(remoteFileRepository,
                endpointResolver, new StudyDirectoryPolicy(),
                new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator,
                props, metrics, scanProgress, Clock.fixed(T2, ZONE));
        HospitalProfile profile = profileBuilder(
                settings("FULL", "incoming", 1, 1).toBuilder().scanConcurrency(4).build())
                .build();
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        stubEnumeration(chunk("S1", 1));
        final AtomicBoolean release = new AtomicBoolean(false);
        final AtomicReference<Thread> worker = new AtomicReference<Thread>();
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), anyString(), anyInt()))
                .thenAnswer(invocation -> {
                    worker.set(Thread.currentThread());
                    while (!release.get()) {
                        LockSupport.parkNanos(50_000_000L);
                    }
                    Thread.interrupted(); // 吃掉中断位再抛（迟到失败面）
                    throw new RuntimeException("迟到的失败（放行后炸出）");
                });

        try {
            assertThrows(IllegalStateException.class,
                    () -> fencedService.scanHospital(profile));
        } finally {
            release.set(true); // 放行迟到线程，让其带失败走完 catch 路径
        }
        Thread late = worker.get();
        assertNotNull(late, "块线程应已起跑（看门狗超时前提=块在途）");
        late.join(5000);
        assertTrue(!late.isAlive(), "迟到线程放行后应退出（栅栏拦截失败即 return）");

        verify(chunkRepository, never()).markScanFailure(eq("xxx12"), anyString());
        verify(chunkRepository, never()).markSplit(anyString(), anyString());
        verify(eventRepository, never()).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_SCAN_FAILED), anyString());
        assertEquals(1L, metrics.snapshot().get(
                        "sync_chunk_scan_total{hospital=xxx12, outcome=abandoned}"),
                "迟到失败由写栅栏拦截并记 abandoned（下轮重试）");
    }

    @Test
    void cancelDuringLedgerReadFencesApplyCommit() throws Exception {
        // 复审 F3 竞态窗一（检查后取消）：scanTree 后的旁判已通过、块线程
        // 阻塞在 apply 之前的台账批查（栏外纯读）中途轮被看门狗取消——
        // 恢复后 apply/markScanSuccess 不得落账。布尔栅栏时代「检查点过了
        // 就照写」的窗口由写围栏互斥关闭：取消要么先于提交（本栏拦截、
        // 下轮重扫），要么在提交完整落定之后（旧轮在世时的合法写）
        SyncDiscoveryProperties props = new SyncDiscoveryProperties();
        props.setChunkStallTimeoutSeconds(1);
        props.setChunkPoolReapSeconds(1);
        FtpScanService fencedService = new FtpScanService(remoteFileRepository,
                endpointResolver, new StudyDirectoryPolicy(),
                new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator,
                props, metrics, scanProgress, Clock.fixed(T2, ZONE));
        HospitalProfile profile = profileBuilder(
                settings("FULL", "incoming", 1, 1).toBuilder().scanConcurrency(2).build())
                .build();
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        stubEnumeration(chunk("S1", 1));
        stubChunkFiles("/data/incoming/S1", file("incoming/S1/f1.dcm", 10L, T1));
        final AtomicBoolean release = new AtomicBoolean(false);
        final AtomicReference<Thread> worker = new AtomicReference<Thread>();
        when(jobRepository.findByHospitalRoots(eq("xxx12"), any()))
                .thenAnswer(invocation -> {
                    worker.set(Thread.currentThread());
                    while (!release.get()) {
                        LockSupport.parkNanos(50_000_000L); // 按住在 apply 之前的台账读
                    }
                    Thread.interrupted(); // 吃掉 shutdownNow 的中断位
                    return Collections.emptyMap();
                });

        try {
            assertThrows(IllegalStateException.class,
                    () -> fencedService.scanHospital(profile));
        } finally {
            release.set(true); // 取消已落地，放行迟到线程走完提交路径
        }
        Thread late = worker.get();
        assertNotNull(late, "块线程应已跑到台账读（取消落在旁判通过之后）");
        late.join(5000);
        assertTrue(!late.isAlive(), "迟到线程放行后应退出（写围栏拦截提交即 return）");

        verify(ledgerUpsert, never()).apply(anyString(), any(DiscoveryDiff.class), any(), anyInt());
        verify(chunkRepository, never()).markScanSuccess(eq("xxx12"), anyString(), anyInt());
        verify(cursorRepository, never()).advanceWatermark(anyString(), anyString(), any());
        assertEquals(1L, metrics.snapshot().get(
                        "sync_chunk_scan_total{hospital=xxx12, outcome=abandoned}"),
                "取消落在旁判与提交之间：提交由写围栏丢弃并记 abandoned（下轮重扫）");
    }

    @Test
    void cancelDuringSplitListingCreatesNoChildrenAndNoFailCount() throws Exception {
        // 复审 F3 竞态窗二（劈分中途取消）：超限块进入 splitChunk、子目录
        // 列举（栏外慢 FTP 读）尚未返回时轮被看门狗取消——列举返回后不得
        // 建子块/退役父块/计块失败：取消以 RoundAbortedException 独立传播
        // （取消不是块失败，不污染 fail_count）
        SyncDiscoveryProperties props = new SyncDiscoveryProperties();
        props.setChunkStallTimeoutSeconds(1);
        props.setChunkPoolReapSeconds(1);
        FtpScanService fencedService = new FtpScanService(remoteFileRepository,
                endpointResolver, new StudyDirectoryPolicy(),
                new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator,
                props, metrics, scanProgress, Clock.fixed(T2, ZONE));
        HospitalProfile profile = profileBuilder(
                settings("INCREMENTAL", null, 2, 5).toBuilder().scanConcurrency(2).build())
                .build();
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A/2026", 2));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A/2026"), anyInt()))
                .thenThrow(new RemoteScanLimitException("超限", 200_000));
        final AtomicBoolean release = new AtomicBoolean(false);
        final AtomicReference<Thread> worker = new AtomicReference<Thread>();
        when(remoteFileRepository.listDirectory(any(FtpEndpoint.class), eq("/data/A/2026")))
                .thenAnswer(invocation -> {
                    worker.set(Thread.currentThread());
                    while (!release.get()) {
                        LockSupport.parkNanos(50_000_000L); // 列举读到一半轮被取消
                    }
                    Thread.interrupted();
                    return Arrays.asList(dir("01"), dir("02"));
                });

        try {
            assertThrows(IllegalStateException.class,
                    () -> fencedService.scanHospital(profile));
        } finally {
            release.set(true); // 放行迟到列举，让其带着子目录清单返回
        }
        Thread late = worker.get();
        assertNotNull(late, "块线程应已进入劈分子目录列举");
        late.join(5000);
        assertTrue(!late.isAlive(), "迟到线程放行后应退出（RoundAborted 独立传播）");

        verify(chunkRepository, never()).ensureChunk(eq("xxx12"), startsWith("A/2026/"), anyInt());
        verify(chunkRepository, never()).markSplit(anyString(), anyString());
        verify(chunkRepository, never()).markScanFailure(eq("xxx12"), anyString());
        verify(chunkRepository, never()).markFailed(anyString(), anyString());
        assertEquals(1L, metrics.snapshot().get(
                        "sync_chunk_scan_total{hospital=xxx12, outcome=abandoned}"),
                "劈分中途取消＝轮取消而非块失败（子块未建/父块未退役，fail_count 不受污染）");
    }

    @Test
    void slowButProgressingChunkIsNotKilledByStallWatchdog() throws Exception {
        SyncDiscoveryProperties props = new SyncDiscoveryProperties();
        props.setChunkStallTimeoutSeconds(1);
        FtpScanService slowService = new FtpScanService(remoteFileRepository,
                endpointResolver, new StudyDirectoryPolicy(),
                new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator,
                props, metrics, scanProgress, Clock.fixed(T2, ZONE));
        HospitalProfile profile = profileBuilder(
                settings("FULL", "incoming", 1, 1).toBuilder().scanConcurrency(4).build())
                .build();
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        stubEnumeration(chunk("S1", 1));
        // 模拟慢 FTP：每 150ms 完成一个目录列举（工作线程侧 touch 一笔），
        // 10 个目录共 1.5s 超过 1s 帽但进展间隔远小于停滞窗
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), anyString(), anyInt()))
                .thenAnswer(invocation -> {
                    for (int i = 0; i < 10; i++) {
                        Thread.sleep(150);
                        scanProgress.touch(); // 适配器在每次列举完成后触碰（同线程）
                    }
                    return Collections.singletonList(file("incoming/S1/f1.dcm", 10L, T1));
                });

        slowService.scanHospital(profile); // 正常返回：慢而正常不误杀

        verify(chunkRepository).markScanSuccess("xxx12", "S1", 1);
        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.CHUNK_SCAN_WATCHDOG), anyString());
    }

    @Test
    void staleDirectoryMtimeFallsBackToReconcilePath() {
        // 开关开但目录 mtime 早于 last_scan_at（目录上次扫描后没变）：
        // 不插队，按老路走和解（last_success 10 天前 → 优先级 3），不打插队标
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2, true));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        Instant staleMtime = Instant.parse("2026-08-16T02:00:00Z"); // 早于 last_scan 2 天
        stubEnumeration(chunk("D/2026/01/15", 2, staleMtime));
        ScanChunk row = chunkRow("D/2026/01/15", 2);
        row.setLastSuccessAt(NOW.minusDays(10));
        row.setLastScanAt(NOW.minusDays(10));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                eq("/data/D/2026/01/15"), anyInt());
        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.CHUNK_MTIME_FASTLANE), anyString());
    }

    @Test
    void missingDirectoryMtimeFallsBackToReconcilePath() {
        // FTP 未提供目录 mtime（Windows/部分服务端只给名字）：插队车道无输入，
        // 同样走老路和解——mtime 是加速器，缺席不影响正确性
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2, true));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("D/2026/01/15", 2)); // 无 mtime
        ScanChunk row = chunkRow("D/2026/01/15", 2);
        row.setLastSuccessAt(NOW.minusDays(10));
        row.setLastScanAt(NOW.minusDays(10));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                eq("/data/D/2026/01/15"), anyInt());
        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.CHUNK_MTIME_FASTLANE), anyString());
    }

    @Test
    void mtimeFastlaneStillHonorsRetryGuard() {
        // 守卫优先于插队：last_scan_at 5 分钟前（守卫 10 分钟内）的块即使
        // 目录 mtime 更新也不当轮重扫——防热循环门在插队车道之前
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2, true));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("D/2026/01/15", 2, T2));
        ScanChunk row = chunkRow("D/2026/01/15", 2);
        row.setLastSuccessAt(NOW.minusDays(10));
        row.setLastScanAt(NOW.minusMinutes(5));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class),
                anyString(), anyInt());
        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.CHUNK_MTIME_FASTLANE), anyString());
    }

    @Test
    void freshCalendarChunkDoesNotEmitFastlaneEvent() {
        // 日历新鲜块本就每轮整块重扫（新鲜分支在前），插队事件不打——
        // 事件专属"新鲜窗外靠 mtime 抢跑"的语义，不稀释巡检信号
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2, true));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", "Z", null)));
        stubEnumeration(chunk("D/2026/08/27", 2, T2));
        ScanChunk row = chunkRow("D/2026/08/27", 2);
        row.setLastSuccessAt(NOW.minusDays(1));
        row.setLastScanAt(NOW.minusDays(1));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                eq("/data/D/2026/08/27"), anyInt());
        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.CHUNK_MTIME_FASTLANE), anyString());
    }

    // ==================== 9-9 修订：插队硬置顶 + 事件挪至扫后打 ====================

    @Test
    void fastlaneChunkIsTakenDespiteSaturatedBudget() {
        // 9-9 首夜实测形态的回归钉：p1 队列里新鲜大块（条目 50 万、估算 5000s+
        // 远超预算）排在插队块之前——旧算法预算被大块吃光后插队候选整轮跳过、
        // 每轮重分诊空响 7 小时；修订后插队块绕过预算竞争硬置顶轮首
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2, true));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        // 新鲜大块 F1（orderKey=lastSuccessAt 更老 → p1 队首）+ 新鲜窗外插队块 F2
        stubEnumeration(chunk("D/2026/08/27", 2, T2), chunk("D/2026/01/15", 2, T2));
        ScanChunk heavy = chunkRow("D/2026/08/27", 2);
        heavy.setEntryCount(500_000);
        heavy.setLastSuccessAt(NOW.minusDays(40));
        heavy.setLastScanAt(NOW.minusDays(40));
        ScanChunk late = chunkRow("D/2026/01/15", 2);
        late.setLastSuccessAt(NOW.minusDays(5));
        late.setLastScanAt(NOW.minusDays(5));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Arrays.asList(heavy, late));

        service.scanHospital(profile);

        // 插队块被置顶轮首（先扫），新鲜大块照常轮转入选——两块都真扫
        InOrder inOrder = inOrder(remoteFileRepository);
        inOrder.verify(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                eq("/data/D/2026/01/15"), anyInt());
        inOrder.verify(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                eq("/data/D/2026/08/27"), anyInt());
        // 事件在真扫后打（单次、非每轮空响），detail 带触发上下文与捞回计数
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(eventRepository, times(1)).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_MTIME_FASTLANE), detail.capture());
        assertTrue(detail.getValue().contains("path=D/2026/01/15")
                        && detail.getValue().contains("lastScan=")
                        && detail.getValue().contains("new=0"),
                "插队事件带块路径、两侧时间与证据计数: " + detail.getValue());
    }

    @Test
    void fastlaneOverflowBeyondCapFallsBackToRotationCutoff() {
        // 每轮上限缺省 4：第 5 个插队块不置顶，回落 p1 轮转——轮内预算已被
        // 前 4 个置顶块吃满时按 cutoff 跳过（等下轮），事件也不打（未真扫）
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 2, true));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("D/2026/01/01", 2, T2), chunk("D/2026/01/02", 2, T2),
                chunk("D/2026/01/03", 2, T2), chunk("D/2026/01/04", 2, T2),
                chunk("D/2026/01/05", 2, T2));
        java.util.List<ScanChunk> rows = new ArrayList<ScanChunk>();
        for (int i = 1; i <= 5; i++) {
            ScanChunk row = chunkRow(String.format("D/2026/01/%02d", i), 2);
            row.setEntryCount(500_000);
            row.setLastSuccessAt(NOW.minusDays(5));
            row.setLastScanAt(NOW.minusDays(5));
            rows.add(row);
        }
        when(chunkRepository.findByHospital("xxx12")).thenReturn(rows);

        service.scanHospital(profile);

        // 置顶恰 4 块（估算 4×5000s+ 已超预算，轮转侧 cutoff），第 5 块不入选
        verify(remoteFileRepository, times(4)).scanTree(any(FtpEndpoint.class), anyString(), anyInt());
        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class),
                eq("/data/D/2026/01/05"), anyInt());
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(eventRepository, times(4)).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_MTIME_FASTLANE), detail.capture());
        for (String d : detail.getAllValues()) {
            assertTrue(!d.contains("D/2026/01/05"), "未真扫的块不得打插队事件: " + d);
        }
    }

    @Test
    void fastlaneEventCarriesEvidenceCounts() {
        // 插队扫完的事件随证据计数落痕（对齐和解事件打法）：捞回 1 个新目录
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1, true));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("S1", 1, T2));
        ScanChunk row = chunkRow("S1", 1);
        row.setLastSuccessAt(NOW.minusDays(5));
        row.setLastScanAt(NOW.minusDays(5));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));
        stubChunkFiles("/data/S1", file("S1/f1.dcm", 10L, T1));

        service.scanHospital(profile);

        verify(chunkRepository).markScanSuccess("xxx12", "S1", 1);
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_MTIME_FASTLANE), detail.capture());
        assertTrue(detail.getValue().contains("path=S1")
                        && detail.getValue().contains("mtime=")
                        && detail.getValue().contains("lastScan=")
                        && detail.getValue().contains("new=1 changed=0 appending=0"),
                "插队事件带触发上下文与三项证据计数: " + detail.getValue());
    }

    @Test
    void fastlaneFailureDoesNotEmitFastlaneEvent() {
        // 失败路径不打插队事件：失败事实由 chunk.scan-failed/-stalled 事件族承载，
        // "事件出现=已真扫完成"的口径不容稀释
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1, true));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("S1", 1, T2));
        ScanChunk row = chunkRow("S1", 1);
        row.setLastSuccessAt(NOW.minusDays(5));
        row.setLastScanAt(NOW.minusDays(5));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/S1"), anyInt()))
                .thenThrow(new RuntimeException("ftp flake"));

        service.scanHospital(profile);

        verify(chunkRepository).markScanFailure("xxx12", "S1");
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_SCAN_FAILED), anyString());
        verify(eventRepository, never()).record(isNull(), anyString(),
                eq(SyncEventTypes.CHUNK_MTIME_FASTLANE), anyString());
    }

    @Test
    void entryLimitSplitsChunkIntoChildBlocks() {
        // 块深 < 检查深：超限劈子目录块，本块退役 SPLIT，事件留痕
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 5));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A/2026", 2));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A/2026"), anyInt()))
                .thenThrow(new RemoteScanLimitException("超限", 200_000));
        when(remoteFileRepository.listDirectory(any(FtpEndpoint.class), eq("/data/A/2026")))
                .thenReturn(Arrays.asList(dir("01"), dir("02")));

        service.scanHospital(profile);

        verify(chunkRepository).ensureChunk("xxx12", "A/2026/01", 3);
        verify(chunkRepository).ensureChunk("xxx12", "A/2026/02", 3);
        verify(chunkRepository).markSplit("xxx12", "A/2026");
        verify(chunkRepository, never()).markScanSuccess(eq("xxx12"), eq("A/2026"), anyInt());
        verify(eventRepository).record(isNull(), eq("xxx12"), eq(SyncEventTypes.CHUNK_SPLIT),
                anyString());
        // 劈分是进展：医院级轮成功照常落
        verify(cursorRepository).markScanSuccess("xxx12");
    }

    @Test
    void splitEventFailureAfterRetirementDoesNotRecountParent() {
        // 外审 P2（2026-09-23）：markSplit 落定后 CHUNK_SPLIT 事件写入失败——
        // 退役事实已成立，不得回退为块失败分类（会把 fail_count 加回 SPLIT 行，
        // 退役块永不再扫=失败面巡检永久误报）；劈分轮照常计成功
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 5));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A/2026", 2));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A/2026"), anyInt()))
                .thenThrow(new RemoteScanLimitException("超限", 200_000));
        when(remoteFileRepository.listDirectory(any(FtpEndpoint.class), eq("/data/A/2026")))
                .thenReturn(Arrays.asList(dir("01"), dir("02")));
        doThrow(new RuntimeException("sync_event insert timeout"))
                .when(eventRepository).record(isNull(), eq("xxx12"),
                        eq(SyncEventTypes.CHUNK_SPLIT), anyString());

        service.scanHospital(profile);

        verify(chunkRepository).ensureChunk("xxx12", "A/2026/01", 3);
        verify(chunkRepository).markSplit("xxx12", "A/2026");
        // 已落定的退役不被失败分类回写：父块失败计数保持清零态
        verify(chunkRepository, never()).markScanFailure(eq("xxx12"), eq("A/2026"));
        // 劈分是进展（事件缺失由日志补位）：医院级轮成功照常落
        verify(cursorRepository).markScanSuccess("xxx12");
    }

    @Test
    void repeatedFailureAtThresholdSplitsNonStudyChunk() {
        // 10-16 xxx10 巨块西西弗斯环：非检查层块连续失败达阈值（prior=5 本轮再败=6）
        // ——不再无脑重试改劈分退役（子目录成新块）；事件 reason=repeated-failure
        // 留痕，医院级轮照常计成功
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 5));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A/2026", 2));
        ScanChunk row = chunkRow("A/2026", 2);
        row.setFailCount(5);
        row.setLastScanAt(NOW.minusHours(1));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A/2026"), anyInt()))
                .thenThrow(new RuntimeException("ftp flake"));
        when(remoteFileRepository.listDirectory(any(FtpEndpoint.class), eq("/data/A/2026")))
                .thenReturn(Arrays.asList(dir("01"), dir("02")));

        service.scanHospital(profile);

        verify(chunkRepository).ensureChunk("xxx12", "A/2026/01", 3);
        verify(chunkRepository).ensureChunk("xxx12", "A/2026/02", 3);
        verify(chunkRepository).markSplit("xxx12", "A/2026");
        verify(chunkRepository, never()).markScanFailure(eq("xxx12"), eq("A/2026"));
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(eventRepository).record(isNull(), eq("xxx12"), eq(SyncEventTypes.CHUNK_SPLIT),
                detail.capture());
        assertTrue(detail.getValue().contains("reason=repeated-failure"),
                "劈分事件必须带触发源 reason 定位");
        verify(cursorRepository).markScanSuccess("xxx12");
    }

    @Test
    void repeatedFailureBelowThresholdKeepsFailurePath() {
        // 阈值之下（prior=4 本轮再败=5 <6）：照旧失败落账不劈分（瞬时抖动不惊动）
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 5));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A/2026", 2));
        ScanChunk row = chunkRow("A/2026", 2);
        row.setFailCount(4);
        row.setLastScanAt(NOW.minusHours(1));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A/2026"), anyInt()))
                .thenThrow(new RuntimeException("ftp flake"));

        service.scanHospital(profile);

        verify(chunkRepository).markScanFailure("xxx12", "A/2026");
        verify(chunkRepository, never()).markSplit(anyString(), anyString());
    }

    @Test
    void studyDepthChunkNeverSplitsOnRepeatedFailure() {
        // 检查层块劈无可劈：fc 再高也走失败路径（STALLED 告警语义不变）
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A", 1));
        ScanChunk row = chunkRow("A", 1);
        row.setFailCount(9);
        row.setLastScanAt(NOW.minusHours(1));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A"), anyInt()))
                .thenThrow(new RuntimeException("deterministic"));

        service.scanHospital(profile);

        verify(chunkRepository).markScanFailure("xxx12", "A");
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_SCAN_STALLED), anyString());
        verify(chunkRepository, never()).markSplit(anyString(), anyString());
    }

    @Test
    void splitFailureOnRepeatedFailureFallsBackToChunkFailure() {
        // 阈值劈分中途失败（子块列举抖动）：回落普通失败落账（fc 继续走），轮不炸
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 5));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A/2026", 2));
        ScanChunk row = chunkRow("A/2026", 2);
        row.setFailCount(5);
        row.setLastScanAt(NOW.minusHours(1));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A/2026"), anyInt()))
                .thenThrow(new RuntimeException("ftp flake"));
        when(remoteFileRepository.listDirectory(any(FtpEndpoint.class), eq("/data/A/2026")))
                .thenThrow(new RuntimeException("list flake"));

        service.scanHospital(profile);

        verify(chunkRepository).markScanFailure("xxx12", "A/2026");
        verify(chunkRepository, never()).markSplit(anyString(), anyString());
        verify(cursorRepository).markScanSuccess("xxx12");
    }

    @Test
    void chunkSplitAfterFailuresNonPositiveFallsBackToDefault() {
        // 非正值回落缺省 6：不设"配 0 关劈分"通道（关掉=巨块死循环复活）
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setChunkSplitAfterFailures(0);
        assertEquals(6, properties.getChunkSplitAfterFailures());
    }

    @Test
    void entryLimitAtStudyDepthMarksChunkFailed() {
        // 检查层单块仍超限：FAILED 终态 + 事件，不炸整轮
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("BIG", 1));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/BIG"), anyInt()))
                .thenThrow(new RemoteScanLimitException("超限", 200_000));

        service.scanHospital(profile);

        verify(chunkRepository).markFailed("xxx12", "BIG");
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_SCAN_FAILED), anyString());
        verify(cursorRepository).markScanSuccess("xxx12");
    }

    @Test
    void studyDepthChunkOverNormalLimitBelowCeilingScansThrough() {
        // 全文件口径：检查层块条目超常规上限但未超天花板——按天花板放行扫描，
        // 不落 FAILED，打 chunk.scan-overlimit 事件留痕
        service = scanServiceWithLimits(10, 50);
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("BIG", 1));
        List<RemoteFileSnapshot> files = new ArrayList<RemoteFileSnapshot>();
        for (int i = 0; i < 20; i++) {
            files.add(file("BIG/f" + i + ".dcm", 10L, T1));
        }
        stubChunkFiles("/data/BIG", files.toArray(new RemoteFileSnapshot[0]));

        service.scanHospital(profile);

        verify(remoteFileRepository).scanTree(any(FtpEndpoint.class), eq("/data/BIG"), eq(50));
        verify(chunkRepository).markScanSuccess("xxx12", "BIG", 20);
        verify(chunkRepository, never()).markFailed(anyString(), anyString());
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_OVERLIMIT_SCANNED),
                eq("path=BIG entries=20 limit=10 ceiling=50"));
    }

    @Test
    void studyDepthChunkAboveCeilingStillFailsWithCeilingInEvent() {
        // 超过天花板仍是 FAILED 终态等人工；事件 limit 字段如实记生效上限（天花板）
        service = scanServiceWithLimits(10, 50);
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("BIG", 1));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/BIG"), anyInt()))
                .thenThrow(new RemoteScanLimitException("超限", 50));

        service.scanHospital(profile);

        verify(remoteFileRepository).scanTree(any(FtpEndpoint.class), eq("/data/BIG"), eq(50));
        verify(chunkRepository).markFailed("xxx12", "BIG");
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_SCAN_FAILED),
                eq("path=BIG reason=entry-limit-at-study-depth limit=50"));
    }

    @Test
    void nonStudyChunkKeepsSplitEntryLimit() {
        // 非检查层块不受天花板影响：条目上限仍走 chunk-entry-limit（劈分判断语义不变）
        service = scanServiceWithLimits(10, 50);
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 2, 5));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A/2026", 2));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A/2026"), anyInt()))
                .thenReturn(Collections.emptyList());

        service.scanHospital(profile);

        verify(remoteFileRepository).scanTree(any(FtpEndpoint.class), eq("/data/A/2026"), eq(10));
    }

    @Test
    void studyEntryCeilingNonPositiveFallsBackToDefault() {
        // 非正值回落缺省 200 万：不设"配 0 关天花板"通道（关掉=检查层超限回归
        // FAILED 挡台账）
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setStudyEntryCeiling(0);
        assertEquals(2_000_000, properties.getStudyEntryCeiling());
    }

    /** 检查层天花板批夹具：小上限装配，验证上限选择与放行/终态分界 */
    private FtpScanService scanServiceWithLimits(int chunkEntryLimit, int studyEntryCeiling) {
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setChunkEntryLimit(chunkEntryLimit);
        properties.setStudyEntryCeiling(studyEntryCeiling);
        return new FtpScanService(remoteFileRepository, endpointResolver,
                new StudyDirectoryPolicy(), new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator, properties, metrics, scanProgress,
                Clock.fixed(T2, ZONE));
    }

    @Test
    void singleChunkFailureDoesNotBreakTheRound() {
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A", 1), chunk("B", 1));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A"), anyInt()))
                .thenThrow(new RuntimeException("ftp flake"));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/B"), anyInt()))
                .thenReturn(Collections.singletonList(file("B/f1.dcm", 10L, T1)));

        service.scanHospital(profile);

        verify(chunkRepository).markScanFailure("xxx12", "A");
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_SCAN_FAILED), anyString());
        verify(chunkRepository).markScanSuccess("xxx12", "B", 1);
        verify(cursorRepository).markScanSuccess("xxx12");
        verify(cursorRepository).advanceWatermark("xxx12", "B", null);
    }

    @Test
    void chunkFailureAtStallThresholdEmitsStalledAlert() {
        // 连续失败达阈值（fail_count=9 本轮再败=10）：独立告警事件恰一次；
        // 10 不满足节流条件（!=1 且 %50!=0），节流事件同轮不打
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A", 1));
        ScanChunk row = chunkRow("A", 1);
        row.setFailCount(9);
        row.setLastScanAt(NOW.minusHours(1));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A"), anyInt()))
                .thenThrow(new RuntimeException("deterministic"));

        service.scanHospital(profile);

        verify(chunkRepository).markScanFailure("xxx12", "A");
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_SCAN_STALLED), detail.capture());
        assertTrue(detail.getValue().contains("path=A"),
                "告警事件必须带块路径定位");
        verify(eventRepository, never()).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_SCAN_FAILED), anyString());
    }

    @Test
    void firstChunkFailureEmitsThrottledEventWithoutStall() {
        // 首次失败（failCount=1）：只打节流事件，不到阈值不告警
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A", 1));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A"), anyInt()))
                .thenThrow(new RuntimeException("ftp flake"));

        service.scanHospital(profile);

        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_SCAN_FAILED), anyString());
        verify(eventRepository, never()).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.CHUNK_SCAN_STALLED), anyString());
    }

    @Test
    void allChunksFailedRoundDoesNotEmitEmptyDiscovery() {
        // 选中块全失败：零文件是失败不是树空，空发现事件不得触发（防误导巡检）；
        // 失败事实由 chunk.scan-failed/-stalled 事件承载
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("A", 1));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/A"), anyInt()))
                .thenThrow(new RuntimeException("ftp flake"));

        service.scanHospital(profile);

        verify(eventRepository, never()).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.SCAN_EMPTY_DISCOVERY), anyString());
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.SCAN_COMPLETED), anyString());
    }

    @Test
    void discoveryRootWithSurroundingWhitespaceIsNormalized() {
        // 配置手误带首尾空格：先去空白再去斜杠——旧行为残留前导斜杠致归组
        // 前缀全失配，整院静默零发现
        HospitalProfile profile = profile(settings("FULL", " incoming ", 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        stubEnumeration(chunk("S1", 1));
        stubChunkFiles("/data/incoming/S1", file("incoming/S1/f1.dcm", 10L, T1));

        service.scanHospital(profile);

        ArgumentCaptor<DiscoveryDiff> diffCaptor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert).apply(eq("xxx12"), diffCaptor.capture(), any(), anyInt());
        assertTrue(diffCaptor.getValue().getNewStudies().containsKey("S1"),
                "带空格发现根规范化后必须正常归组");
        verify(cursorRepository).advanceWatermark("xxx12", "S1", null);
    }

    @Test
    void failedTerminalChunkIsNotRetried() {
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("BIG", 1));
        ScanChunk row = chunkRow("BIG", 1);
        row.setStatus(ScanChunk.STATUS_FAILED);
        row.setLastSuccessAt(null);
        row.setLastScanAt(NOW.minusDays(1));
        when(chunkRepository.findByHospital("xxx12"))
                .thenReturn(Collections.singletonList(row));

        service.scanHospital(profile);

        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class), anyString(), anyInt());
    }

    @Test
    void firstScanFloorKeepsSplitChildrenFlowingDespiteFreshGiantEstimate() {
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 2));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubFreshGiantWithSixSplitChildren();

        service.scanHospital(profile);

        // 新鲜巨块照常入选，保底 4 个子块预算外跟进，第 5/6 个留待下轮
        verify(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                eq("/data/20260827_4"), anyInt());
        verify(remoteFileRepository, times(4)).scanTree(any(FtpEndpoint.class),
                startsWith("/data/20260815_4/"), anyInt());
        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class),
                eq("/data/20260815_4/5a2b3c4d-5e6f"), anyInt());
        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class),
                eq("/data/20260815_4/6a2b3c4d-5e6f"), anyInt());
    }

    @Test
    void budgetStopsFirstScanBeyondFloorWhenEstimateSaturated() {
        // 预算即止的旧不变量在首扫队列收窄为"保底之外即止"：估算超预算的首扫
        // 巨块仍入选（进展保证），保底 4 块照取，第 5/6 块按预算截止等下轮
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("G1", 1), chunk("G2", 1), chunk("G3", 1),
                chunk("G4", 1), chunk("G5", 1), chunk("G6", 1));
        ScanChunk heavy = chunkRow("G1", 1);
        heavy.setEntryCount(500_000);
        List<ScanChunk> rows = new ArrayList<ScanChunk>();
        rows.add(heavy);
        for (int i = 2; i <= 6; i++) {
            rows.add(chunkRow("G" + i, 1));
        }
        when(chunkRepository.findByHospital("xxx12")).thenReturn(rows);

        service.scanHospital(profile);

        verify(remoteFileRepository, times(4)).scanTree(any(FtpEndpoint.class), anyString(), anyInt());
        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class), eq("/data/G5"), anyInt());
        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class), eq("/data/G6"), anyInt());
    }

    @Test
    void firstScanFloorDoesNotCapWhenBudgetAllows() {
        // 保底是下限不是上限：小估算首扫块预算富余时照常轮转全入选
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("G1", 1), chunk("G2", 1), chunk("G3", 1),
                chunk("G4", 1), chunk("G5", 1), chunk("G6", 1));
        List<ScanChunk> rows = new ArrayList<ScanChunk>();
        for (int i = 1; i <= 6; i++) {
            ScanChunk row = chunkRow("G" + i, 1);
            row.setEntryCount(100); // 估算 3s/块，6 块共 18s 远低于 90s 预算
            rows.add(row);
        }
        when(chunkRepository.findByHospital("xxx12")).thenReturn(rows);

        service.scanHospital(profile);

        verify(remoteFileRepository, times(6)).scanTree(any(FtpEndpoint.class), anyString(), anyInt());
    }

    @Test
    void firstScanFloorNonPositiveFallsBackToDefault() {
        // <=0 回落缺省 4：不设关闭通道（关掉即饿死复活），非正值配置不缩水保底
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setFirstScanMinChunksPerRound(0);
        service = new FtpScanService(remoteFileRepository, endpointResolver,
                new StudyDirectoryPolicy(), new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator, properties, metrics, scanProgress,
                Clock.fixed(T2, ZONE));
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 2));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubFreshGiantWithSixSplitChildren();

        service.scanHospital(profile);

        verify(remoteFileRepository, times(4)).scanTree(any(FtpEndpoint.class),
                startsWith("/data/20260815_4/"), anyInt());
    }

    @Test
    void firstScanFloorExecutesDespiteElapsedBudgetBreak() throws InterruptedException {
        // 9-15 复审 P1 回归钉：选择面保底只保入选，前序巨块真实耗时（非估算）
        // 顶穿预算后执行面块间 break 会拦住保底块——"入选而不执行"。mock 瞬时
        // 返回的用例测不出该形态：本例预算 1s + 巨块真扫 sleep 1.5s，断言保底
        // 子块仍执行、保底外的第 5 块被预算拦下
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setRoundBudgetSeconds(1);
        service = new FtpScanService(remoteFileRepository, endpointResolver,
                new StudyDirectoryPolicy(), new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator, properties, metrics, scanProgress,
                Clock.fixed(T2, ZONE));
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 2));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubFreshGiantWithSixSplitChildren();
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/20260827_4"), anyInt()))
                .thenAnswer(invocation -> {
                    Thread.sleep(1500L); // 真实耗时顶穿 1s 预算（估算早已顶穿但 mock 无耗时）
                    return Collections.<RemoteFileSnapshot>emptyList();
                });

        service.scanHospital(profile);

        // 巨块照常执行（1 次）；无豁免时第一个子块即被 break 拦下（times(0)）
        verify(remoteFileRepository, times(1)).scanTree(any(FtpEndpoint.class),
                eq("/data/20260827_4"), anyInt());
        verify(remoteFileRepository, times(4)).scanTree(any(FtpEndpoint.class),
                startsWith("/data/20260815_4/"), anyInt());
        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class),
                eq("/data/20260815_4/5a2b3c4d-5e6f"), anyInt());
        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class),
                eq("/data/20260815_4/6a2b3c4d-5e6f"), anyInt());
    }

    @Test
    void reconcileLaneKeepsFlowingDespiteFreshGiantEstimate() {
        // 9-15 复审 P2 回归钉：同机制下和解车道（p3）此前无保底——饱和轮整轮
        // 零入选，SLA 兜底（旧目录补文件 ≤7 天+排队）在巨块常驻院失效；
        // 现配额（缺省 2）即保底：预算外仍取，配额外的第 3 块照旧等下轮
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("20260827_4", 1),
                chunk("R1", 1), chunk("R2", 1), chunk("R3", 1));
        ScanChunk giant = chunkRow("20260827_4", 1);
        giant.setEntryCount(190_000);
        giant.setLastSuccessAt(NOW.minusDays(3));
        giant.setLastScanAt(NOW.minusDays(3));
        List<ScanChunk> rows = new ArrayList<ScanChunk>();
        rows.add(giant);
        for (String name : Arrays.asList("R1", "R2", "R3")) {
            ScanChunk row = chunkRow(name, 1);
            row.setLastSuccessAt(NOW.minusDays(10)); // 超出 7 天和解窗 → 和解车道
            row.setLastScanAt(NOW.minusHours(2)); // 守卫窗（10 分钟）外，可入选
            rows.add(row);
        }
        when(chunkRepository.findByHospital("xxx12")).thenReturn(rows);

        service.scanHospital(profile);

        verify(remoteFileRepository, times(1)).scanTree(any(FtpEndpoint.class),
                eq("/data/20260827_4"), anyInt());
        verify(remoteFileRepository, times(1)).scanTree(any(FtpEndpoint.class),
                eq("/data/R1"), anyInt());
        verify(remoteFileRepository, times(1)).scanTree(any(FtpEndpoint.class),
                eq("/data/R2"), anyInt());
        verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class),
                eq("/data/R3"), anyInt());
    }

    @Test
    void firstScanCreatesCursorRowBeforeAttemptMark() {
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("S1", 1));
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq("/data/S1"), anyInt()))
                .thenReturn(Collections.singletonList(file("S1/f1.dcm", 10L, T1)));

        service.scanHospital(profile);

        // v6.1 修复：先建行再记 attempt（原顺序首轮 UPDATE 空写）
        InOrder inOrder = inOrder(cursorRepository);
        inOrder.verify(cursorRepository).ensureHospitalRow("xxx12", "INCREMENTAL");
        inOrder.verify(cursorRepository).markScanAttempted("xxx12");
    }

    @Test
    void emptyDiscoveryRootEmitsEmptyEvent() {
        HospitalProfile profile = profile(settings("FULL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12")).thenReturn(Optional.of(cursor("FULL", null, null)));
        // 枚举：根下无任何块、无 loose 文件
        when(chunkEnumerator.enumerate(anyString(), any(), anyString(), anyInt(), anyInt(), anySet(), anySet()))
                .thenReturn(new Enumeration(Collections.emptyList(), 0));

        service.scanHospital(profile);

        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.SCAN_EMPTY_DISCOVERY), anyString());
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.SCAN_COMPLETED), anyString());
        // 零文件无目录：水位不推进
        verify(cursorRepository, never()).advanceWatermark(anyString(), anyString(), any());
    }

    @Test
    void enumerationFailureFailsRoundWithoutSuccess() {
        HospitalProfile profile = profile(settings("FULL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12")).thenReturn(Optional.of(cursor("FULL", null, null)));
        when(chunkEnumerator.enumerate(anyString(), any(), anyString(), anyInt(), anyInt(), anySet(), anySet()))
                .thenThrow(new RuntimeException("ftp down"));

        assertThrows(RuntimeException.class, () -> service.scanHospital(profile));

        verify(cursorRepository).markScanAttempted("xxx12");
        verify(cursorRepository, never()).markScanSuccess(anyString());
        verify(cursorRepository, never()).advanceWatermark(anyString(), anyString(), any());
        assertEquals(1L, metrics.snapshot().get("sync_scan_total{hospital=xxx12, outcome=failure}"));
    }

    @Test
    void scanFailedEventAnnouncesOnceAndResetsAfterSuccess() {
        // P2-2 状态变化节流：失败首轮打一次（持续失败不每轮刷库），扫描
        // 成功复位后再失败可再触发
        HospitalProfile profile = profile(settings("FULL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12")).thenReturn(Optional.of(cursor("FULL", null, null)));
        when(chunkEnumerator.enumerate(anyString(), any(), anyString(), anyInt(), anyInt(), anySet(), anySet()))
                .thenThrow(new RuntimeException("ftp down"));

        assertThrows(RuntimeException.class, () -> service.scanHospital(profile));
        assertThrows(RuntimeException.class, () -> service.scanHospital(profile));
        verify(eventRepository, times(1)).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.SCAN_FAILED), anyString());

        // doReturn/doThrow 重打桩：当前桩是抛出型，when(...) 会先真实触发旧桩
        org.mockito.Mockito.doReturn(enumeration(0)).when(chunkEnumerator)
                .enumerate(anyString(), any(), anyString(), anyInt(), anyInt(), anySet(), anySet());
        service.scanHospital(profile); // 恢复轮：复位节流闩
        org.mockito.Mockito.doThrow(new RuntimeException("ftp down again"))
                .when(chunkEnumerator)
                .enumerate(anyString(), any(), anyString(), anyInt(), anyInt(), anySet(), anySet());
        assertThrows(RuntimeException.class, () -> service.scanHospital(profile));
        verify(eventRepository, times(2)).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.SCAN_FAILED), anyString());
    }

    @Test
    void topDirIncludePassesThroughToEnumeration() {
        // 一级目录白名单（模态口径）装配：配置值原样传枚举器，未配置传空集
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));

        HospitalProfile.DiscoverySettings withWhitelist =
                HospitalProfile.DiscoverySettings.builder()
                        .ftpCode("ftp1").discoveryRoot(null).chunkDepth(1).studyDirDepth(1)
                        .scanMode(com.ykys.dicomparser.domain.model.ScanMode.INCREMENTAL)
                        .topDirInclude(java.util.Arrays.asList("CT", "MR"))
                        .build();
        service.scanHospital(profile(withWhitelist));
        verify(chunkEnumerator).enumerate(eq("xxx12"), any(), anyString(), anyInt(), anyInt(),
                anySet(), eq(new HashSet<>(java.util.Arrays.asList("CT", "MR"))));

        service.scanHospital(profile(settings("INCREMENTAL", null, 1, 1)));
        verify(chunkEnumerator).enumerate(eq("xxx12"), any(), anyString(), anyInt(), anyInt(),
                anySet(), eq(Collections.emptySet()));
    }

    @Test
    void chunkAtStudyDepthMergesOwnLedgerRootIntoKnownSet() {
        // P3-1：平面型（chunkDepth=studyDirDepth=1）：块路径本身的台账行被
        // LIKE 'S1%' 前缀键集漏掉（前缀集只含子键）——精确点查并入已知集，
        // 否则块根目录被当未知目录整目录放行，水位过滤失效（每轮重扫）
        HospitalProfile profile = profile(settings("INCREMENTAL", null, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", "S1/z.dcm", null)));
        stubEnumeration(chunk("S1", 1));
        stubChunkFiles("/data/S1", file("S1/f1.dcm", 10L, T1));
        when(jobRepository.selectKnownRoots("xxx12", "S1/")).thenReturn(Collections.emptySet());
        when(jobRepository.findByHospitalRoot("xxx12", "S1"))
                .thenReturn(Optional.of(job(7L, "REGISTERED", "S1")));

        service.scanHospital(profile);

        verify(jobRepository).findByHospitalRoot("xxx12", "S1");
        ArgumentCaptor<DiscoveryDiff> captor = ArgumentCaptor.forClass(DiscoveryDiff.class);
        verify(ledgerUpsert).apply(eq("xxx12"), captor.capture(), any(), anyInt());
        assertEquals(0, countNewStudies(Arrays.asList(captor.getValue())),
                "块根并入已知集：水位内文件按字典序裁剪，不再整目录放行");
    }

    // ==================== 块并行（2026-09-28 提速，scan-concurrency）====================

    /** 真并发时序钉（对齐 9-15 复审 P1 的 mock 时序教训）：波内两块同时在途、
     *  线程名不重复、四块全部成功、水位推进到成功块字典序最大根（与完成顺序无关） */
    @Test
    void parallelChunksRunConcurrentlyAndMergeWatermark() throws Exception {
        HospitalProfile profile = profile(parallelSettings("FULL", "incoming", 2, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        List<String> names = Arrays.asList("S1", "S2", "S3", "S4");
        // 块行带小 entryCount：估算 2s/块（无行缺省 30s 会先在选择面吃掉 90s 预算）
        List<ScanChunk> rows = new ArrayList<ScanChunk>();
        for (String name : names) {
            ScanChunk row = chunkRow(name, 1);
            row.setEntryCount(1);
            rows.add(row);
        }
        when(chunkRepository.findByHospital("xxx12")).thenReturn(rows);
        stubEnumeration(names.stream().map(n -> chunk(n, 1))
                .collect(java.util.stream.Collectors.toList()).toArray(new ChunkRef[0]));
        java.util.Set<String> scanThreads =
                Collections.synchronizedSet(new HashSet<String>());
        java.util.concurrent.atomic.AtomicInteger inFlight =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger peak =
                new java.util.concurrent.atomic.AtomicInteger();
        for (final String name : names) {
            org.mockito.Mockito.doAnswer(invocation -> {
                scanThreads.add(Thread.currentThread().getName());
                int now = inFlight.incrementAndGet();
                peak.accumulateAndGet(now, Math::max);
                try {
                    Thread.sleep(150); // 保证波内两块必然同时在途
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                inFlight.decrementAndGet();
                return Arrays.asList(file("incoming/" + name + "/f1.dcm", 10L, T1));
            }).when(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                    eq("/data/incoming/" + name), anyInt());
        }

        service.scanHospital(profile);

        assertTrue(peak.get() >= 2, "并发 2：波内块同时在途（实测峰值=" + peak.get() + "）");
        assertTrue(scanThreads.size() >= 2, "波内块在不同工作线程执行: " + scanThreads);
        verify(chunkRepository, times(4)).markScanSuccess(eq("xxx12"), anyString(), anyInt());
        verify(ledgerUpsert, times(4)).apply(eq("xxx12"), any(DiscoveryDiff.class), any(), anyInt());
        // 水位=成功块检视集字典序最大根，合并与完成顺序无关
        verify(cursorRepository).advanceWatermark("xxx12", "S4", null);
    }

    /** 完成队列持续补位：短块完成后应立即启动后续块，不等待同波慢块结束。
     *  夹具名钉死提交序（同优先级同 orderKey 时按路径排序即 A→B→C）；慢块用
     *  闩锁等 NEXT 起跑再放行——旧分波实现下 NEXT 要等慢块所在波结束才起跑，
     *  闩锁超时放行后 slowDone 已置真，断言随之失败（对回退劣化保持红）。 */
    @Test
    void slowChunkDoesNotBlockNextChunkSubmission() throws Exception {
        HospitalProfile profile = profile(parallelSettings("FULL", "incoming", 2, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        List<String> names = Arrays.asList("A_SLOW", "B_FAST", "C_NEXT");
        List<ScanChunk> rows = new ArrayList<ScanChunk>();
        for (String name : names) {
            ScanChunk row = chunkRow(name, 1);
            row.setEntryCount(1);
            rows.add(row);
        }
        when(chunkRepository.findByHospital("xxx12")).thenReturn(rows);
        stubEnumeration(names.stream().map(n -> chunk(n, 1))
                .collect(java.util.stream.Collectors.toList()).toArray(new ChunkRef[0]));

        CountDownLatch nextStarted = new CountDownLatch(1);
        AtomicBoolean slowDone = new AtomicBoolean(false);
        AtomicBoolean nextStartedBeforeSlowDone = new AtomicBoolean(false);
        for (final String name : names) {
            org.mockito.Mockito.doAnswer(invocation -> {
                if ("A_SLOW".equals(name)) {
                    // 慢块挂住等 NEXT 起跑再放行：补位实现下 NEXT 在本块结束前被
                    // 提交（latch 立刻释放）；旧分波实现下要等 2s 超时才放行
                    nextStarted.await(2, TimeUnit.SECONDS);
                    slowDone.set(true);
                } else if ("B_FAST".equals(name)) {
                    Thread.sleep(40);
                } else {
                    nextStarted.countDown();
                    nextStartedBeforeSlowDone.set(!slowDone.get());
                }
                return Arrays.asList(file("incoming/" + name + "/f1.dcm", 10L, T1));
            }).when(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                    eq("/data/incoming/" + name), anyInt());
        }

        service.scanHospital(profile);

        assertTrue(nextStartedBeforeSlowDone.get(),
                "B_FAST 完成后应补位 C_NEXT，不应等待 A_SLOW 所在波结束");
        verify(chunkRepository, times(3)).markScanSuccess(eq("xxx12"), anyString(), anyInt());
    }

    /** 保底块豁免在并行波间预算下保持（9-15 复审 P1 串行钉的并行版）：
     *  并发 2 + 预算 1s + 新鲜巨块真扫 1.2s 顶穿——配额内 4 个首扫子块仍全部
     *  执行（入选而不执行的洞不因波重构复活），配额外子块不入选 */
    @Test
    void parallelFloorTasksStillExecuteDespiteRealTimeBudget() throws Exception {
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setRoundBudgetSeconds(1);
        service = new FtpScanService(remoteFileRepository, endpointResolver,
                new StudyDirectoryPolicy(), new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy()),
                ledgerUpsert, jobRepository, artifactRepository, eventRepository,
                cursorRepository, chunkRepository, chunkEnumerator, properties, metrics, scanProgress,
                Clock.fixed(T2, ZONE));
        HospitalProfile profile = profile(parallelSettings("INCREMENTAL", null, 2, 1, 2));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("INCREMENTAL", null, null)));
        stubEnumeration(chunk("20260827_4", 1),
                chunk("20260815_4/1a2b3c4d-5e6f", 2),
                chunk("20260815_4/2a2b3c4d-5e6f", 2),
                chunk("20260815_4/3a2b3c4d-5e6f", 2),
                chunk("20260815_4/4a2b3c4d-5e6f", 2),
                chunk("20260815_4/5a2b3c4d-5e6f", 2),
                chunk("20260815_4/6a2b3c4d-5e6f", 2));
        ScanChunk giant = chunkRow("20260827_4", 1);
        giant.setEntryCount(190_000);
        giant.setLastSuccessAt(NOW.minusDays(3));
        giant.setLastScanAt(NOW.minusDays(3));
        List<ScanChunk> rows = new ArrayList<ScanChunk>();
        rows.add(giant);
        for (int i = 1; i <= 6; i++) {
            rows.add(chunkRow(String.format("20260815_4/%da2b3c4d-5e6f", i), 2));
        }
        when(chunkRepository.findByHospital("xxx12")).thenReturn(rows);
        // 巨块真扫 1.2s（估算 1.9s 也已顶穿 1s 预算——入选后执行面墙钟约束）
        org.mockito.Mockito.doAnswer(invocation -> {
            Thread.sleep(1200);
            return Collections.emptyList();
        }).when(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                eq("/data/20260827_4"), anyInt());

        service.scanHospital(profile);

        verify(remoteFileRepository, times(1)).scanTree(any(FtpEndpoint.class),
                eq("/data/20260827_4"), anyInt());
        for (int i = 1; i <= 4; i++) {
            verify(remoteFileRepository, times(1)).scanTree(any(FtpEndpoint.class),
                    eq(String.format("/data/20260815_4/%da2b3c4d-5e6f", i)), anyInt());
        }
        for (int i = 5; i <= 6; i++) {
            verify(remoteFileRepository, never()).scanTree(any(FtpEndpoint.class),
                    eq(String.format("/data/20260815_4/%da2b3c4d-5e6f", i)), anyInt());
        }
        verify(chunkRepository, times(5)).markScanSuccess(eq("xxx12"), anyString(), anyInt());
    }

    /** 单块失败在并行波内不炸整轮：失败块落账+计数、邻块照常成功、轮不失败 */
    @Test
    void chunkFailureIsIsolatedInsideParallelWave() {
        HospitalProfile profile = profile(parallelSettings("FULL", "incoming", 2, 1, 1));
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        stubEnumeration(chunk("S1", 1), chunk("S2", 1));
        stubChunkFiles("/data/incoming/S2", file("incoming/S2/f2.dcm", 20L, T1));
        org.mockito.Mockito.doThrow(new RuntimeException("ftp glitch"))
                .when(remoteFileRepository).scanTree(any(FtpEndpoint.class),
                        eq("/data/incoming/S1"), anyInt());

        service.scanHospital(profile);

        verify(chunkRepository).markScanFailure("xxx12", "S1");
        verify(chunkRepository).markScanSuccess("xxx12", "S2", 1);
        verify(eventRepository).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.SCAN_COMPLETED), anyString());
        verify(eventRepository, never()).record(isNull(), eq("xxx12"),
                eq(SyncEventTypes.SCAN_FAILED), anyString());
    }

    private static HospitalProfile.DiscoverySettings parallelSettings(
            String mode, String discoveryRoot, int scanConcurrency,
            int chunkDepth, int studyDirDepth) {
        return HospitalProfile.DiscoverySettings.builder()
                .ftpCode("ftp1")
                .discoveryRoot(discoveryRoot)
                .chunkDepth(chunkDepth)
                .studyDirDepth(studyDirDepth)
                .scanMode(com.ykys.dicomparser.domain.model.ScanMode.valueOf(mode))
                .scanConcurrency(scanConcurrency)
                .build();
    }

    @Test
    void failedPrimaryDoesNotPreventArchiveScanAndIsBackedOffIndependently() {
        HospitalProfile multi = profile(settings("FULL", null, 1, 1)).toBuilder()
                .additionalSources(Collections.singletonList(HospitalProfile.DiscoverySettings.builder()
                        .sourceId("archive").ftpCode("archive-ftp").build())).build();
        ScanCursorRepository archiveCursor = mock(ScanCursorRepository.class);
        ScanChunkRepository archiveChunks = mock(ScanChunkRepository.class);
        SyncJobRepository archiveJobs = mock(SyncJobRepository.class);
        LedgerUpsertService archiveUpsert = mock(LedgerUpsertService.class);
        when(cursorRepository.forSource("")).thenReturn(cursorRepository);
        when(chunkRepository.forSource("")).thenReturn(chunkRepository);
        when(jobRepository.forSource("")).thenReturn(jobRepository);
        when(ledgerUpsert.forSource("")).thenReturn(ledgerUpsert);
        when(cursorRepository.forSource("archive")).thenReturn(archiveCursor);
        when(chunkRepository.forSource("archive")).thenReturn(archiveChunks);
        when(jobRepository.forSource("archive")).thenReturn(archiveJobs);
        when(ledgerUpsert.forSource("archive")).thenReturn(archiveUpsert);
        when(cursorRepository.findByHospital("xxx12")).thenReturn(Optional.of(cursor("FULL", null, null)));
        when(archiveCursor.findByHospital("xxx12")).thenReturn(Optional.of(cursor("FULL", null, null)));
        when(endpointResolver.resolve("ftp1")).thenThrow(new IllegalStateException("offline"));
        when(endpointResolver.resolve("archive-ftp")).thenReturn(endpoint());
        service.scanHospital(multi);
        service.scanHospital(multi);
        verify(endpointResolver, times(1)).resolve("ftp1");
        verify(endpointResolver, times(2)).resolve("archive-ftp");
        verify(cursorRepository, never()).markScanSuccess("xxx12");
        verify(archiveCursor, times(2)).markScanSuccess("xxx12");
    }

    @Test
    void multiSourceScanStartsSourcesConcurrently() throws Exception {
        HospitalProfile multi = profile(settings("FULL", null, 1, 1)).toBuilder()
                .additionalSources(Collections.singletonList(HospitalProfile.DiscoverySettings.builder()
                        .sourceId("archive").ftpCode("archive-ftp")
                        .scanMode(com.ykys.dicomparser.domain.model.ScanMode.FULL)
                        .chunkDepth(1).studyDirDepth(1).build()))
                .build();
        ScanCursorRepository archiveCursor = mock(ScanCursorRepository.class);
        ScanChunkRepository archiveChunks = mock(ScanChunkRepository.class);
        when(cursorRepository.forSource("")).thenReturn(cursorRepository);
        when(chunkRepository.forSource("")).thenReturn(chunkRepository);
        when(cursorRepository.forSource("archive")).thenReturn(archiveCursor);
        when(chunkRepository.forSource("archive")).thenReturn(archiveChunks);
        when(cursorRepository.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        when(archiveCursor.findByHospital("xxx12"))
                .thenReturn(Optional.of(cursor("FULL", null, null)));
        when(archiveChunks.findByHospital("xxx12"))
                .thenReturn(Collections.emptyList());
        when(endpointResolver.resolve("archive-ftp")).thenReturn(endpoint());

        CountDownLatch entered = new CountDownLatch(2);
        org.mockito.Mockito.doAnswer(invocation -> {
            entered.countDown();
            assertTrue(entered.await(2, TimeUnit.SECONDS),
                    "多来源扫描不应等待前一个来源整轮结束后才启动");
            return enumeration(0);
        }).when(chunkEnumerator).enumerate(anyString(), any(), anyString(), anyInt(), anyInt(), anySet(), anySet());

        service.scanHospital(multi);

        assertEquals(0, entered.getCount());
        verify(cursorRepository).markScanSuccess("xxx12");
        verify(archiveCursor).markScanSuccess("xxx12");
    }

    // ==================== 夹具 ====================

    private static FtpEndpoint endpoint() {
        return FtpEndpoint.builder().endpointId("ftp1").host("ftp.example")
                .port(21).username("u").password("p").remoteRoot("/data").build();
    }

    private static HospitalProfile.DiscoverySettings settings(
            String mode, String discoveryRoot, int chunkDepth, int studyDirDepth) {
        return settings(mode, discoveryRoot, chunkDepth, studyDirDepth, false);
    }

    /** v6.1.1 插队车道：trustedMtime 逐院开关（缺省 false = 零行为变化） */
    private static HospitalProfile.DiscoverySettings settings(
            String mode, String discoveryRoot, int chunkDepth, int studyDirDepth,
            boolean trustedMtime) {
        return HospitalProfile.DiscoverySettings.builder()
                .ftpCode("ftp1")
                .discoveryRoot(discoveryRoot)
                .chunkDepth(chunkDepth)
                .studyDirDepth(studyDirDepth)
                .scanMode(com.ykys.dicomparser.domain.model.ScanMode.valueOf(mode))
                .trustedMtime(trustedMtime)
                .build();
    }

    private static HospitalProfile.HospitalProfileBuilder profileBuilder(
            HospitalProfile.DiscoverySettings discovery) {
        return HospitalProfile.builder()
                .hospitalCode("xxx12")
                .domainId("D1")
                .discovery(discovery);
    }

    private static HospitalProfile profile(HospitalProfile.DiscoverySettings discovery) {
        return profileBuilder(discovery).build();
    }

    private static ScanCursor cursor(String mode, String watermarkPath, LocalDateTime mtime) {
        ScanCursor cursor = new ScanCursor();
        cursor.setHospitalCode("xxx12");
        cursor.setScanMode(mode);
        cursor.setWatermarkPath(watermarkPath);
        cursor.setWatermarkMtime(mtime);
        return cursor;
    }

    private static ScanChunk chunkRow(String path, int depth) {
        ScanChunk row = new ScanChunk();
        row.setHospitalCode("xxx12");
        row.setChunkPath(path);
        row.setChunkDepth(depth);
        row.setStatus(ScanChunk.STATUS_PENDING);
        row.setFailCount(0);
        return row;
    }

    private static ChunkRef chunk(String path, int depth) {
        return new ChunkRef(path, depth);
    }

    /** v6.1.1：枚举 LIST 自带的目录 mtime（插队车道输入；null = FTP 未提供） */
    private static ChunkRef chunk(String path, int depth, Instant mtime) {
        return new ChunkRef(path, depth, mtime);
    }

    private Enumeration enumeration(int loose) {
        return new Enumeration(Collections.emptyList(), loose);
    }

    private void stubEnumeration(ChunkRef... refs) {
        when(chunkEnumerator.enumerate(anyString(), any(), anyString(), anyInt(), anyInt(), anySet(), anySet()))
                .thenReturn(new Enumeration(Arrays.asList(refs), 0));
    }

    private void stubChunkFiles(String chunkAbsolute, RemoteFileSnapshot... files) {
        // 块根绝对路径（含发现根前缀）；键与文件相对端点根一致（真适配器口径）
        when(remoteFileRepository.scanTree(any(FtpEndpoint.class), eq(chunkAbsolute), anyInt()))
                .thenReturn(Arrays.asList(files));
    }

    /** xxx3 饿死形态夹具：新鲜窗巨日期块（估算顶穿预算）+ 6 个 SPLIT 检查级
     *  子块（行存在、无成功史——劈分建行的真实形态，估算走 30s 缺省） */
    private void stubFreshGiantWithSixSplitChildren() {
        stubEnumeration(chunk("20260827_4", 1),
                chunk("20260815_4/1a2b3c4d-5e6f", 2),
                chunk("20260815_4/2a2b3c4d-5e6f", 2),
                chunk("20260815_4/3a2b3c4d-5e6f", 2),
                chunk("20260815_4/4a2b3c4d-5e6f", 2),
                chunk("20260815_4/5a2b3c4d-5e6f", 2),
                chunk("20260815_4/6a2b3c4d-5e6f", 2));
        ScanChunk giant = chunkRow("20260827_4", 1);
        giant.setEntryCount(190_000);
        giant.setLastSuccessAt(NOW.minusDays(3));
        giant.setLastScanAt(NOW.minusDays(3));
        List<ScanChunk> rows = new ArrayList<ScanChunk>();
        rows.add(giant);
        for (int i = 1; i <= 6; i++) {
            rows.add(chunkRow(String.format("20260815_4/%da2b3c4d-5e6f", i), 2));
        }
        when(chunkRepository.findByHospital("xxx12")).thenReturn(rows);
    }

    private static SyncJob job(long id, String state, String root) {
        SyncJob job = new SyncJob();
        job.setId(id);
        job.setHospitalCode("xxx12");
        job.setRemoteStudyRoot(root);
        job.setState(state);
        return job;
    }

    /** 与文件事实完全一致的台账工件（mtime/size 原样重见 → 稳态，不算新证据） */
    private static SyncArtifact artifact(String remotePath, long size, Instant mtime) {
        SyncArtifact artifact = new SyncArtifact();
        artifact.setJobId(2L);
        artifact.setRemotePath(remotePath);
        artifact.setFileSize(size);
        artifact.setSourceMtime(LocalDateTime.ofInstant(mtime, ZONE));
        return artifact;
    }

    private static RemoteFileSnapshot file(String path, long size, Instant mtime) {
        return new RemoteFileSnapshot(new RemoteFileKey("ftp1", path),
                new TreeSet<String>(), null, size, mtime, null, false);
    }

    private static RemoteFileSnapshot dir(String name) {
        return new RemoteFileSnapshot(new RemoteFileKey("ftp1", name),
                new TreeSet<String>(), null, 0L, null, null, true);
    }

    private static int countNewStudies(List<DiscoveryDiff> diffs) {
        int total = 0;
        for (DiscoveryDiff diff : diffs) {
            total += diff.getNewStudies().size();
        }
        return total;
    }

    /** 多块轮逐块捕获的 diff 合并：全部新检查目录键的并集（断言只做存在性判断） */
    private static java.util.Set<String> allNewStudyRoots(ArgumentCaptor<DiscoveryDiff> captor) {
        java.util.Set<String> roots = new HashSet<String>();
        for (DiscoveryDiff diff : captor.getAllValues()) {
            roots.addAll(diff.getNewStudies().keySet());
        }
        return roots;
    }
}
