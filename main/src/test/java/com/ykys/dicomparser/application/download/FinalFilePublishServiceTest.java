package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.Image360PublishService;
import com.ykys.dicomparser.application.support.FinalPathGuard;
import com.ykys.dicomparser.adapter.fs.FinalFileRepositoryImpl;
import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.FinalPathContentConflictException;
import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.FilePublicationPlan;
import com.ykys.dicomparser.domain.model.FilePublicationResult;
import com.ykys.dicomparser.domain.model.FinalFileDecision;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.ProcessingFailure;
import com.ykys.dicomparser.domain.model.PublishedFile;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.policy.FinalFileConflictPolicy;
import com.ykys.dicomparser.port.AtomicNoReplacePublisher;
import com.ykys.dicomparser.port.FinalFileRepository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 最终文件发布服务（代码设计 6.7.2 / 6.9）：计划过滤、复用复核、全序互斥后发布、
 *  无主最终路径残骸吸收（2026-09-24 换包批 B#3） */
class FinalFilePublishServiceTest {

    @TempDir
    Path tempDir;

    private RecordingRepository repository;
    private RecordingPublisher publisher;
    private Image360PublishService image360Service;
    private SyncArtifactRepository artifactRepository;
    private FinalFilePublishService service;
    /** inspect 走真实仓储+判定（真哈希重算），吸收门禁走 mock */
    private FinalFilePublishService realInspectService;
    private HospitalProfile profile;

    @BeforeEach
    void setUp() {
        repository = new RecordingRepository();
        publisher = new RecordingPublisher();
        image360Service = Mockito.mock(Image360PublishService.class);
        artifactRepository = Mockito.mock(SyncArtifactRepository.class);
        service = new FinalFilePublishService(repository, publisher,
                new FinalPathGuard(), new SyncRetryProperties(), image360Service,
                artifactRepository);
        realInspectService = new FinalFilePublishService(
                new FinalFileRepositoryImpl(new FinalFileConflictPolicy()), publisher,
                new FinalPathGuard(), new SyncRetryProperties(), image360Service,
                artifactRepository);
        profile = HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .finalRoot(tempDir.resolve("final").toString().replace('\\', '/')).build();
    }

    @Test
    void planSkipsFailuresAndInspectsOnlyPlannable() {
        StagedFileResult ok = staged("st/1.dcm", null, true);
        StagedFileResult failed = staged("st/2.dcm",
                new ProcessingFailure(ProcessingFailure.Kind.TRANSFER_FAILED, "下载失败"), true);
        FilePublicationPlan plan = service.plan(new StudyJobKey("dom", "st/a", 5L), profile,
                Arrays.asList(ok, failed));
        assertEquals(1, plan.getStagedFiles().size());
        assertEquals(1, plan.getDecisions().size());
        assertEquals(ok.getIntendedFinalPath(), plan.getDecisions().get(0).getFinalPath());
        assertEquals(1, repository.inspectCalls.size()); // 失败项不 inspect
    }

    @Test
    void plannableWithoutReadyOrFinalPathFailsFast() {
        StagedFileResult broken = staged("st/1.dcm", null, false);
        assertThrows(DataConflictException.class, () ->
                service.plan(new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(broken)));
    }

    @Test
    void publishCreatesNewFilesViaNoReplacePublisher() {
        StagedFileResult a = staged("st/1.dcm", null, true);
        StagedFileResult b = staged("st/2.dcm", null, true);
        FilePublicationPlan plan = service.plan(new StudyJobKey("dom", "st/a", 5L), profile,
                Arrays.asList(a, b));
        FilePublicationResult result = service.publish(plan);
        assertEquals(2, result.byFinalPath().size());
        assertEquals(2, publisher.created.size());
        assertTrue(publisher.created.contains(a.getIntendedFinalPath()));
        assertTrue(publisher.created.contains(b.getIntendedFinalPath()));
    }

