package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.testsupport.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 源删悬行收容单测（2026-09-23 源删对称批 / 审 F2）：
 * 防抖计数只对同一缺失集合连续——指纹（排序路径 SHA-256）变化即重置为 1，
 * 文件轮换 {A},{A},{B} 时 B 不继承 A 的证据；计数与指纹持久在 sync_job，
 * 重启后同集续计；悬行全回归清残留计数连同指纹一并清。
 * 跨度判据（2026-09-28 防抖解耦）：次数够但跨度不足继续等——完成即补位/
 * 到期参与令追加轮高频重入，纯次数判据的防抖窗随调度节奏伸缩，跨度下限
 * 把窗口钉住；首见计时进程内，重启即重新累计（保守方向）。
 * 锚点过期清扫（2026-09-28 外审 P3）：侧门离场（QUARANTINED 终局/人工
 * 复活）的作业锚点无移除点，超 TTL 残留随 reap 顺手清；被清作业同指纹
 * 回来时首见重新锚定、跨度从零累计——确认更慢不更快。
 * 复活重锚（2026-09-28 外审 SIX-2）：reviveTerminal 清计数指纹后同指纹
 * 回到追加轮=新观察周期（计数回 1 即重锚），首见不跨周期继承。
 */
class VanishedArtifactReaperTest {

    private static final Instant NOW = Instant.parse("2026-09-23T02:00:00Z");

    private SyncArtifactRepository artifactRepository;
    private SyncEventRepository eventRepository;
    private SyncJobRepository jobRepository;
    private MutableClock clock;
    private VanishedArtifactReaper reaper;

    @BeforeEach
    void setUp() {
        artifactRepository = mock(SyncArtifactRepository.class);
        eventRepository = mock(SyncEventRepository.class);
        jobRepository = mock(SyncJobRepository.class);
        clock = new MutableClock(NOW);
        // 计数语义用例（轮换/重启/清零）按纯次数判据断言：跨度下限置零，
        // 跨度判据由下方缺省 5min 的专属用例覆盖
        SyncRetryProperties countOnly = new SyncRetryProperties();
        countOnly.setSourceVanishConfirmationMinSpan(Duration.ZERO);
        reaper = new VanishedArtifactReaper(artifactRepository, eventRepository,
                new LedgerStatusWriter(jobRepository), countOnly, clock);
        when(jobRepository.recordSourceMissingObservation(any(Long.class), anyString(),
                anyInt(), anyString())).thenReturn(true);
        when(jobRepository.clearJobCounter(any(Long.class), anyString(),
                any(JobCounter.class))).thenReturn(true);
    }

