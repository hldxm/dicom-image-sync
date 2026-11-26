package com.ykys.dicomparser.application.discovery;

import com.ykys.dicomparser.domain.model.DiscoveryDiff;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.StudyFileFact;
import com.ykys.dicomparser.domain.model.StudyScan;
import com.ykys.dicomparser.application.download.LedgerDownloadService;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.policy.FileTypePolicy;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 快照 × 台账纯内存比对单测（4.4 / 9.1）：
 * 新文件证据 = 新路径；同路径 mtime/size 变化只计 pathReuse；
 * QUARANTINED/CANCELLED 目录不进 changed（人工扣押）——登记面隔离的
 * QUARANTINED 例外（2026-10-13 外审 F1，指纹判别见 QuarantineFacePolicy）。
 */
class SnapshotDiffServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Instant T1 = Instant.parse("2026-08-28T01:00:00Z");
    private static final Instant T2 = Instant.parse("2026-08-28T02:00:00Z");

    private final SnapshotDiffService service =
            new SnapshotDiffService(Clock.fixed(T2, ZONE), new FileTypePolicy());

    @Test
    void unknownRootIsNewStudy() {
        StudyScan scan = scanOf(facts("S1", fact("f1.dcm", 10L, T1)));
        DiscoveryDiff diff = diff(scan, Collections.<String, SyncJob>emptyMap(),
                Collections.<Long, List<SyncArtifact>>emptyMap());

        assertEquals(1, diff.getNewStudies().size());
        assertTrue(diff.getNewStudies().containsKey("S1"));
        assertEquals(0, diff.getChangedStudies().size());
        assertEquals(0, diff.getPathReuseCount());
    }

    @Test
    void knownRootWithoutNewPathsIsUnchanged() {
        SyncJob job = job(1L, "OBSERVING");
        SyncArtifact artifact = artifact(1L, "f1.dcm", 10L, T1);
        StudyScan scan = scanOf(facts("S1", fact("f1.dcm", 10L, T1)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, artifact));

        assertEquals(0, diff.getNewStudies().size());
        assertEquals(0, diff.getChangedStudies().size());
        assertEquals(Arrays.asList("S1"), diff.getUnchangedRoots());
        assertEquals(0, diff.getPathReuseCount(), "完全一致的重见是稳态，不计数");
    }

    @Test
    void emptySourceDirectoryNonEmptyAgainIsChangedEvenIfAllPathsKnown() {
        // PR-V6c（测试集 E03）：EMPTY_SOURCE 终态前提=目录持续为空，"目录又有内容"
        // 本身就是复活证据——同名重投（全部路径台账已见、只 mtime 变）在
        // fresh 判据下永不触发复活，终态 job 对其永久失聪（人工改0重抽场景）
        SyncJob job = job(1L, "EMPTY_SOURCE");
        SyncArtifact artifact = artifact(1L, "f1.dcm", 10L, T1);
        StudyScan scan = scanOf(facts("S1", fact("f1.dcm", 20L, T2))); // 同路径，size/mtime 变

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, artifact));

        assertEquals(1, diff.getChangedStudies().size(), "空源终态+目录非空必须进复活评估");
        assertEquals(1, diff.getChangedStudies().get("S1").size());
        assertEquals(0, diff.getUnchangedRoots().size());
        assertTrue(diff.getPathReuseCount() >= 1, "pathReuse 计数照记（观察语义不变）");
    }

    @Test
    void pureAttachmentEmptySourceUnchangedDirectoryIsNotRevived() {
        // 2026-09-29 外审 FOUR-4：纯附件终局时目录本就非空，附件原样在场重见
        // 不是复活证据——按 E03 特判复活会进入复活→重处理→再终局无限循环；
        // 判别=终局消息常量。对照组=物理空源（消息非该常量，上一用例）同形
        // 重见仍按 E03 复活
        SyncJob job = job(1L, "EMPTY_SOURCE");
        job.setMessage(LedgerDownloadService.PURE_ATTACHMENT_TERMINAL_MESSAGE);
        SyncArtifact artifact = artifact(1L, "1.jpg", 10L, T1);
        StudyScan scan = scanOf(facts("S1", fact("1.jpg", 10L, T1))); // 附件原样在场

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, artifact));

        assertEquals(0, diff.getChangedStudies().size());
        assertEquals(Arrays.asList("S1"), diff.getUnchangedRoots());
    }

    @Test
    void pureAttachmentEmptySourceNewPathStillRevives() {
        // 纯附件终态目录出现台账未见的新路径（医院补传 DICOM 等）仍必须复活：
        // 走 freshPaths 通用终态分支，静默规则只豁免"完全无新证据"的原样重见
        SyncJob job = job(1L, "EMPTY_SOURCE");
        job.setMessage(LedgerDownloadService.PURE_ATTACHMENT_TERMINAL_MESSAGE);
        SyncArtifact artifact = artifact(1L, "1.jpg", 10L, T1);
        StudyScan scan = scanOf(facts("S1",
                fact("1.jpg", 10L, T1),
                fact("2.dcm", 20L, T2))); // 新路径=新证据

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, artifact));

        assertEquals(1, diff.getChangedStudies().size());
        assertEquals(1, diff.getChangedStudies().get("S1").size());
        assertEquals("2.dcm", diff.getChangedStudies().get("S1").get(0).getRelativePath());
    }

    @Test
    void pureAttachmentTerminalKnownPendingDicomReturnRevives() {
        // 2026-09-29 外审 TWO-1：消失→终局→原路径恢复的死角——终局时 2.dcm 尚为
        // PENDING（纯附件判据只看当轮 staged 文件，未下载的 DICOM 不在其中）、
        // 医院移走它后 jpg-only 批落纯附件终局；reaper 只认 APPENDING 入口从未
        // 把 2.dcm 落 FAILED/SOURCE_VANISHED，医院原路径放回时路径已知不进
        // freshPaths、非 FAILED 不进 vanishedReappeared——静默规则永久吞复活。
        // 收窄=快照出现 DICOM 可解析类即终局前提（源端无 DICOM）矛盾，照 E03
        // 以全量快照为载荷复活（已知 PENDING 工件落账 ODKU 幂等）
        SyncJob job = job(1L, "EMPTY_SOURCE");
        job.setMessage(LedgerDownloadService.PURE_ATTACHMENT_TERMINAL_MESSAGE);
        SyncArtifact jpg = artifact(1L, "1.jpg", 10L, T1);
        SyncArtifact dicom = artifact(1L, "2.dcm", 20L, T1); // 终局时未下载，恒 PENDING
        StudyScan scan = scanOf(facts("S1",
                fact("1.jpg", 10L, T1),
                fact("2.dcm", 20L, T1))); // 原路径放回，同值重见

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, jpg, dicom));

        assertEquals(1, diff.getChangedStudies().size(), "已知 PENDING DICOM 原路径重见必须复活");
        assertEquals(2, diff.getChangedStudies().get("S1").size(), "载荷=全量快照（E03 同款）");
        assertEquals(0, diff.getUnchangedRoots().size());
    }

    @Test
    void pureAttachmentTerminalNonDicomKnownReturnStaysSilent() {
        // 判别只认 DICOM 可解析类：附件（jpg）与其他现网文件（txt）已知路径重见
        // 不破坏「源端无 DICOM」终局前提——目录仍无 DICOM，复活只会进
        // 复活→再终局循环（FOUR-4 同论证），保持静默待人工
        SyncJob job = job(1L, "EMPTY_SOURCE");
        job.setMessage(LedgerDownloadService.PURE_ATTACHMENT_TERMINAL_MESSAGE);
        SyncArtifact jpg = artifact(1L, "1.jpg", 10L, T1);
        SyncArtifact txt = artifact(1L, "2.txt", 20L, T1);
        StudyScan scan = scanOf(facts("S1",
                fact("1.jpg", 10L, T1),
                fact("2.txt", 20L, T1)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, jpg, txt));

        assertEquals(0, diff.getChangedStudies().size());
        assertEquals(Arrays.asList("S1"), diff.getUnchangedRoots());
    }

    @Test
    void pureAttachmentTerminalDigitSuffixDicomReturnRevives() {
        // 数字后缀类（.*\.数字$ 结尾）同属 DICOM 可解析类——已知路径重见同样复活
        SyncJob job = job(1L, "EMPTY_SOURCE");
        job.setMessage(LedgerDownloadService.PURE_ATTACHMENT_TERMINAL_MESSAGE);
        SyncArtifact jpg = artifact(1L, "1.jpg", 10L, T1);
        SyncArtifact numbered = artifact(1L, "IMG0007.7", 20L, T1);
        StudyScan scan = scanOf(facts("S1",
                fact("1.jpg", 10L, T1),
                fact("IMG0007.7", 20L, T1)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, jpg, numbered));

        assertEquals(1, diff.getChangedStudies().size());
        assertEquals(0, diff.getUnchangedRoots().size());
    }

    @Test
    void registeredEmptyBucketIsClearedSourceSignal() {
        // E13：REGISTERED 目录本轮确认为空——空列表即清空信号载荷，进 changed
        // 转 APPENDING 交下载段空源确认窗终局（第 22 边 APPENDING→EMPTY_SOURCE）
        SyncJob job = job(1L, "REGISTERED");
        StudyScan scan = scanOf(facts("S1"));

        DiscoveryDiff diff = diff(scan, ledger("S1", job),
                artifacts(1L, artifact(1L, "f1.dcm", 10L, T1)));

        assertEquals(1, diff.getChangedStudies().size());
        assertTrue(diff.getChangedStudies().get("S1").isEmpty());
        assertEquals(0, diff.getUnchangedRoots().size());
    }

    @Test
    void unknownEmptyDirectoryStaysInvisible() {
        // 医院预建空目录不造零文件 DISCOVERED 作业（既有形态维持）：
        // 空桶只对已知目录承载清空信号
        StudyScan scan = scanOf(facts("S1"));

        DiscoveryDiff diff = diff(scan,
                Collections.<String, SyncJob>emptyMap(),
                Collections.<Long, List<SyncArtifact>>emptyMap());

        assertEquals(0, diff.getNewStudies().size());
        assertEquals(0, diff.getChangedStudies().size());
    }

    @Test
    void nonRegisteredEmptyBucketsAreUnchanged() {
        // 其余状态不重复发清空信号：OBSERVING/APPENDING 的空源确认由下载段
        // 领取扫描承载（这里发信号反而绕过确认窗），EMPTY_SOURCE+空=终态续命
        for (String state : new String[]{"DISCOVERED", "OBSERVING", "TRANSFERRING",
                "REGISTERING", "APPENDING", "EMPTY_SOURCE"}) {
            SyncJob job = job(1L, state);
            StudyScan scan = scanOf(facts("S1"));
            DiscoveryDiff diff = diff(scan, ledger("S1", job),
                    artifacts(1L, artifact(1L, "f1.dcm", 10L, T1)));
            assertEquals(0, diff.getChangedStudies().size(), state);
            assertEquals(Arrays.asList("S1"), diff.getUnchangedRoots(), state);
        }
    }

    @Test
    void registeredDirectoryWithOnlyPathReuseStaysUnchanged() {
        // 对照组：非 EMPTY_SOURCE 态的同名重投仍走 pathReuse 观察（防抖语义不变），
        // 只有空源终态放宽——防 UNPARSEABLE 同名重投循环复活
        SyncJob job = job(1L, "REGISTERED");
        SyncArtifact artifact = artifact(1L, "f1.dcm", 10L, T1);
        StudyScan scan = scanOf(facts("S1", fact("f1.dcm", 20L, T2)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, artifact));

        assertEquals(0, diff.getChangedStudies().size());
        assertEquals(Arrays.asList("S1"), diff.getUnchangedRoots());
    }

    @Test
    void samePathDifferentMetadataIsPathReuseNotNewEvidence() {
        SyncJob job = job(1L, "REGISTERED");
        SyncArtifact artifact = artifact(1L, "f1.dcm", 10L, T1);
        // mtime 与 size 都变了，但路径已入账——不算新证据
        StudyScan scan = scanOf(facts("S1", fact("f1.dcm", 99L, T2)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, artifact));

        assertEquals(0, diff.getChangedStudies().size());
        assertEquals(Arrays.asList("S1"), diff.getUnchangedRoots());
        assertEquals(1, diff.getPathReuseCount());
    }

    @Test
    void newPathOnKnownRootIsChangedStudy() {
        SyncJob job = job(1L, "REGISTERED");
        SyncArtifact known = artifact(1L, "f1.dcm", 10L, T1);
        StudyScan scan = scanOf(facts("S1",
                fact("f1.dcm", 10L, T1),
                fact("f2.dcm", 20L, T1)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, known));

        assertEquals(1, diff.getChangedStudies().size());
        List<StudyFileFact> fresh = diff.getChangedStudies().get("S1");
        assertEquals(1, fresh.size());
        assertEquals("f2.dcm", fresh.get(0).getRelativePath());
        assertEquals(0, diff.getUnchangedRoots().size());
    }

    @Test
    void registeredAndRevivableTerminalsStayInChanged() {
        // REGISTERED / FTP_BLOCKED / EMPTY_SOURCE / UNPARSEABLE 收到新文件都进 changed，
        // 分流（APPENDING/复活）是 LedgerUpsertService 的职责
        for (String state : new String[]{"REGISTERED", "FTP_BLOCKED", "EMPTY_SOURCE", "UNPARSEABLE"}) {
            SyncJob job = job(1L, state);
            StudyScan scan = scanOf(facts("S1", fact("f2.dcm", 20L, T1)));
            DiscoveryDiff diff = diff(scan, ledger("S1", job),
                    artifacts(1L, artifact(1L, "f1.dcm", 10L, T1)));
            assertEquals(1, diff.getChangedStudies().size(), state);
        }
    }

    @Test
    void quarantinedAndCancelledWithNewFilesAreManuallyHeld() {
        for (String state : new String[]{"QUARANTINED", "CANCELLED"}) {
            SyncJob job = job(1L, state);
            StudyScan scan = scanOf(facts("S1", fact("f2.dcm", 20L, T1)));
            DiscoveryDiff diff = diff(scan, ledger("S1", job),
                    artifacts(1L, artifact(1L, "f1.dcm", 10L, T1)));
            assertEquals(0, diff.getChangedStudies().size(), state);
            assertEquals(1, diff.getManuallyHeldCount(), state);
        }
    }

    @Test
    void registrationFaceQuarantinedWithNewFilesEntersChanged() {
        // 2026-10-13 外审 F1：登记面隔离（Oracle 契约冲突等注册侧裁决）卡的是
        // 登记不是文件同步——文件本体已发布在库，新文件证据送 changed 交落账
        // 侧 CAS QUARANTINED→APPENDING（下载零容忍不容漏）
        SyncJob job = job(1L, "QUARANTINED");
        job.setMessage("Oracle 契约冲突，转人工裁决: GENERALIMAGE 已存在但不属于预期 Series");
        SyncArtifact known = artifact(1L, "f1.dcm", 10L, T1);
        StudyScan scan = scanOf(facts("S1",
                fact("f1.dcm", 10L, T1),
                fact("f2.dcm", 20L, T1)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, known));

        assertEquals(1, diff.getChangedStudies().size());
        assertEquals(1, diff.getChangedStudies().get("S1").size());
        assertEquals("f2.dcm", diff.getChangedStudies().get("S1").get(0).getRelativePath());
        assertEquals(0, diff.getManuallyHeldCount());
    }

    @Test
    void downloadFaceQuarantinedWithNewFilesStaysHeld() {
        // 下载面隔离（目录归属冲突/确定性解析非法/数据冲突等，文件本体未入库）
        // 与无指纹历史行：追加只会撞同一冲突，维持人工扣押
        for (String message : new String[]{
                "目录归属冲突：批内含 2 个 Study，转人工裁决",
                "确定性解析非法：SOP_EMPTY",
                "数据冲突连续3次，转人工裁决: xxx",
                null}) {
            SyncJob job = job(1L, "QUARANTINED");
            if (message != null) {
                job.setMessage(message);
            }
            SyncArtifact known = artifact(1L, "f1.dcm", 10L, T1);
            StudyScan scan = scanOf(facts("S1",
                    fact("f1.dcm", 10L, T1),
                    fact("f2.dcm", 20L, T1)));

            DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, known));

            assertEquals(0, diff.getChangedStudies().size(), String.valueOf(message));
            assertEquals(1, diff.getManuallyHeldCount(), String.valueOf(message));
        }
    }

    @Test
    void registrationFaceQuarantinedWithoutNewFilesStaysUnchanged() {
        // 无新文件=无复活证据：登记面隔离目录原样重见（全部路径已知）保持
        // unchanged——freshPaths 非空才放行，复活→注册再撞→回 QUAR 的循环
        // 天然有界（每波必须携新文件）
        SyncJob job = job(1L, "QUARANTINED");
        job.setMessage("uk 认领台账缺失（工件已 UK_CLAIMED 而认领行不在场），人工核对");
        SyncArtifact known = artifact(1L, "f1.dcm", 10L, T1);
        StudyScan scan = scanOf(facts("S1", fact("f1.dcm", 10L, T1)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, known));

        assertEquals(0, diff.getChangedStudies().size());
        assertEquals(Arrays.asList("S1"), diff.getUnchangedRoots());
        assertEquals(0, diff.getManuallyHeldCount());
    }

    @Test
    void jobWithoutArtifactRowsTreatsAllPathsAsNew() {
        // 台账行存在但文件事实缺失（崩溃半途）：全部按新证据补账，自愈
        SyncJob job = job(1L, "DISCOVERED");
        StudyScan scan = scanOf(facts("S1", fact("f1.dcm", 10L, T1)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job),
                Collections.<Long, List<SyncArtifact>>emptyMap());

        assertEquals(1, diff.getChangedStudies().size());
        assertEquals(1, diff.getChangedStudies().get("S1").size());
    }

    @Test
    void nullArtifactMtimeWithFactMtimeCountsAsReuse() {
        SyncJob job = job(1L, "OBSERVING");
        SyncArtifact artifact = artifact(1L, "f1.dcm", 10L, null);
        StudyScan scan = scanOf(facts("S1", fact("f1.dcm", 10L, T1)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job), artifacts(1L, artifact));

        assertEquals(1, diff.getPathReuseCount());
        assertEquals(0, diff.getChangedStudies().size());
    }

    @Test
    void registeredVanishedReappearedTriggersChangedWithoutFreshPaths() {
        // 审 F1：除名完成后医院只放回同名文件（无任何新路径）——FAILED/SOURCE_VANISHED
        // 重现本身就是复位证据（mtime/size 是否变化不影响判据：在源端=放回了），
        // diff 层送 changedStudies 交落账侧 CAS 转 APPENDING+ODKU 复位；原实现
        // 该形态落 unchangedRoots，回归文件持续漏同步（作业显示完成）
        for (StudyFileFact reappeared : new StudyFileFact[]{
                fact("2.dcm", 10L, T1), fact("2.dcm", 99L, T2)}) { // 同值/改值两形态
            SyncJob job = job(1L, "REGISTERED");
            SyncArtifact vanished = vanished(1L, "2.dcm", 10L, T1);
            SyncArtifact done = artifact(1L, "1.dcm", 10L, T1);
            StudyScan scan = scanOf(facts("S1", fact("1.dcm", 10L, T1), reappeared));

            DiscoveryDiff diff = diff(scan, ledger("S1", job),
                    artifacts(1L, done, vanished));

            assertEquals(1, diff.getChangedStudies().size(), "回归形态必须进 changed");
            assertEquals(1, diff.getChangedStudies().get("S1").size());
            assertEquals("2.dcm", diff.getChangedStudies().get("S1").get(0).getRelativePath());
            assertTrue(diff.getVanishedReappearedRoots().contains("S1"));
            assertEquals(0, diff.getUnchangedRoots().size());
        }
    }

    @Test
    void parseClassFailedReappearanceDoesNotTrigger() {
        // 对照：解析类 FAILED（error_class 非 SOURCE_VANISHED）同名回归不触发——
        // 坏文件重投是纯 FTP 浪费，处置走人工（§7.6）
        SyncJob job = job(1L, "REGISTERED");
        SyncArtifact parseFailed = vanished(1L, "2.dcm", 10L, T1);
        parseFailed.setErrorClass("PARSE_FAILED");
        StudyScan scan = scanOf(facts("S1", fact("1.dcm", 10L, T1), fact("2.dcm", 10L, T1)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job),
                artifacts(1L, artifact(1L, "1.dcm", 10L, T1), parseFailed));

        assertEquals(0, diff.getChangedStudies().size());
        assertEquals(Arrays.asList("S1"), diff.getUnchangedRoots());
        assertTrue(diff.getVanishedReappearedRoots().isEmpty());
    }

    @Test
    void nonRegisteredStatesDoNotTriggerReappearReset() {
        // 触发范围钉死 REGISTERED：在途可领取态的复位由下载轮 skipFailedArtifacts
        // 轮内承载（既有唯一可达窗口），PARSED/REGISTERING settle 到 REGISTERED
        // 后下轮触发；QUARANTINED 维持人工扣押（EMPTY_SOURCE+非空另有复活特判除外）
        for (String state : new String[]{"DISCOVERED", "OBSERVING", "READY", "TRANSFERRING",
                "STAGED", "PARSED", "REGISTERING", "APPENDING", "FTP_BLOCKED",
                "UNPARSEABLE", "QUARANTINED", "CANCELLED"}) {
            SyncJob job = job(1L, state);
            StudyScan scan = scanOf(facts("S1",
                    fact("1.dcm", 10L, T1), fact("2.dcm", 10L, T1)));
            DiscoveryDiff diff = diff(scan, ledger("S1", job),
                    artifacts(1L, artifact(1L, "1.dcm", 10L, T1),
                            vanished(1L, "2.dcm", 10L, T1)));
            assertEquals(0, diff.getVanishedReappearedRoots().size(), state);
        }
    }

    @Test
    void freshPathWithReappearedPayloadStaysFreshAppend() {
        // 并存形态：有新路径时载荷=fresh（追加语义），root 不进回归触发集——
        // 回归工件交下载轮 skipFailedArtifacts 复位（既有窗口），diff 触发器
        // 只补"无新路径"的死路
        SyncJob job = job(1L, "REGISTERED");
        StudyScan scan = scanOf(facts("S1",
                fact("1.dcm", 10L, T1), fact("2.dcm", 10L, T1), fact("3.dcm", 30L, T1)));

        DiscoveryDiff diff = diff(scan, ledger("S1", job),
                artifacts(1L, artifact(1L, "1.dcm", 10L, T1), vanished(1L, "2.dcm", 10L, T1)));

        assertEquals(1, diff.getChangedStudies().size());
        List<StudyFileFact> fresh = diff.getChangedStudies().get("S1");
        assertEquals(1, fresh.size());
        assertEquals("3.dcm", fresh.get(0).getRelativePath());
        assertTrue(diff.getVanishedReappearedRoots().isEmpty());
    }

    // ==================== 夹具 ====================

    /** 默认分类档（@Builder.Default：附件=jpg、忽略=空，与代码缺省一致） */
    private static HospitalProfile profile() {
        return HospitalProfile.builder().build();
    }

    /** diff 门面：恒带默认 Profile（分类判据策略感知，与产线调用同构） */
    private DiscoveryDiff diff(StudyScan scan, Map<String, SyncJob> ledgerByRoot,
                               Map<Long, List<SyncArtifact>> artifactsByJobId) {
        return service.diff(scan, ledgerByRoot, artifactsByJobId, profile());
    }

    private static StudyFileFact fact(String path, long size, Instant mtime) {
        return new StudyFileFact(path, mtime, size);
    }

    private static StudyScan scanOf(Map<String, List<StudyFileFact>> studies) {
        return new StudyScan("xxx12", "incoming", studies, 0);
    }

    private static Map<String, List<StudyFileFact>> facts(String root, StudyFileFact... facts) {
        Map<String, List<StudyFileFact>> studies = new LinkedHashMap<String, List<StudyFileFact>>();
        studies.put(root, Arrays.asList(facts));
        return studies;
    }

    private static SyncJob job(long id, String state) {
        SyncJob job = new SyncJob();
        job.setId(id);
        job.setHospitalCode("xxx12");
        job.setRemoteStudyRoot("S1");
        job.setState(state);
        return job;
    }

    private static Map<String, SyncJob> ledger(String root, SyncJob job) {
        Map<String, SyncJob> byRoot = new HashMap<String, SyncJob>();
        byRoot.put(root, job);
        return byRoot;
    }

    private static SyncArtifact artifact(long jobId, String path, Long size, Instant mtime) {
        SyncArtifact artifact = new SyncArtifact();
        artifact.setJobId(jobId);
        artifact.setRemotePath(path);
        artifact.setState("PENDING");
        artifact.setFileSize(size);
        artifact.setSourceMtime(mtime == null ? null
                : LocalDateTime.ofInstant(mtime, ZONE));
        return artifact;
    }

    /** 源删除名落款形态：FAILED/SOURCE_VANISHED（Reaper 防抖除名产物） */
    private static SyncArtifact vanished(long jobId, String path, Long size, Instant mtime) {
        SyncArtifact artifact = artifact(jobId, path, size, mtime);
        artifact.setState("FAILED");
        artifact.setErrorClass("SOURCE_VANISHED");
        return artifact;
    }

    private static Map<Long, List<SyncArtifact>> artifacts(long jobId, SyncArtifact... rows) {
        Map<Long, List<SyncArtifact>> byJob = new HashMap<Long, List<SyncArtifact>>();
        byJob.put(jobId, Arrays.asList(rows));
        return byJob;
    }
}