    @Test
    void publishReuseRefreshesClaimTimestamp() throws Exception {
        // 真目标同哈希复用：不创建新文件，发布期重算哈希一致后刷新 mtime=
        // 复用即认领（吸收门禁据此识别"疑在途产物"，20260924 外审问题2）
        Path target = tempDir.resolve("final").resolve("st/1.dcm");
        Files.createDirectories(target.getParent());
        byte[] content = "same-bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(target, content);
        ageThreeDays(target); // 旧链残骸形态：超龄、无成功行
        long before = Files.getLastModifiedTime(target).toMillis();
        StagedFileResult a = stagedWithSha("st/1.dcm", IntegrityDigest.sha256(content));

        FilePublicationPlan plan = realInspectService.plan(
                new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(a));
        assertEquals(FinalFileDecision.Type.REUSE_IDENTICAL, plan.getDecisions().get(0).getType());
        FilePublicationResult result = realInspectService.publish(plan);

        assertEquals(1, result.byFinalPath().size());
        assertEquals(0, publisher.created.size()); // 复用不触发创建
        assertFalse(result.byFinalPath().get(target).isCreatedThisAttempt());
        assertEquals(IntegrityDigest.sha256(content), result.byFinalPath().get(target).getSha256());
        assertTrue(Files.getLastModifiedTime(target).toMillis() > before,
                "复用即认领：mtime 应刷新到当下");
        assertArrayEquals(content, Files.readAllBytes(target), "复用不改内容");
    }

    @Test
    void replacedBetweenPlanAndPublishFailsLoud() throws Exception {
        // 计划与发布之间目标被并发替换：发布期哈希复核不等即类型化冲突响亮
        // 失败，绝不把成功行记到已被替换的内容上（文件保持替换后现状）
        Path target = tempDir.resolve("final").resolve("st/1.dcm");
        Files.createDirectories(target.getParent());
        byte[] planned = "planned-content".getBytes(StandardCharsets.UTF_8);
        Files.write(target, planned);
        StagedFileResult a = stagedWithSha("st/1.dcm", IntegrityDigest.sha256(planned));
        FilePublicationPlan plan = realInspectService.plan(
                new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(a));
        assertEquals(FinalFileDecision.Type.REUSE_IDENTICAL, plan.getDecisions().get(0).getType());

        byte[] replaced = "replaced-by-other".getBytes(StandardCharsets.UTF_8);
        Files.write(target, replaced); // 计划后发布前被并发替换

        assertThrows(FinalPathContentConflictException.class,
                () -> realInspectService.publish(plan));
        assertEquals(0, publisher.created.size());
        assertArrayEquals(replaced, Files.readAllBytes(target), "被替换内容原样保留");
    }

    @Test
    void agedReuseSurvivesConcurrentAbsorbReplan() throws Exception {
        // 双任务竞态（20260924 外审问题2 复现面）：A 同哈希复用超龄旧文件后
        // （成功行未提交、无数据库事实可证），B 同路径异内容规划撞内容冲突
        // ——吸收三证据中 mtime 龄门槛被 A 复用时刷新的认领时间戳拦下，
        // 文件按真冲突保留、B 终止，A 复用的字节完好
        Path target = tempDir.resolve("final").resolve("st/1.dcm");
        Files.createDirectories(target.getParent());
        byte[] reused = "job-a-product".getBytes(StandardCharsets.UTF_8);
        Files.write(target, reused);
        ageThreeDays(target); // 旧链残骸形态：超龄、无成功行
        when(image360Service.hasSuccessRowUnderPath(any(), any())).thenReturn(false);

        // 作业 A：同哈希复用并发布（此刻成功行尚未提交）
        StagedFileResult a = stagedWithSha("st/1.dcm", IntegrityDigest.sha256(reused));
        realInspectService.publish(realInspectService.plan(
                new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(a)));

        // 作业 B：同路径异内容规划——认领时间戳新鲜，吸收门禁保留文件
        byte[] other = "job-b-different".getBytes(StandardCharsets.UTF_8);
        StagedFileResult b = stagedWithSha("st/1.dcm", IntegrityDigest.sha256(other));
        assertThrows(FinalPathContentConflictException.class, () -> realInspectService.plan(
                new StudyJobKey("dom", "st/b", 6L), profile, Arrays.asList(b)));

        assertArrayEquals(reused, Files.readAllBytes(target),
                "A 复用中的文件不被并发吸收误删，字节保持");
    }

    @Test
    void unreadableReuseTargetIsDataConflict() {
        StagedFileResult a = staged("st/1.dcm", null, true);
        Path target = a.getIntendedFinalPath();
        repository.reuseFor(target);
        repository.unreadable.add(target);
        FilePublicationPlan plan = service.plan(new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(a));
        assertThrows(DataConflictException.class, () -> service.publish(plan));
    }