    @Test
    void rotatingMissingSetsDoNotInheritConfirmations() {
        // 审 F2 复现场景：{A} 缺失两轮后 A 回归、B 开始缺——B 的首次缺失
        // 证据对象已轮换，计数保守回 1 不除名；{B} 续满三轮才落除名，
        // 且除名对象只有 B
        SyncJob job = job("APPENDING");
        when(artifactRepository.findPendingDangling(eq(1L), anyString()))
                .thenReturn(Collections.singletonList("2.dcm"))   // {A} 轮 1
                .thenReturn(Collections.singletonList("2.dcm"))   // {A} 轮 2
                .thenReturn(Collections.singletonList("3.dcm"))   // {B} 轮 1（轮换）
                .thenReturn(Collections.singletonList("3.dcm"))   // {B} 轮 2
                .thenReturn(Collections.singletonList("3.dcm"));  // {B} 轮 3：达标

        // {A} 两轮：计数 1、2
        reaper.reap(job, profile(), snapshot("st/a/1.dcm"));
        reaper.reap(job, profile(), snapshot("st/a/1.dcm"));
        // {B} 首轮：指纹变化重置 1——A 的两次证据不继承
        reaper.reap(job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"));
        verify(artifactRepository, never()).markFailed(any(Long.class), any(), anyString());

        reaper.reap(job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"));
        reaper.reap(job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"));

        verify(artifactRepository).markFailed(eq(1L),
                eq(Collections.singletonList("3.dcm")),
                eq(VanishedArtifactReaper.ERROR_CLASS));
        // 计数轨迹钉死：A=1、2 → B=1、2、3（第 3 次写即除名轮）
        verify(jobRepository, times(5)).recordSourceMissingObservation(eq(1L),
                eq("tok"), anyInt(), anyString());
        ArgumentCaptor<Integer> counts = ArgumentCaptor.forClass(Integer.class);
        verify(jobRepository, times(5)).recordSourceMissingObservation(eq(1L),
                eq("tok"), counts.capture(), anyString());
        assertEquals(Arrays.asList(1, 2, 1, 2, 3), counts.getAllValues());
    }

    @Test
    void restartContinuesObservationFromPersistedCounterAndFingerprint() {
        // 计数与指纹持久在 sync_job（跨重启不丢）：重启后同集首轮递增即达标除名
        SyncJob job = job("APPENDING");
        job.setSourceMissingCount(2);
        job.setSourceMissingFingerprint(
                VanishedArtifactReaper.missingFingerprint(Collections.singletonList("2.dcm")));
        when(artifactRepository.findPendingDangling(eq(1L), anyString()))
                .thenReturn(Collections.singletonList("2.dcm"));

        reaper.reap(job, profile(), snapshot("st/a/1.dcm"));

        verify(jobRepository).recordSourceMissingObservation(eq(1L), eq("tok"), eq(3),
                eq(VanishedArtifactReaper.missingFingerprint(
                        Collections.singletonList("2.dcm"))));
        verify(artifactRepository).markFailed(eq(1L),
                eq(Collections.singletonList("2.dcm")),
                eq(VanishedArtifactReaper.ERROR_CLASS));
        verify(eventRepository).record(eq(1L), eq("xxx2"),
                eq(SyncEventTypes.ARTIFACT_SOURCE_VANISHED),
                eq("source vanished files=1 confirmations=3"));
    }

    @Test
    void restartWithRotatedSetResetsDespiteStaleCounter() {
        // 重启 × 轮换叠加：残留计数 2 属于旧集合指纹，新集合首轮回 1 不除名——
        // 没有指纹列时该形态即生产风险（B 首缺即吃满阈值被误杀）
        SyncJob job = job("APPENDING");
        job.setSourceMissingCount(2);
        job.setSourceMissingFingerprint(
                VanishedArtifactReaper.missingFingerprint(Collections.singletonList("2.dcm")));
        when(artifactRepository.findPendingDangling(eq(1L), anyString()))
                .thenReturn(Collections.singletonList("3.dcm"));

        reaper.reap(job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"));

        verify(jobRepository).recordSourceMissingObservation(eq(1L), eq("tok"), eq(1),
                eq(VanishedArtifactReaper.missingFingerprint(
                        Collections.singletonList("3.dcm"))));
        verify(artifactRepository, never()).markFailed(any(Long.class), any(), anyString());
    }

    @Test
    void allPresentClearsStaleCounterAndFingerprint() {
        // 悬行全回归（快照齐备）＝相反证据：清计数连带清指纹——残留指纹会让
        // 清零后的新缺失集合被误判"轮换"而不重置（错向：该重置时不重置）
        SyncJob job = job("APPENDING");
        job.setSourceMissingCount(2);
        job.setSourceMissingFingerprint("fp-old");
        when(artifactRepository.findPendingDangling(eq(1L), anyString()))
                .thenReturn(Collections.singletonList("2.dcm"));

        reaper.reap(job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"));

        verify(jobRepository).clearJobCounter(eq(1L), eq("tok"),
                eq(JobCounter.SOURCE_MISSING));
        verify(artifactRepository, never()).markFailed(any(Long.class), any(), anyString());
    }

    @Test
    void fingerprintIsOrderInsensitiveAndSetSensitive() {
        // 集合身份：同集合乱序同指纹；成员增/换即不同；空集与单例不同
        List<String> asList = new ArrayList<String>(Arrays.asList("b.dcm", "a.dcm"));
        assertEquals(VanishedArtifactReaper.missingFingerprint(Arrays.asList("a.dcm", "b.dcm")),
                VanishedArtifactReaper.missingFingerprint(asList));
        assertNotEquals(VanishedArtifactReaper.missingFingerprint(
                        Collections.singletonList("a.dcm")),
                VanishedArtifactReaper.missingFingerprint(
                        Collections.singletonList("b.dcm")));
        assertNotEquals(VanishedArtifactReaper.missingFingerprint(
                        Collections.<String>emptyList()),
                VanishedArtifactReaper.missingFingerprint(
                        Collections.singletonList("a.dcm")));
        // 64 位 hex 形态（列宽即按此定）
        assertTrue(VanishedArtifactReaper.missingFingerprint(
                Collections.singletonList("a.dcm")).matches("[0-9a-f]{64}"));
    }

    @Test
    void spanGateHoldsDespiteEnoughCountInFastRounds() {
        // 防抖解耦（2026-09-28）：完成即补位/到期参与令追加轮高频重入——纯
        // 次数判据的防抖窗随调度节奏伸缩（3×30s 也能凑满次数），跨度下限把
        // 窗口钉住：次数够但跨度不足继续等，跨度补齐那轮才除名
        VanishedArtifactReaper paced = new VanishedArtifactReaper(artifactRepository,
                eventRepository, new LedgerStatusWriter(jobRepository),
                new SyncRetryProperties(), clock); // 缺省跨度下限 5min
        SyncJob job = job("APPENDING");
        when(artifactRepository.findPendingDangling(eq(1L), anyString()))
                .thenReturn(Collections.singletonList("2.dcm"));
        BatchSnapshot present = snapshot("st/a/1.dcm");

        paced.reap(job, profile(), present); // 同集首见锚定 NOW
        clock.advance(Duration.ofSeconds(30));
        paced.reap(job, profile(), present); // 计数 2：跨度 30s < 5min
        clock.advance(Duration.ofSeconds(30));
        paced.reap(job, profile(), present); // 计数 3 已够：跨度 60s < 5min 仍拦
        verify(artifactRepository, never()).markFailed(any(Long.class), any(), anyString());

        clock.advance(Duration.ofMinutes(5)); // 跨度 6min ≥ 5min：本轮除名
        paced.reap(job, profile(), present);
        verify(artifactRepository).markFailed(eq(1L),
                eq(Collections.singletonList("2.dcm")),
                eq(VanishedArtifactReaper.ERROR_CLASS));
    }

    @Test
    void restartRestartsSpanConservativelyDespitePersistedCount() {
        // 重启保守（2026-09-28）：持久计数跨重启不丢（可能先于跨度达标），首见
        // 计时进程内重启即重新累计——跨度门继续拦，两判据都过才除名
        VanishedArtifactReaper fresh = new VanishedArtifactReaper(artifactRepository,
                eventRepository, new LedgerStatusWriter(jobRepository),
                new SyncRetryProperties(), clock);
        SyncJob job = job("APPENDING");
        job.setSourceMissingCount(2);
        job.setSourceMissingFingerprint(
                VanishedArtifactReaper.missingFingerprint(Collections.singletonList("2.dcm")));
        when(artifactRepository.findPendingDangling(eq(1L), anyString()))
                .thenReturn(Collections.singletonList("2.dcm"));
        BatchSnapshot present = snapshot("st/a/1.dcm");

        fresh.reap(job, profile(), present); // 计数 3 已够但跨度 0：不除名
        verify(artifactRepository, never()).markFailed(any(Long.class), any(), anyString());

        clock.advance(Duration.ofMinutes(5));
        fresh.reap(job, profile(), present); // 跨度补齐：除名
        verify(artifactRepository).markFailed(eq(1L),
                eq(Collections.singletonList("2.dcm")),
                eq(VanishedArtifactReaper.ERROR_CLASS));
    }

    @Test
    void staleAnchorFromSidewaysExitIsPurgedAndSpanRestarts() {
        // 外审 P3（2026-09-28）：观察中途侧门离场（QUAR/人工复活）的作业
        // 锚点原先永久残留。超 TTL 后任何 reap 入口顺手清扫——被清作业同
        // 指纹回来时次数虽够（持久计数不丢），跨度从零重新累计继续拦；
        // 若无清扫，第三轮跨度已是 25h+5m 必然除名，never 断言即清扫证明
        VanishedArtifactReaper paced = new VanishedArtifactReaper(artifactRepository,
                eventRepository, new LedgerStatusWriter(jobRepository),
                new SyncRetryProperties(), clock); // 缺省跨度下限 5min
        SyncJob job = job("APPENDING");
        when(artifactRepository.findPendingDangling(eq(1L), anyString()))
                .thenReturn(Collections.singletonList("2.dcm"));
        BatchSnapshot present = snapshot("st/a/1.dcm");

        paced.reap(job, profile(), present); // 计数 1：同集首见锚定 NOW
        clock.advance(Duration.ofMinutes(5));
        paced.reap(job, profile(), present); // 计数 2：跨度 5m

        clock.advance(Duration.ofHours(25)); // 锚点 5m+25h > TTL 24h：本轮入口已清
        paced.reap(job, profile(), present); // 计数 3 已够：首见重锚，跨度 0 < 5m 仍拦
        verify(artifactRepository, never()).markFailed(any(Long.class), any(), anyString());

        clock.advance(Duration.ofMinutes(5)); // 重锚后跨度补齐：除名（清扫方向保守不挡终局）
        paced.reap(job, profile(), present);
        verify(artifactRepository).markFailed(eq(1L),
                eq(Collections.singletonList("2.dcm")),
                eq(VanishedArtifactReaper.ERROR_CLASS));
    }

    @Test
    void revivedEpisodeReanchorsSpanDespiteSameFingerprint() {
        // 外审 SIX-2（2026-09-28）：QUAR 侧门离场 → 人工复活（reviveTerminal
        // 清持久计数与指纹）→ 同指纹回到追加轮再观察——持久计数从 1 重起，
        // 进程内锚点不得继承上一周期首见时刻：否则新周期 2 分钟即凑满次数、
        // 凭假跨度（相对旧锚 62min）提前除名，跨度门被绕过。观察计数回到 1
        // 即重锚=与持久计数同生命周期。
        VanishedArtifactReaper paced = new VanishedArtifactReaper(artifactRepository,
                eventRepository, new LedgerStatusWriter(jobRepository),
                new SyncRetryProperties(), clock); // 缺省跨度下限 5min
        SyncJob job = job("APPENDING");
        when(artifactRepository.findPendingDangling(eq(1L), anyString()))
                .thenReturn(Collections.singletonList("2.dcm"));
        BatchSnapshot present = snapshot("st/a/1.dcm");

        paced.reap(job, profile(), present); // 旧周期计数 1：首见锚定 NOW
        clock.advance(Duration.ofMinutes(60));
        paced.reap(job, profile(), present); // 旧周期计数 2：未达 3 不除名

        // 侧门离场后人工复活：持久计数与指纹清零——下轮领取到的快照即 0/null
        job.setSourceMissingCount(0);
        job.setSourceMissingFingerprint(null);

        paced.reap(job, profile(), present); // 新周期计数 1：此刻重锚
        clock.advance(Duration.ofMinutes(1));
        paced.reap(job, profile(), present); // 新周期计数 2
        clock.advance(Duration.ofMinutes(1));
        paced.reap(job, profile(), present); // 计数 3 已够：新周期真实跨度 2min < 5min 仍拦
        verify(artifactRepository, never()).markFailed(any(Long.class), any(), anyString());

        clock.advance(Duration.ofMinutes(4)); // 新周期跨度 6min ≥ 5min：除名
        paced.reap(job, profile(), present);
        verify(artifactRepository).markFailed(eq(1L),
                eq(Collections.singletonList("2.dcm")),
                eq(VanishedArtifactReaper.ERROR_CLASS));
    }

    // ==================== 夹具 ====================

    private SyncJob job(String state) {
        SyncJob job = new SyncJob();
        job.setId(1L);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot("st/a");
        job.setState(state);
        job.setClaimToken("tok");
        job.setClaimExpiresAt(LocalDateTime.now().plusMinutes(30));
        return job;
    }

    private HospitalProfile profile() {
        return HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .build();
    }

    private BatchSnapshot snapshot(String... relativePaths) {
        SortedMap<RemoteFileKey, RemoteFileSnapshot> files =
                new TreeMap<>(java.util.Comparator.comparing(RemoteFileKey::toString));
        for (String relative : relativePaths) {
            files.put(new RemoteFileKey("FTP", relative), new RemoteFileSnapshot(
                    new RemoteFileKey("FTP", relative), new TreeSet<>(), "/st/a",
                    100L, null, null, false));
        }
        return new BatchSnapshot(new StudyJobKey("xxx2", "st/a", 1L), "st/a", files, NOW);
    }
}
