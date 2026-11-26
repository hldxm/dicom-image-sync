package com.ykys.dicomparser.application.discovery;

import com.ykys.dicomparser.application.discovery.LedgerUpsertService.DiscoveryLedgerResult;
import com.ykys.dicomparser.domain.model.DiscoveryDiff;
import com.ykys.dicomparser.domain.model.StudyFileFact;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.policy.RevivalPolicy;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发现结果落台账单测（4.4 步骤 2 / 9.1 分流）：
 * NEW 入账、REGISTERED 无主 CAS 转 APPENDING、登记面 QUAR 指纹复活转追加
 *（2026-10-13 外审 F1）、终态复活、非终态只补事实清锚点、
 * 锚定候选排除本轮有新文件的目录。
 */
class LedgerUpsertServiceTest {

    private static final Instant T1 = Instant.parse("2026-08-28T01:00:00Z");

    private SyncJobRepository jobRepository;
    private SyncArtifactRepository artifactRepository;
    private SyncEventRepository eventRepository;
    private LedgerUpsertService service;

    @BeforeEach
    void setUp() {
        jobRepository = mock(SyncJobRepository.class);
        artifactRepository = mock(SyncArtifactRepository.class);
        eventRepository = mock(SyncEventRepository.class);
        service = new LedgerUpsertService(jobRepository, artifactRepository,
                eventRepository, new RevivalPolicy());
    }

    @Test
    void newStudyInsertsJobArtifactsAndEvent() {
        when(jobRepository.insertDiscovered("xxx12", "S1")).thenReturn(101L);
        DiscoveryDiff diff = diff(diffNew("S1", fact("f1.dcm")), null);
        Map<String, SyncJob> ledger = new HashMap<String, SyncJob>();

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledger, 100);