    @Test
    void inspectConflictFailsPlanningNotPublish() {
        StagedFileResult a = staged("st/1.dcm", null, true);
        repository.conflictFor(a.getIntendedFinalPath());
        assertThrows(DataConflictException.class, () ->
                service.plan(new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(a)));
        assertEquals(0, publisher.created.size());
    }

    // ==================== 无主残骸吸收（2026-09-24 换包批 B#3） ====================

    @Test
    void agedParkedAttachmentIsNeverAbsorbedEvenWhenIncomingCopyHasSeries() throws Exception {
        Path target = tempDir.resolve("final/st/report.jpg");
        Files.createDirectories(target.getParent());
        byte[] original = "parked-original".getBytes(StandardCharsets.UTF_8);
        Files.write(target, original);
        ageThreeDays(target);
        for (ParsedSeriesMetadata series : Arrays.asList(null, new ParsedSeriesMetadata("1.9.1", "FTP"))) {
            StagedFileResult copy = new StagedFileResult(
                    new RemoteFileSnapshot(new RemoteFileKey("FTP", "st/report.jpg"),
                            new TreeSet<String>(), "/st", 5L, null, null, false),
                    FileCategory.IMAGE_ATTACHMENT, true, true, tempDir.resolve("ready"), target,
                    5L, IntegrityDigest.sha256("other-source".getBytes(StandardCharsets.UTF_8)),
                    null, null, null, series);
            assertThrows(FinalPathContentConflictException.class, () -> realInspectService.plan(
                    new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(copy)));
            assertArrayEquals(original, Files.readAllBytes(target));
        }
        verify(image360Service, never()).hasSuccessRowUnderPath(any(), any());
    }

    @Test
    void agedParkedDicomMustNotBeDeletedAsUnclaimedResidue() throws Exception {
        // 外审 R7：停放的 DICOM（归属改写已发布镜像、注册暂缓）没有 image360
        // 成功行是设计内形态——超龄+无成功行的「无主残骸」判据会把它删掉，
        // 而停放落款（final_path）还在、下载轮跳过逻辑据此判「已落盘」，
        // 删除＝静默永久丢失。吸收删除前必查停放落款认领。
        Path target = tempDir.resolve("final/st/parked.dcm");
        Files.createDirectories(target.getParent());
        byte[] original = "parked-original".getBytes(StandardCharsets.UTF_8);
        Files.write(target, original);
        ageThreeDays(target);
        when(artifactRepository.existsFinalPathClaim(Mockito.anyString())).thenReturn(true);
        for (ParsedSeriesMetadata series : Arrays.asList(null, new ParsedSeriesMetadata("1.9.1", "FTP"))) {
            StagedFileResult copy = new StagedFileResult(
                    new RemoteFileSnapshot(new RemoteFileKey("FTP", "st/parked.dcm"),
                            new TreeSet<String>(), "/st", 5L, null, null, false),
                    FileCategory.STANDARD_DICOM, true, true, tempDir.resolve("ready"), target,
                    5L, IntegrityDigest.sha256("other-source".getBytes(StandardCharsets.UTF_8)),
                    null, null, null, series);
            assertThrows(FinalPathContentConflictException.class, () -> realInspectService.plan(
                    new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(copy)),
                    "有停放落款认领的冲突文件按真冲突抛出，不得吸收删除");
            assertArrayEquals(original, Files.readAllBytes(target), "停放文件字节原样保留");
        }
        // 停放落款认领在 image360 反查之前：认领命中即无需查成功行
        verify(image360Service, never()).hasSuccessRowUnderPath(any(), any());
    }