        assertEquals(1, result.getDiscovered());
        verify(artifactRepository).upsertPendingFacts(101L,
                Collections.singletonList(fact("f1.dcm")));
        verify(eventRepository).record(101L, "xxx12", SyncEventTypes.JOB_DISCOVERED, "files=1");
    }

    @Test
    void duplicateInsertFallsThroughWithoutSideEffects() {
        when(jobRepository.insertDiscovered("xxx12", "S1")).thenReturn(null);
        DiscoveryDiff diff = diff(diffNew("S1", fact("f1.dcm")), null);

        DiscoveryLedgerResult result = service.apply("xxx12", diff,
                new HashMap<String, SyncJob>(), 100);

        assertEquals(0, result.getDiscovered());
        verify(artifactRepository, never()).upsertPendingFacts(any(java.lang.Long.class),
                anyList());
        verify(eventRepository, never()).record(any(java.lang.Long.class), anyString(),
                anyString(), anyString());
    }

    @Test
    void registeredWithNewFilesMovesToAppendingUnclaimed() {
        SyncJob job = job(101L, "REGISTERED", "S1");
        when(jobRepository.compareAndSetStateUnclaimed(101L,
                com.ykys.dicomparser.domain.model.SyncJobState.REGISTERED,
                com.ykys.dicomparser.domain.model.SyncJobState.APPENDING,
                "发现 1 个新文件")).thenReturn(true);
        DiscoveryDiff diff = diff(null, diffChanged("S1", fact("f2.dcm")));
        Map<String, SyncJob> ledger = ledgerOf(job);

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledger, 100);

        assertEquals(1, result.getAppending());
        verify(artifactRepository).upsertPendingFacts(101L,
                Collections.singletonList(fact("f2.dcm")));
        verify(eventRepository).record(101L, "xxx12", SyncEventTypes.JOB_APPENDING, "files=1");
        verify(jobRepository, never()).markSourceChanged(101L);
    }

    @Test
    void registeredWithEmptyFreshSignalsClearedSource() {
        // E13：diff 送来空列表=源清空信号——消息与事件区分于常规追加，
        // 语义同为 REGISTERED→APPENDING，下载段领取后走空源确认窗终局
        SyncJob job = job(101L, "REGISTERED", "S1");
        when(jobRepository.compareAndSetStateUnclaimed(101L,
                com.ykys.dicomparser.domain.model.SyncJobState.REGISTERED,
                com.ykys.dicomparser.domain.model.SyncJobState.APPENDING,
                "源目录已清空，转追加链确认")).thenReturn(true);
        DiscoveryDiff diff = diff(null, emptyChanged("S1"));

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledgerOf(job), 100);

        assertEquals(1, result.getAppending());
        verify(artifactRepository).upsertPendingFacts(101L, Collections.emptyList());
        verify(eventRepository).record(101L, "xxx12", SyncEventTypes.JOB_APPENDING,
                "files=0 source-cleared");
    }

    @Test
    void registeredVanishedReappearMovesToAppendingAndResetsArtifacts() {
        // 审 F1：载荷=FAILED/SOURCE_VANISHED 工件的重现事实。CAS 先行（顺序钉死：
        // 先复位会留下 PENDING 悬行+REGISTERED，触发器认 FAILED 状态即死链），
        // 命中后 upsert 走 ODKU 的 FAILED 复位分支（PENDING 重走下载）
        SyncJob job = job(101L, "REGISTERED", "S1");
        when(jobRepository.compareAndSetStateUnclaimed(101L,
                com.ykys.dicomparser.domain.model.SyncJobState.REGISTERED,
                com.ykys.dicomparser.domain.model.SyncJobState.APPENDING,
                "源删除名文件回归 1 个，复位重走下载")).thenReturn(true);
        DiscoveryDiff diff = diff(null, diffChanged("S1", fact("2.dcm")),
                Collections.singleton("S1"));

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledgerOf(job), 100);

        assertEquals(1, result.getAppending());
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(
                jobRepository, artifactRepository);
        inOrder.verify(jobRepository).compareAndSetStateUnclaimed(eq(101L),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class), anyString());
        inOrder.verify(artifactRepository).upsertPendingFacts(101L,
                Collections.singletonList(fact("2.dcm")));
        verify(eventRepository).record(101L, "xxx12", SyncEventTypes.JOB_APPENDING,
                "files=1 vanished-reappeared");
    }

    @Test
    void registeredVanishedReappearCasMissKeepsArtifactsFailed() {
        // CAS 未命中（并发流转/被领取）：工件保持 FAILED 不写事实——下轮扫描
        // 同判再触发（自愈）；与常规追加的 facts-first 不同（那里 PENDING 事实
        // 先行无害，这里先复位=复活 4a162b3 修的原死链）
        SyncJob job = job(101L, "REGISTERED", "S1");
        when(jobRepository.compareAndSetStateUnclaimed(any(java.lang.Long.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                anyString())).thenReturn(false);
        DiscoveryDiff diff = diff(null, diffChanged("S1", fact("2.dcm")),
                Collections.singleton("S1"));

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledgerOf(job), 100);

        assertEquals(0, result.getAppending());
        verify(artifactRepository, never()).upsertPendingFacts(any(java.lang.Long.class),
                anyList());
        verify(eventRepository, never()).record(any(java.lang.Long.class), anyString(),
                anyString(), anyString());
    }

    @Test
    void appendingCasFailureKeepsFactsAndSkipsEvent() {
        SyncJob job = job(101L, "REGISTERED", "S1");
        when(jobRepository.compareAndSetStateUnclaimed(any(java.lang.Long.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                anyString())).thenReturn(false);
        DiscoveryDiff diff = diff(null, diffChanged("S1", fact("f2.dcm")));

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledgerOf(job), 100);

        assertEquals(0, result.getAppending());
        // PENDING 事实先行落账，APPENDING 留给下轮扫描再触发
        verify(artifactRepository).upsertPendingFacts(101L,
                Collections.singletonList(fact("f2.dcm")));
        verify(eventRepository, never()).record(any(java.lang.Long.class), anyString(),
                eq(SyncEventTypes.JOB_APPENDING), anyString());
    }

    @Test
    void registrationFaceQuarantineRevivesToAppending() {
        // 2026-10-13 外审 F1：登记面隔离（指纹判别）＋新文件证据——CAS
        // QUARANTINED→APPENDING 转追加链，文件本体已发布在库，注册侧裁决
        // 不阻断新文件同步；CAS 先行防 PENDING 悬行死链（源删回归同因）
        SyncJob job = job(101L, "QUARANTINED", "S1");
        job.setMessage("Oracle 契约冲突，转人工裁决: xxx");
        when(jobRepository.compareAndSetStateUnclaimed(101L,
                com.ykys.dicomparser.domain.model.SyncJobState.QUARANTINED,
                com.ykys.dicomparser.domain.model.SyncJobState.APPENDING,
                "登记面隔离后源端新增 1 个文件，转追加链")).thenReturn(true);
        DiscoveryDiff diff = diff(null, diffChanged("S1", fact("f2.dcm")));

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledgerOf(job), 100);

        assertEquals(1, result.getAppending());
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(
                jobRepository, artifactRepository);
        inOrder.verify(jobRepository).compareAndSetStateUnclaimed(eq(101L),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class), anyString());
        inOrder.verify(artifactRepository).upsertPendingFacts(101L,
                Collections.singletonList(fact("f2.dcm")));
        verify(eventRepository).record(101L, "xxx12", SyncEventTypes.JOB_APPENDING,
                "files=1 registration-quarantine-revived");
        verify(jobRepository, never()).markSourceChanged(101L);
    }

    @Test
    void registrationFaceQuarantineCasMissWritesNothing() {
        // CAS 未命中（人工并发解除/已流转）：不写 PENDING 事实（会吞掉 fresh
        // 证据成死链）、不记事件——下轮扫描按新状态再判
        SyncJob job = job(101L, "QUARANTINED", "S1");
        job.setMessage("uk 认领台账缺失（工件已 UK_CLAIMED 而认领行不在场），人工核对");
        when(jobRepository.compareAndSetStateUnclaimed(any(java.lang.Long.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                anyString())).thenReturn(false);
        DiscoveryDiff diff = diff(null, diffChanged("S1", fact("f2.dcm")));

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledgerOf(job), 100);

        assertEquals(0, result.getAppending());
        assertEquals(0, result.getRevived());
        verify(artifactRepository, never()).upsertPendingFacts(any(java.lang.Long.class),
                anyList());
        verify(eventRepository, never()).record(any(java.lang.Long.class), anyString(),
                anyString(), anyString());
    }

    @Test
    void downloadFaceQuarantineInChangedIsNoop() {
        // 防御对照：下载面 QUAR 即便进了 changed（正常 diff 不送——指纹不
        // 命中走 manuallyHeld），落账侧不 CAS 不复活（RevivalPolicy 判 QUAR
        // 无自动复活）＝零写，维持人工扣押
        SyncJob job = job(101L, "QUARANTINED", "S1");
        job.setMessage("目录归属冲突：批内含 2 个 Study，转人工裁决");
        DiscoveryDiff diff = diff(null, diffChanged("S1", fact("f2.dcm")));

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledgerOf(job), 100);

        assertEquals(0, result.getAppending());
        assertEquals(0, result.getRevived());
        verify(artifactRepository, never()).upsertPendingFacts(any(java.lang.Long.class),
                anyList());
        verify(jobRepository, never()).compareAndSetStateUnclaimed(any(java.lang.Long.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class), anyString());
        verify(jobRepository, never()).reviveTerminal(any(java.lang.Long.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class), anyString());
    }

    @Test
    void revivableTerminalWithNewFilesRevives() {
        SyncJob job = job(101L, "UNPARSEABLE", "S1");
        when(jobRepository.reviveTerminal(101L,
                com.ykys.dicomparser.domain.model.SyncJobState.UNPARSEABLE,
                "自动复活: 源端出现新文件")).thenReturn(true);
        DiscoveryDiff diff = diff(null, diffChanged("S1", fact("f2.dcm")));

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledgerOf(job), 100);

        assertEquals(1, result.getRevived());
        verify(eventRepository).record(101L, "xxx12", SyncEventTypes.JOB_REVIVED,
                "源端出现新文件");
        verify(artifactRepository).upsertPendingFacts(101L,
                Collections.singletonList(fact("f2.dcm")));
    }

    @Test
    void nonTerminalInProgressOnlyRefreshesFactsAndAnchor() {
        SyncJob job = job(101L, "TRANSFERRING", "S1");
        DiscoveryDiff diff = diff(null, diffChanged("S1", fact("f2.dcm")));

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledgerOf(job), 100);

        assertEquals(1, result.getRefreshed());
        verify(artifactRepository).upsertPendingFacts(101L,
                Collections.singletonList(fact("f2.dcm")));
        verify(jobRepository).markSourceChanged(101L);
        verify(jobRepository, never()).compareAndSetStateUnclaimed(any(java.lang.Long.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class), anyString());
        verify(eventRepository, never()).record(any(java.lang.Long.class), anyString(),
                anyString(), anyString());
    }

    @Test
    void anchoringSkipsRootsTouchedThisRound() {
        SyncJob changed = job(101L, "DISCOVERED", "S1");
        SyncJob quiet = job(102L, "OBSERVING", "S2");
        SyncJob fresh = job(103L, "DISCOVERED", "S3"); // 本轮刚入账的新目录
        when(jobRepository.selectAnchoringCandidates("xxx12", 100))
                .thenReturn(Arrays.asList(changed, quiet, fresh));
        when(jobRepository.anchorStableSince(102L)).thenReturn(true);
        when(jobRepository.anchorStableSince(103L)).thenReturn(true);
        when(jobRepository.insertDiscovered("xxx12", "S3")).thenReturn(103L);
        DiscoveryDiff diff = diff(diffNew("S3", fact("f1.dcm")),
                diffChanged("S1", fact("f2.dcm")));

        DiscoveryLedgerResult result = service.apply("xxx12", diff, ledgerOf(changed), 100);

        assertEquals(1, result.getAnchored(), "只有本轮无新文件的 S2 被锚定");
        verify(jobRepository).anchorStableSince(102L);
        verify(jobRepository, never()).anchorStableSince(101L);
        verify(jobRepository, never()).anchorStableSince(103L);
    }

    @Test
    void anchorGuardRejectingStillCountsOthers() {
        SyncJob quiet = job(102L, "OBSERVING", "S2");
        when(jobRepository.selectAnchoringCandidates("xxx12", 100))
                .thenReturn(Collections.singletonList(quiet));
        when(jobRepository.anchorStableSince(102L)).thenReturn(false); // SQL 守卫 0 行
        DiscoveryDiff diff = diff(null, null);

        DiscoveryLedgerResult result = service.apply("xxx12", diff,
                new HashMap<String, SyncJob>(), 100);

        assertEquals(0, result.getAnchored());
    }

    @Test
    void ftpBlockedRevivesOnScanSuccessWithoutNewFiles() {
        // F-01：apply 被调用即本轮扫描成功=FTP 可达。FTP_BLOCKED 转态前提是
        // 文件早已全部入账，FTP 恢复后目录常常再无新路径——不进 changedStudies
        // 也要复活，否则终态作业对"单纯恢复"永久失聪
        SyncJob blocked = job(201L, "FTP_BLOCKED", "S9");
        when(jobRepository.selectClaimable(anyString(), anyList(), anyInt()))
                .thenReturn(Collections.singletonList(blocked));
        when(jobRepository.reviveTerminal(201L,
                com.ykys.dicomparser.domain.model.SyncJobState.FTP_BLOCKED,
                "自动复活: FTP恢复可达")).thenReturn(true);

        DiscoveryLedgerResult result = service.apply("xxx12",
                diff(null, null), new HashMap<String, SyncJob>(), 100);

        assertEquals(1, result.getRevived());
        verify(eventRepository).record(201L, "xxx12", SyncEventTypes.JOB_REVIVED,
                "FTP恢复可达");
    }

    @Test
    void ftpBlockedReviveCasMissCountsNothingAndSkipsEvent() {
        // 兜底轮 CAS 0 行（并发已复活/人工已处置）：幂等跳过，不记事件
        SyncJob blocked = job(201L, "FTP_BLOCKED", "S9");
        when(jobRepository.selectClaimable(anyString(), anyList(), anyInt()))
                .thenReturn(Collections.singletonList(blocked));
        when(jobRepository.reviveTerminal(any(java.lang.Long.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class),
                anyString())).thenReturn(false);

        DiscoveryLedgerResult result = service.apply("xxx12",
                diff(null, null), new HashMap<String, SyncJob>(), 100);

        assertEquals(0, result.getRevived());
        verify(eventRepository, never()).record(any(java.lang.Long.class),
                anyString(), anyString(), anyString());
    }

    @Test
    void scanSuccessRevivalIgnoresNonFtpBlockedRows() {
        // 防御：状态集查出脏行（UNPARSEABLE 等）不走扫描成功通道——
        // 它们的复活证据是"新路径"，FTP 可达不构成证据
        SyncJob unparseable = job(202L, "UNPARSEABLE", "S8");
        when(jobRepository.selectClaimable(anyString(), anyList(), anyInt()))
                .thenReturn(Collections.singletonList(unparseable));

        service.apply("xxx12", diff(null, null), new HashMap<String, SyncJob>(), 100);

        verify(jobRepository, never()).reviveTerminal(any(java.lang.Long.class),
                any(com.ykys.dicomparser.domain.model.SyncJobState.class), anyString());
    }

    // ==================== 夹具 ====================

    private static StudyFileFact fact(String path) {
        return new StudyFileFact(path, T1, 10L);
    }

    private static Map<String, List<StudyFileFact>> diffNew(String root, StudyFileFact fact) {
        Map<String, List<StudyFileFact>> map = new LinkedHashMap<String, List<StudyFileFact>>();
        map.put(root, Collections.singletonList(fact));
        return map;
    }

    private static Map<String, List<StudyFileFact>> diffChanged(String root, StudyFileFact fact) {
        Map<String, List<StudyFileFact>> map = new LinkedHashMap<String, List<StudyFileFact>>();
        map.put(root, Collections.singletonList(fact));
        return map;
    }

    /** E13 清空信号形态：changedStudies 载荷为空列表 */
    private static Map<String, List<StudyFileFact>> emptyChanged(String root) {
        Map<String, List<StudyFileFact>> map = new LinkedHashMap<String, List<StudyFileFact>>();
        map.put(root, Collections.emptyList());
        return map;
    }

    private static DiscoveryDiff diff(Map<String, List<StudyFileFact>> newStudies,
                                      Map<String, List<StudyFileFact>> changedStudies) {
        return diff(newStudies, changedStudies, Collections.<String>emptySet());
    }

    /** 审 F1：vanishedReappearedRoots 标记的 changed 载荷=源删除名回归复位（CAS 先行） */
    private static DiscoveryDiff diff(Map<String, List<StudyFileFact>> newStudies,
                                      Map<String, List<StudyFileFact>> changedStudies,
                                      java.util.Set<String> vanishedReappearedRoots) {
        return new DiscoveryDiff(
                newStudies == null
                        ? Collections.<String, List<StudyFileFact>>emptyMap() : newStudies,
                changedStudies == null
                        ? Collections.<String, List<StudyFileFact>>emptyMap() : changedStudies,
                Collections.<String>emptyList(), 0, 0, vanishedReappearedRoots);
    }

    private static Map<String, SyncJob> ledgerOf(SyncJob... jobs) {
        Map<String, SyncJob> byRoot = new HashMap<String, SyncJob>();
        for (SyncJob job : jobs) {
            byRoot.put(job.getRemoteStudyRoot(), job);
        }
        return byRoot;
    }

    private static SyncJob job(long id, String state, String root) {
        SyncJob job = new SyncJob();
        job.setId(id);
        job.setHospitalCode("xxx12");
        job.setRemoteStudyRoot(root);
        job.setState(state);
        return job;
    }
}