    @Test
    void identicalParkedAttachmentStillReusesOriginal() throws Exception {
        Path target = tempDir.resolve("final/st/report.jpg");
        Files.createDirectories(target.getParent());
        byte[] original = "parked-original".getBytes(StandardCharsets.UTF_8);
        Files.write(target, original);
        ageThreeDays(target);
        StagedFileResult copy = new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("FTP", "st/report.jpg"),
                        new TreeSet<String>(), "/st", (long) original.length, null, null, false),
                FileCategory.IMAGE_ATTACHMENT, true, true, tempDir.resolve("ready"), target,
                (long) original.length, IntegrityDigest.sha256(original), null, null, null, null);
        FilePublicationPlan plan = realInspectService.plan(new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(copy));
        assertEquals(FinalFileDecision.Type.REUSE_IDENTICAL, plan.getDecisions().get(0).getType());
        realInspectService.publish(plan);
        assertArrayEquals(original, Files.readAllBytes(target));
        assertTrue(publisher.created.isEmpty());
    }

    @Test
    void planAbsorbsUnclaimedResidueAndReplans() throws Exception {
        // 陈旧非空残骸（哈希确证不同）+ image360 无成功行=无主，删除后重规划
        // 按 CREATE_NEW 重建
        StagedFileResult a = staged("st/1.dcm", null, true);
        Path target = a.getIntendedFinalPath();
        Files.createDirectories(target.getParent());
        Files.write(target, "legacy-bytes".getBytes(StandardCharsets.UTF_8));
        ageThreeDays(target);
        when(image360Service.hasSuccessRowUnderPath(a, profile)).thenReturn(false);

        FilePublicationPlan plan = realInspectService.plan(
                new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(a));

        assertFalse(Files.exists(target), "无主陈旧残骸应被吸收删除");
        assertEquals(1, plan.getDecisions().size());
        assertTrue(plan.getDecisions().get(0).isCreateNew(), "重规划按创建重建");
    }

    @Test
    void planKeepsClaimedResidueAsConflict() throws Exception {
        // 陈旧残骸但同路径有 image360 成功行认领=真冲突：残骸绝不删除，冲突
        // 原样抛出（进冲突计数/QUAR，语义与吸收批之前一致）
        StagedFileResult a = staged("st/1.dcm", null, true);
        Path target = a.getIntendedFinalPath();
        Files.createDirectories(target.getParent());
        byte[] residue = "legacy-bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(target, residue);
        ageThreeDays(target);
        when(image360Service.hasSuccessRowUnderPath(a, profile)).thenReturn(true);

        assertThrows(DataConflictException.class, () -> realInspectService.plan(
                new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(a)));
        assertArrayEquals(residue, Files.readAllBytes(target), "有主残骸字节完全不变");
    }

    @Test
    void freshInFlightConflictFileIsNeverAbsorbed() throws Exception {
        // 新鲜冲突文件=疑并发在途产物（他任务刚发布、成功行未提交）：即便
        // image360 此刻查不到成功行也绝不删除——吸收只认陈旧残骸，时序零
        // 假设（20260924 外审 R5）；文件保留、重规划按真冲突抛出
        StagedFileResult a = staged("st/1.dcm", null, true);
        Path target = a.getIntendedFinalPath();
        Files.createDirectories(target.getParent());
        byte[] inFlight = "concurrent-product".getBytes(StandardCharsets.UTF_8);
        Files.write(target, inFlight); // 刚写入=mtime 新鲜
        when(image360Service.hasSuccessRowUnderPath(a, profile)).thenReturn(false);

        assertThrows(DataConflictException.class, () -> realInspectService.plan(
                new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(a)));
        assertArrayEquals(inFlight, Files.readAllBytes(target), "新鲜在途产物字节完全不变");
        verify(image360Service, never()).hasSuccessRowUnderPath(any(), any());
    }

    @Test
    void identicalContentReusesWithoutAbsorbQuery() throws Exception {
        // 同内容目标：首次规划即 REUSE，吸收门禁全程不触发
        Path target = tempDir.resolve("final").resolve("st/1.dcm");
        Files.createDirectories(target.getParent());
        byte[] content = "same-bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(target, content);
        StagedFileResult a = stagedWithSha("st/1.dcm", IntegrityDigest.sha256(content));

        FilePublicationPlan plan = realInspectService.plan(
                new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(a));

        assertEquals(FinalFileDecision.Type.REUSE_IDENTICAL, plan.getDecisions().get(0).getType());
        verify(image360Service, never()).hasSuccessRowUnderPath(any(), any());
    }

    @Test
    void emptyResidueHandledByEmptyFingerprintNotAbsorb() throws Exception {
        // 0 字节残骸走 d1f4cd2 空指纹放行通道（计划期不删，发布器复核后重建），
        // 不进 B#3 吸收门禁
        Path target = tempDir.resolve("final").resolve("st/1.dcm");
        Files.createDirectories(target.getParent());
        Files.write(target, new byte[0]);
        StagedFileResult a = stagedWithSha("st/1.dcm", IntegrityDigest.sha256(
                "real-payload".getBytes(StandardCharsets.UTF_8)));

        FilePublicationPlan plan = realInspectService.plan(
                new StudyJobKey("dom", "st/a", 5L), profile, Arrays.asList(a));

        assertTrue(plan.getDecisions().get(0).isCreateNew(), "空残骸视同路径空闲");
        assertEquals(0, Files.size(target), "计划期不删空目录项，留给发布器");
        verify(image360Service, never()).hasSuccessRowUnderPath(any(), any());
    }

    // ==================== 夹具 ====================

    /** 把残骸 mtime 回拨 3 天：吸收门禁只认陈旧文件（新鲜=疑在途产物保留） */
    private static void ageThreeDays(Path target) throws java.io.IOException {
        Files.setAttribute(target, "lastModifiedTime", java.nio.file.attribute.FileTime
                .fromMillis(System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000));
    }

    private StagedFileResult staged(String relative, ProcessingFailure failure, boolean hasReady) {
        ParsedSeriesMetadata series = new ParsedSeriesMetadata("1.9.1", "FTP");
        return new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("FTP", relative),
                        new TreeSet<String>(Arrays.asList("1.9.1")), "/st", 5L, null, null, false),
                FileCategory.STANDARD_DICOM, true, true,
                hasReady ? tempDir.resolve("ready") : null,
                tempDir.resolve("final").resolve(relative.replace('\\', '/')),
                5L, "abc", null, null, failure, failure == null ? series : null);
    }

    /** 真实哈希变体：暂存 SHA 由调用方给定（真 inspect 用例） */
    private StagedFileResult stagedWithSha(String relative, String sha) {
        ParsedSeriesMetadata series = new ParsedSeriesMetadata("1.9.1", "FTP");
        return new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("FTP", relative),
                        new TreeSet<String>(Arrays.asList("1.9.1")), "/st", 5L, null, null, false),
                FileCategory.STANDARD_DICOM, true, true,
                tempDir.resolve("ready"),
                tempDir.resolve("final").resolve(relative.replace('\\', '/')),
                5L, sha, null, null, null, series);
    }

    /** inspect/isReadable 假实现：可编程复用/冲突/不可读 */
    private final class RecordingRepository implements FinalFileRepository {
        final List<String> inspectCalls = new ArrayList<>();
        final List<Path> reuseTargets = new ArrayList<>();
        final List<Path> conflictTargets = new ArrayList<>();
        final List<Path> unreadable = new ArrayList<>();

        void reuseFor(Path target) {
            reuseTargets.add(target);
        }

        void conflictFor(Path target) {
            conflictTargets.add(target);
        }

        public FinalFileDecision inspect(Path readyFile, String stagedSha256, Path finalPath) {
            inspectCalls.add(finalPath.toString());
            if (conflictTargets.contains(finalPath)) {
                // 与生产同型：内容确证不同抛类型化子类（计划期吸收入口）
                throw new FinalPathContentConflictException("目标已存在且哈希不同: " + finalPath);
            }
            if (reuseTargets.contains(finalPath)) {
                return new FinalFileDecision(FinalFileDecision.Type.REUSE_IDENTICAL,
                        finalPath, stagedSha256, "dead");
            }
            return new FinalFileDecision(FinalFileDecision.Type.CREATE_NEW,
                    finalPath, stagedSha256, null);
        }

        public boolean isReadableRegularFile(Path finalPath) {
            return !unreadable.contains(finalPath);
        }
    }

    /** 发布假实现：仅记录 CREATE_NEW 目标 */
    private static final class RecordingPublisher implements AtomicNoReplacePublisher {
        final List<Path> created = new ArrayList<>();

        public com.ykys.dicomparser.port.NoReplaceCapability probe(
                java.nio.file.FileStore fileStore) {
            throw new UnsupportedOperationException();
        }

        public PublishedFile publishCreateNew(Path readyFile, String stagedSha256, Path finalPath) {
            created.add(finalPath);
            return new PublishedFile(finalPath, stagedSha256, true);
        }
    }
}
