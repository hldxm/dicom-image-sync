package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.adapter.dicom.DefaultDicomProcessor;
import com.ykys.dicomparser.application.support.FtpEndpointResolver;
import com.ykys.dicomparser.common.DicomValidationException;
import com.ykys.dicomparser.common.TransferVerificationException;
import com.ykys.dicomparser.config.FTPConfig;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.DicomProcessingOutput;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.domain.model.ProcessingFailure;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.model.TaskStagingArea;
import com.ykys.dicomparser.domain.model.TransferReceipt;
import com.ykys.dicomparser.domain.policy.DicomValidationPolicy;
import com.ykys.dicomparser.domain.policy.FileTypePolicy;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.hospital.HospitalAdapterRegistry;
import com.ykys.dicomparser.port.DicomProcessor;
import com.ykys.dicomparser.port.RemoteFileRepository;
import com.ykys.dicomparser.port.StagingFileRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 暂存批处理（代码设计 6.7/6.8）：分类/下载/解析/门禁/归属/最终路径推导全分支 */
class FileProcessingServiceTest {

    @TempDir
    Path tempDir;

    private FakeRemoteRepository remote;
    private FakeDicomProcessor processor;
    private FakeStagingRepository staging;
    private FakeSeriesRepository seriesRepository;
    private FileProcessingService service;
    private PathSafetyPolicy pathSafety;
    private HospitalProfile profile;

    @BeforeEach
    void setUp() {
        remote = new FakeRemoteRepository();
        processor = new FakeDicomProcessor();
        staging = new FakeStagingRepository();
        seriesRepository = new FakeSeriesRepository();
        pathSafety = new PathSafetyPolicy();
        profile = HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .finalRoot(tempDir.resolve("final").toString().replace('\\', '/'))
                .storageId(141)
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .build();
        service = new FileProcessingService(remote, staging, processor,
                new FileTypePolicy(), new DicomValidationPolicy(),
                new HospitalAdapterRegistry(pathSafety,
                        new com.ykys.dicomparser.hospital.Xxx2HospitalAdapter(pathSafety),
                        new com.ykys.dicomparser.hospital.Xxx11HospitalAdapter(pathSafety)),
                resolver("FTP", "/"),
                seriesRepository,
                new com.ykys.dicomparser.application.support.SyncMetrics());
    }

    @Test
    void verifiedSourceReplicaStagesLocallyWithoutOpeningFtpSession() throws Exception {
        HospitalProfile multi = profile.toBuilder().additionalSources(Collections.singletonList(
                HospitalProfile.DiscoverySettings.builder().sourceId("archive").ftpCode("ARCHIVE").build())).build();
        MultiSourceIdentityService identities = org.mockito.Mockito.mock(MultiSourceIdentityService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "multiSourceIdentity", identities);
        org.mockito.Mockito.when(identities.lineageActive(multi)).thenReturn(true);
        Path local = Files.write(tempDir.resolve("canonical.dcm"), "verified".getBytes(StandardCharsets.UTF_8));
        org.mockito.Mockito.when(identities.reusableReplicas(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq(multi), org.mockito.ArgumentMatchers.any()))
                .thenReturn(Collections.singletonMap("st/2026/1.dcm", local));
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        List<StagedFileResult> result = service.processAll(job(), area(), snapshot("st/2026/1.dcm"), multi, "cached");
        assertEquals(0, remote.sessionOpens);
        assertEquals(1, result.size());
        assertNull(result.get(0).getFailure());
        assertEquals("verified", new String(Files.readAllBytes(local), StandardCharsets.UTF_8));
    }

    @Test
    void singleSourceImage360ReplicaStagesLocallyWithoutOpeningFtpSession() throws Exception {
        MultiSourceIdentityService identities = org.mockito.Mockito.mock(MultiSourceIdentityService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "multiSourceIdentity", identities);
        org.mockito.Mockito.when(identities.lineageActive(profile)).thenReturn(false);
        Path local = Files.write(tempDir.resolve("historical.dcm"), "verified".getBytes(StandardCharsets.UTF_8));
        org.mockito.Mockito.when(identities.verifiedImage360Replicas(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(profile),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(Collections.singletonMap("st/2026/1.dcm", local));
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);

        List<StagedFileResult> result = service.processAll(
                job(), area(), snapshot("st/2026/1.dcm"), profile, "single-source-cache");

        assertEquals(0, remote.sessionOpens);
        assertEquals(1, result.size());
        assertNull(result.get(0).getFailure());
        org.mockito.Mockito.verify(identities).verifiedImage360Replicas(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(profile),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void standardDicomHappyPathProducesStagedResultWithRenamedFinal() {
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-1");
        assertEquals(1, staged.size());
        assertEquals(1, remote.sessionOpens, "一批一会话（F-06）");
        StagedFileResult result = staged.get(0);
        assertEquals(FileCategory.STANDARD_DICOM, result.getCategory());
        assertTrue(result.isTransferSucceeded());
        assertTrue(result.isParseSucceeded());
        assertNull(result.getFailure());
        assertEquals("1.9.2026.9.1.1.1.1.1", result.getAttributedSeries().getSeriesInstanceUid());
        assertNotNull(result.getStagedSha256());
        // 最终路径 = finalRoot + SERIESPATH + 改名文件（.dcm 原名保持）
        String expected = profile.getFinalRoot() + "/st/2026/1.dcm";
        assertEquals(Paths.get(expected).normalize().toString().replace('\\', '/'),
                result.getIntendedFinalPath().normalize().toString().replace('\\', '/'));
    }

    @Test
    void digitSuffixAndCompressedNamesFollowRenameChain() {
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.2", true);
        BatchSnapshot snapshot = snapshot("st/2026/12345.1", "st/2026/2.dic.pk");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-2");
        assertEquals(2, staged.size());
        Optional<StagedFileResult> digit = staged.stream()
                .filter(s -> s.getCategory() == FileCategory.DIGIT_SUFFIX_DICOM).findFirst();
        assertTrue(digit.isPresent());
        assertTrue(digit.get().getIntendedFinalPath().toString().endsWith("12345.1.dcm"));
        Optional<StagedFileResult> compressed = staged.stream()
                .filter(s -> s.getCategory() == FileCategory.COMPRESSED_DICOM).findFirst();
        assertTrue(compressed.isPresent());
        String name = compressed.get().getIntendedFinalPath().getFileName().toString();
        assertTrue(name.equals("2.dcm") || name.equals("2.dic.dcm"), name);
    }

    @Test
    void attachmentWithoutDicomInDirectoryIsAttributionConflict() {
        remote.downloadsSucceed = true;
        BatchSnapshot snapshot = snapshot("st/2026/x.jpg");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-3");
        assertEquals(1, staged.size());
        StagedFileResult result = staged.get(0);
        assertEquals(FileCategory.IMAGE_ATTACHMENT, result.getCategory());
        assertTrue(result.isParseSucceeded()); // 附件无可解析内容，按成功口径
        // v6 归属=同目录已解析 DICOM（6.3）：无 DICOM 的纯附件目录不得猜测归属
        assertEquals(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT,
                result.getFailure().getKind());
        assertNull(result.getAttributedSeries());
        assertEquals(processor.calls.size(), 0); // 附件不进入解析
    }

    @Test
    void attachmentHoldViewClearsConflictAndDerivesFinalPathWithoutSeries() {
        // 2026-09-30 全文件口径批：纯附件批的归属冲突行改停放视图——清失败、
        // 补最终路径（无归属 Series，路径只经适配器拼接，6.6 冻结契约）、
        // 成品与摘要原样保留
        remote.downloadsSucceed = true;
        BatchSnapshot snapshot = snapshot("st/2026/x.jpg");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-h1");
        List<StagedFileResult> held = service.toAttachmentHoldView(
                job(), profile, staged, "dl-h1");
        assertEquals(1, held.size());
        StagedFileResult view = held.get(0);
        assertNull(view.getFailure());
        assertNull(view.getAttributedSeries());
        assertEquals(staged.get(0).getReadyPath(), view.getReadyPath());
        assertEquals(staged.get(0).getStagedSha256(), view.getStagedSha256());
        // 最终路径 = finalRoot + SERIESPATH + 附件原名（附件不改名）
        String expected = profile.getFinalRoot() + "/st/2026/x.jpg";
        assertEquals(Paths.get(expected).normalize().toString().replace('\\', '/'),
                view.getIntendedFinalPath().normalize().toString().replace('\\', '/'));
    }

    @Test
    void attachmentHoldViewRejectsNonAttachmentOrMissingReadyRows() {
        // 防御：DICOM 分类混入（可能真损坏）或暂存成品缺失——整批放弃返回
        // 空表，调用方退回原退避口径，不越权洗非附件失败
        RemoteFileSnapshot jpg = new RemoteFileSnapshot(
                new RemoteFileKey("FTP", "st/2026/x.jpg"), new java.util.TreeSet<>(),
                "/st/2026", 100L, null, null, false);
        ProcessingFailure conflict = new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）");
        StagedFileResult jpgRow = new StagedFileResult(jpg, FileCategory.IMAGE_ATTACHMENT,
                true, true, Paths.get("staging/x.ready"), null, 100L, "sha",
                null, null, conflict, null);
        assertEquals(1, service.toAttachmentHoldView(
                job(), profile, Collections.singletonList(jpgRow), "dl-h2").size());
        StagedFileResult dcmRow = new StagedFileResult(jpg, FileCategory.STANDARD_DICOM,
                true, true, Paths.get("staging/x.ready"), null, 100L, "sha",
                null, null, conflict, null);
        assertTrue(service.toAttachmentHoldView(
                job(), profile, Arrays.asList(jpgRow, dcmRow), "dl-h3").isEmpty());
        StagedFileResult noReady = new StagedFileResult(jpg, FileCategory.IMAGE_ATTACHMENT,
                true, true, null, null, 100L, "sha",
                null, null, conflict, null);
        assertTrue(service.toAttachmentHoldView(
                job(), profile, Collections.singletonList(noReady), "dl-h4").isEmpty());
    }

    @Test
    void attributionConflictRewriteParksDicomBytesWithMirroredFinalPath() {
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("9.9.9", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        BatchSnapshot snapshot = snapshot("st/2026/foreign.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-a1");
        assertEquals(1, staged.size());
        assertEquals(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT,
                staged.get(0).getFailure().getKind());
        assertNotNull(staged.get(0).getReadyPath(), "归属冲突行成品在位（字节已到手）");

        FileProcessingService.AttributionHoldRewrite rewrite = service.rewriteAttributionConflictsToHold(
                job(), profile, staged, "dl-a1");
        assertEquals(0, rewrite.getRemaining().size());
        assertEquals(1, rewrite.getHeld().size());
        StagedFileResult held = rewrite.getHeld().get(0);
        assertNull(held.getFailure());
        assertNull(held.getAttributedSeries());
        assertNull(held.getStudyTags());
        assertEquals(staged.get(0).getReadyPath(), held.getReadyPath());
        assertEquals(staged.get(0).getStagedSha256(), held.getStagedSha256());
        String expected = profile.getFinalRoot() + "/st/2026/foreign.dcm";
        assertEquals(Paths.get(expected).normalize().toString().replace('\\', '/'),
                held.getIntendedFinalPath().normalize().toString().replace('\\', '/'));
    }

    @Test
    void attributionConflictRewriteKeepsNonAttributionFailuresUntouched() {
        // 防御：真损坏（PARSE_FAILED）/UID 缺失（BLANK_SOP_UID）/传输失败/
        // 成品缺失的归属冲突不越权停放——remaining 原序保留原失败行
        RemoteFileSnapshot dcm = new RemoteFileSnapshot(
                new RemoteFileKey("FTP", "st/2026/a.dcm"), new java.util.TreeSet<>(),
                "/st/2026", 100L, null, null, false);
        ProcessingFailure conflict = new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "Study 不一致");
        StagedFileResult holdable = new StagedFileResult(dcm, FileCategory.STANDARD_DICOM,
                true, true, Paths.get("staging/a.ready"), null, 100L, "sha",
                null, null, conflict, null);
        StagedFileResult parseFailed = new StagedFileResult(dcm, FileCategory.STANDARD_DICOM,
                true, false, Paths.get("staging/b.ready"), null, 100L, "sha",
                null, null, new ProcessingFailure(ProcessingFailure.Kind.PARSE_FAILED, "坏"), null);
        StagedFileResult blankSop = new StagedFileResult(dcm, FileCategory.STANDARD_DICOM,
                true, true, Paths.get("staging/c.ready"), null, 100L, "sha",
                null, null, new ProcessingFailure(ProcessingFailure.Kind.BLANK_SOP_UID, "-22"), null);
        StagedFileResult transferFailed = new StagedFileResult(dcm, FileCategory.STANDARD_DICOM,
                false, false, null, null, 0L, null,
                null, null, new ProcessingFailure(ProcessingFailure.Kind.TRANSFER_FAILED, "断"), null);
        StagedFileResult noReadyConflict = new StagedFileResult(dcm, FileCategory.STANDARD_DICOM,
                true, true, null, null, 100L, "sha",
                null, null, conflict, null);

        FileProcessingService.AttributionHoldRewrite rewrite = service.rewriteAttributionConflictsToHold(
                job(), profile,
                Arrays.asList(parseFailed, holdable, blankSop, transferFailed, noReadyConflict),
                "dl-a2");

        assertEquals(1, rewrite.getHeld().size());
        assertEquals(holdable.getSource().getKey(), rewrite.getHeld().get(0).getSource().getKey());
        assertEquals(4, rewrite.getRemaining().size());
        assertEquals(Arrays.asList(parseFailed, blankSop, transferFailed, noReadyConflict),
                rewrite.getRemaining(), "非归属失败行原序原样保留（不越权洗失败）");
    }

    @Test
    void ignoredExtensionIsSkippedEntirely() {
        profile = HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .finalRoot(profile.getFinalRoot())
                .ignoredExtensions(Arrays.asList("tmp"))
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .build();
        BatchSnapshot snapshot = snapshot("st/2026/a.tmp");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-4");
        assertEquals(0, staged.size());
        assertEquals(0, remote.downloadCalls.size());
    }

    @Test
    void transferFailureIsRecordedAsTransferKind() {
        remote.downloadsSucceed = false;
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-5");
        StagedFileResult result = staged.get(0);
        assertEquals(ProcessingFailure.Kind.TRANSFER_FAILED, result.getFailure().getKind());
        assertFalse(result.isTransferSucceeded());
        assertNull(result.getStagedSha256());
    }

    @Test
    void parseFailureIsRecordedAsParseKindWithoutAttribution() {
        remote.downloadsSucceed = true;
        processor.output = new DicomProcessingOutput(false, "坏文件", null, null, false,
                Collections.<String>emptyList(), null, null);
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-6");
        StagedFileResult result = staged.get(0);
        assertEquals(ProcessingFailure.Kind.PARSE_FAILED, result.getFailure().getKind());
        // v6 无 DWD 候选兜底：解析失败即无归属（失败边界行身份不完整时编排不落库）
        assertNull(result.getAttributedSeries());
    }

    @Test
    void blankSopUidIsMarkedAs22Candidate() {
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", null, true);
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-7");
        assertEquals(ProcessingFailure.Kind.BLANK_SOP_UID, staged.get(0).getFailure().getKind());
        assertNull(staged.get(0).getAttributedSeries());
    }

    @Test
    void fileSeriesUidIsAttributedDirectly() {
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("1.2.3", "9.9.2026.9.1.1.1.1.1", "1.2.840.9", true);
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-8");
        // v6 归属=文件内实际 Series UID（6.3），无候选集限制
        assertNull(staged.get(0).getFailure());
        assertEquals("9.9.2026.9.1.1.1.1.1", staged.get(0).getAttributedSeries().getSeriesInstanceUid());
    }

    @Test
    void studyDriftReachesPublishableOutputWhenPatientAndAccessionMatch() {
        StagedFileResult result = processDriftingFile(true, "P-1", "ACC-1", "1.2.840.9");
        assertNull(result.getFailure());
        assertEquals("9.8.7", result.getDicom().getStudyInstanceUid());
        assertNotNull(result.getIntendedFinalPath());
        assertNotNull(result.getStudyTags());
        assertNotNull(result.getAttributedSeries());
    }

    @Test
    void driftGateStillRejectsUnknownIdentityAndMissingSop() {
        assertEquals(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT,
                processDriftingFile(false, "P-1", "ACC-1", "1.2.840.9").getFailure().getKind());
        assertEquals(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT,
                processDriftingFile(true, "P-2", "ACC-1", "1.2.840.9").getFailure().getKind());
        assertEquals(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT,
                processDriftingFile(true, "P-1", null, "1.2.840.9").getFailure().getKind());
        assertEquals(ProcessingFailure.Kind.BLANK_SOP_UID,
                processDriftingFile(true, "P-1", "ACC-1", null).getFailure().getKind());
    }

    private StagedFileResult processDriftingFile(boolean enabled, String patient, String accession, String sop) {
        remote.downloadsSucceed = true;
        DicomProcessingOutput parsed = dicomOutput("9.8.7", "1.9.2026.9.1.1.1.1.1", sop, true);
        processor.output = new DicomProcessingOutput(true, null, parsed.getMetadata(), null, true,
                Collections.emptyList(), new com.ykys.dicomparser.domain.model.ParsedStudyMetadata(
                patient, null, null, null, null, new java.util.Date(7L * 86400000), null,
                accession, null, null, null), parsed.getSeriesTags());
        SyncJob bound = job(); bound.setPatientId("P-1"); bound.setAccessionNumber("ACC-1");
        bound.setStudyDate(new java.util.Date(0));
        return service.processAll(bound, area(), snapshot("st/2026/1.dcm"),
                profile.toBuilder().allowDirectoryStudyUidDrift(enabled).build(), "drift-review").get(0);
    }

    @Test
    void deterministicHardFailureIsCarriedAsKind() {
        remote.downloadsSucceed = true;
        processor.hardFailure = new DicomValidationException("复读失败");
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-9");
        assertEquals(ProcessingFailure.Kind.DETERMINISTIC_INVALID,
                staged.get(0).getFailure().getKind());
    }

    @Test
    void failedFileSortedFirstGetsAttributionFromFinalIndex() {
        // 失败行归属顺序无关（2026-09-11 灰度审查 P3）：坏文件按路径序排前，
        // 当场拍确定性候选快照时归属索引还空（无归属）；好文件在后才
        // 登记——阶段 3 以批终索引复判，失败行是否可落库不再随文件名排序漂移
        remote.downloadsSucceed = true;
        remote.failDownloads.add("st/2026/0-bad.dcm");
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        BatchSnapshot snapshot = snapshot("st/2026/0-bad.dcm", "st/2026/1.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-11");
        assertEquals(2, staged.size());
        StagedFileResult bad = staged.get(0);
        assertEquals(ProcessingFailure.Kind.TRANSFER_FAILED, bad.getFailure().getKind());
        // 批终索引候选唯一：失败行照样归属（失败边界落库依赖归属完整）
        assertEquals("1.9.2026.9.1.1.1.1.1", bad.getAttributedSeries().getSeriesInstanceUid());
        assertNotNull(bad.getIntendedFinalPath());
        assertNull(staged.get(1).getFailure());
    }

    @Test
    void failedFileAttributedDeterministicallyWhenFinalIndexMultiCandidate() {
        // 复判确定性归属（2026-09-20 xxx5 切换提速批）：批终多候选不再剥除
        // 批中归属——与附件同权按最小 Series UID 确定性归属，失败边界行
        // 是否可落库不再随候选数漂移
        remote.downloadsSucceed = true;
        remote.failDownloads.add("st/2026/2-bad.dcm");
        processor.outputQueue.add(dicomOutput("1.2.3", "1.9.2026.0001.1.1", "1.2.840.1", true));
        processor.outputQueue.add(dicomOutput("1.2.3", "9.9.2026.0002.2.2", "1.2.840.2", true));
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm", "st/2026/2-bad.dcm", "st/2026/3.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-12");
        assertEquals(3, staged.size());
        StagedFileResult bad = staged.get(1);
        assertEquals(ProcessingFailure.Kind.TRANSFER_FAILED, bad.getFailure().getKind());
        assertEquals("1.9.2026.0001.1.1", bad.getAttributedSeries().getSeriesInstanceUid(),
                "多候选=最小 Series UID 确定性归属");
        assertNotNull(bad.getIntendedFinalPath());
    }

    @Test
    void multiCandidateAttachmentAttributedToLowestSeriesUid() {
        // 附件确定性归属（2026-09-20 xxx5 切换提速批）：多序列检查+附件是现网
        // 常态（xxx5 首日实测 CT 巨检查 6 个 jpg 候选数=6 整批回退死循环）——
        // 多候选按最小 Series UID 归属，行形状对齐旧链（目录全部文件一律写
        // 归属行的 series/ftp），不再判归属冲突；仅零候选保持冲突
        remote.downloadsSucceed = true;
        processor.outputQueue.add(dicomOutput("1.2.3", "9.9.2026.0002.2.2", "1.2.840.2", true));
        processor.outputQueue.add(dicomOutput("1.2.3", "1.9.2026.0001.1.1", "1.2.840.1", true));
        BatchSnapshot snapshot = snapshot("st/2026/0.dcm", "st/2026/1.dcm", "st/2026/x.jpg");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-13");
        assertEquals(3, staged.size());
        StagedFileResult jpg = staged.get(2);
        assertEquals(FileCategory.IMAGE_ATTACHMENT, jpg.getCategory());
        assertNull(jpg.getFailure());
        assertEquals("1.9.2026.0001.1.1", jpg.getAttributedSeries().getSeriesInstanceUid(),
                "多候选=最小 Series UID（TreeMap 首键，与登记顺序无关）");
        assertNotNull(jpg.getIntendedFinalPath());
    }

    @Test
    void readyStagingReuseSkipsTransferForDicomAndAttachment() {
        // 暂存跨尝试复用（2026-09-20 xxx5 切换提速批）：同键 .ready 且大小与
        // 快照一致=上轮已完整传输，重试轮跳过 FTP（xxx5 首日同一 MRI 检查
        // 每小时整目录重传是纯带宽浪费）
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm", "st/2026/x.jpg");
        TaskStagingArea area = area();
        seedReady(area, "st/2026/1.dcm");
        seedReady(area, "st/2026/x.jpg");
        List<StagedFileResult> staged = service.processAll(
                job(), area, snapshot, profile, "dl-14");
        assertEquals(2, staged.size());
        assertEquals(0, remote.sessionOpens,
                "全复用批零会话（下载/解析流水分离后不建会话对象，惰性建连契约保持）");
        assertEquals(0, remote.downloadCalls.size(), "两文件均有可复用 .ready：零下载");
        assertNull(staged.get(0).getFailure());
        assertNull(staged.get(1).getFailure());
        assertEquals("1.9.2026.9.1.1.1.1.1", staged.get(1).getAttributedSeries()
                .getSeriesInstanceUid(), "复用附件照样确定性归属");
        assertEquals(1, processor.calls.size(), "复用 DICOM 照样解析");
    }

    @Test
    void readySizeMismatchFallsBackToDownload() {
        // 反向钉边界：.ready 大小与快照不一致=源已变化，不复用走正常下载+复核
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm");
        TaskStagingArea area = area();
        seedReady(area, "st/2026/1.dcm", 50); // 快照 100，成品 50：不得复用
        List<StagedFileResult> staged = service.processAll(
                job(), area, snapshot, profile, "dl-15");
        assertEquals(1, staged.size());
        assertEquals(1, remote.downloadCalls.size(), "大小不符：正常下载");
        assertNull(staged.get(0).getFailure());
    }

    @Test
    void attachmentOnlyBatchAttributesFromAdoptedSeriesRows() {
        // 存量接管二期复审 F2：混装接管剔除全部 DICOM 后的纯附件剩余批——
        // 批内无已解析 Series 时从本 job 的 sync_series 重建行播种候选，
        // 附件归属依据整批 DICOM 事实而非剩余子集，不再永陷归属冲突退避
        remote.downloadsSucceed = true;
        seriesRepository.rowsByJob.add(new com.ykys.dicomparser.domain.model.ParsedSeriesMetadata(
                "1.9.2026.0001.1.1", "FTP", "CT", null, null, null, null, null,
                null, null, null, null, null, null, null));
        BatchSnapshot snapshot = snapshot("st/2026/x.jpg");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-16");
        assertEquals(1, staged.size());
        StagedFileResult jpg = staged.get(0);
        assertEquals(FileCategory.IMAGE_ATTACHMENT, jpg.getCategory());
        assertNull(jpg.getFailure());
        assertEquals("1.9.2026.0001.1.1", jpg.getAttributedSeries().getSeriesInstanceUid(),
                "候选来自接管重建的 sync_series 行集");
        assertNotNull(jpg.getIntendedFinalPath());
    }

    @Test
    void attachmentOnlyBatchWithMultipleAdoptedRowsTakesLowestUid() {
        // 播种多候选与批内解析候选同权：按最小 Series UID 确定性归属
        remote.downloadsSucceed = true;
        seriesRepository.rowsByJob.add(new com.ykys.dicomparser.domain.model.ParsedSeriesMetadata(
                "9.9.2026.0002.2.2", "FTP", "MR", null, null, null, null, null,
                null, null, null, null, null, null, null));
        seriesRepository.rowsByJob.add(new com.ykys.dicomparser.domain.model.ParsedSeriesMetadata(
                "1.9.2026.0001.1.1", "FTP", "CT", null, null, null, null, null,
                null, null, null, null, null, null, null));
        BatchSnapshot snapshot = snapshot("st/2026/x.jpg");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-17");
        assertEquals("1.9.2026.0001.1.1", staged.get(0).getAttributedSeries()
                .getSeriesInstanceUid(), "多候选播种=最小 Series UID（TreeMap 首键）");
    }

    @Test
    void batchOwnCandidatesTakePrecedenceOverSeeding() {
        // 批内自带已解析候选时播种不介入：归属仍只看本批 DICOM 事实
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("1.2.3", "1.9.2026.0001.1.1", "1.2.840.1", true);
        seriesRepository.rowsByJob.add(new com.ykys.dicomparser.domain.model.ParsedSeriesMetadata(
                "0.0.2026.0009.9.9", "FTP", "CT", null, null, null, null, null,
                null, null, null, null, null, null, null));
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm", "st/2026/x.jpg");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-18");
        assertEquals(2, staged.size());
        assertEquals("1.9.2026.0001.1.1", staged.get(1).getAttributedSeries()
                .getSeriesInstanceUid(), "批内有候选：sync_series 行不参与归属");
    }

    @Test
    void attachmentOnlyBatchWithoutBoundStudyUidSkipsSeeding() {
        // 播种守卫（2026-09-21 复核加固）：混装接管解析全败落下的孤儿降级行
        // 无 Study UID 主线，若被播种为归属候选，纯附件批会零失败发布、把
        // 无身份 job 推进注册链永久等待——UID 为空时不播种，附件保持零候选
        // 走归属冲突（响亮退避，非静默放行）
        remote.downloadsSucceed = true;
        seriesRepository.rowsByJob.add(new com.ykys.dicomparser.domain.model.ParsedSeriesMetadata(
                "1.9.2026.0001.1.1", "FTP", "CT", null, null, null, null, null,
                null, null, null, null, null, null, null));
        SyncJob unbound = job();
        unbound.setStudyInstanceUid(null);
        BatchSnapshot snapshot = snapshot("st/2026/x.jpg");
        List<StagedFileResult> staged = service.processAll(
                unbound, area(), snapshot, profile, "dl-19");
        assertEquals(1, staged.size());
        StagedFileResult jpg = staged.get(0);
        assertEquals(FileCategory.IMAGE_ATTACHMENT, jpg.getCategory());
        assertNotNull(jpg.getFailure(), "零候选：附件归属冲突而非播种放行");
        assertNull(jpg.getAttributedSeries());
    }

    @Test
    void nonRootEndpointDerivesFinalPathRelativeToSeriesRoot() {
        service = new FileProcessingService(remote, new FakeStagingRepository(), processor,
                new FileTypePolicy(), new DicomValidationPolicy(),
                new HospitalAdapterRegistry(pathSafety,
                        new com.ykys.dicomparser.hospital.Xxx2HospitalAdapter(pathSafety),
                        new com.ykys.dicomparser.hospital.Xxx11HospitalAdapter(pathSafety)),
                resolver("SH", "/remote-root"),
                seriesRepository,
                new com.ykys.dicomparser.application.support.SyncMetrics());
        profile = HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .finalRoot(profile.getFinalRoot())
                .storageId(141)
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("SH").build())
                .build();
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        // 键相对端点根（/remote-root），检查根（绝对）= /remote-root/st/2026
        BatchSnapshot snapshot = snapshotFor("SH", "/remote-root/st/2026", "st/2026/1.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-10");
        assertEquals(1, staged.size());
        assertNull(staged.get(0).getFailure());
        String expected = profile.getFinalRoot() + "/remote-root/st/2026/1.dcm";
        assertEquals(Paths.get(expected).normalize().toString().replace('\\', '/'),
                staged.get(0).getIntendedFinalPath().normalize().toString().replace('\\', '/'));
    }

    // ==================== 检查内并行传输（2026-09-28 提速，file-transfer-parallelism）====================

    /** 真并发时序钉：并行 2 = 恰两条会话（每工作线程独占一条）、文件在
     *  不同工作线程同时在途、全部文件成功且行结果与单会话同形 */
    @Test
    void parallelTransfersOpenOneSessionPerWorkerAndRunConcurrently() {
        profile = parallelProfile(2);
        remote.downloadsSucceed = true;
        remote.downloadDelayMillis = 150L; // 保证工作线程内两文件必然同时在途
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm", "st/2026/2.dcm",
                "st/2026/3.dcm", "st/2026/4.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-p1");
        assertEquals(4, staged.size());
        assertEquals(2, remote.sessionOpens, "每工作线程一条会话（并行 2）");
        assertTrue(remote.downloadsPeak.get() >= 2,
                "并行 2：文件同时在途（实测峰值=" + remote.downloadsPeak.get() + "）");
        assertTrue(remote.downloadThreads.size() >= 2,
                "下载在不同工作线程执行: " + remote.downloadThreads);
        for (StagedFileResult result : staged) {
            assertNull(result.getFailure());
        }
    }

    /** 单文件传输失败在并行路径同样隔离：失败行保持观察、邻文件照常成功、
     *  失败行归属由批终复判统一（与单会话同口径） */
    @Test
    void parallelTransferFailureIsolatedPerFile() {
        profile = parallelProfile(2);
        remote.downloadsSucceed = true;
        remote.failDownloads.add("st/2026/1.dcm");
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm", "st/2026/2.dcm");
        List<StagedFileResult> staged = service.processAll(
                job(), area(), snapshot, profile, "dl-p2");
        assertEquals(2, staged.size());
        assertEquals(ProcessingFailure.Kind.TRANSFER_FAILED, staged.get(0).getFailure().getKind());
        assertNull(staged.get(1).getFailure(), "邻文件照常成功（单文件失败不炸批）");
        assertEquals("1.9.2026.9.1.1.1.1.1", staged.get(0).getAttributedSeries()
                .getSeriesInstanceUid(), "失败行照样批终复判归属");
    }

    /** 连接级异常（登录失败）整批上抛走 FTP 故障策略：并行路径不吞、不降级为失败行 */
    @Test
    void parallelConnectionFailureFailsWholeBatch() {
        profile = parallelProfile(2);
        remote.sessionsFail = true;
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm");
        assertThrows(com.ykys.dicomparser.common.InitialFtpException.class,
                () -> service.processAll(job(), area(), snapshot, profile, "dl-p3"));
    }

    /** 全复用批零会话在并行旋钮下同样成立：队列空不建工作线程、不建会话对象 */
    @Test
    void emptyTransferQueueOpensNoSessionEvenWhenParallel() {
        profile = parallelProfile(2);
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm", "st/2026/x.jpg");
        TaskStagingArea area = area();
        seedReady(area, "st/2026/1.dcm");
        seedReady(area, "st/2026/x.jpg");
        List<StagedFileResult> staged = service.processAll(
                job(), area, snapshot, profile, "dl-p4");
        assertEquals(2, staged.size());
        assertEquals(0, remote.sessionOpens, "全复用批零会话（并行旋钮不建工作线程）");
        assertNull(staged.get(0).getFailure());
        assertNull(staged.get(1).getFailure());
    }

    /** 0/负数按 1：不设关闭通道（并行旋钮误配回落单会话顺序传输） */
    @Test
    void nonPositiveParallelismFallsBackToSingleSession() {
        profile = parallelProfile(0);
        remote.downloadsSucceed = true;
        processor.output = dicomOutput("1.2.3", "1.9.2026.9.1.1.1.1.1", "1.2.840.1", true);
        BatchSnapshot snapshot = snapshot("st/2026/1.dcm", "st/2026/2.dcm");
        service.processAll(job(), area(), snapshot, profile, "dl-p5");
        assertEquals(1, remote.sessionOpens, "0/负数按 1：单会话顺序传输");
    }

    // ==================== 夹具 ====================

    private SyncJob job() {
        SyncJob job = new SyncJob();
        job.setId(5L);
        job.setHospitalCode("dom");
        job.setRemoteStudyRoot("st/2026");
        job.setStudyInstanceUid("1.2.3"); // 门禁一致性锚
        job.setState("TRANSFERRING");
        job.setClaimToken("tok");
        return job;
    }

    /** 传输并行旋钮夹具：其余字段与 setUp 基线一致，只改 file-download-parallelism */
    private HospitalProfile parallelProfile(int parallelism) {
        return HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .finalRoot(profile.getFinalRoot())
                .storageId(141)
                .fileDownloadParallelism(parallelism)
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .build();
    }

    private TaskStagingArea area() {
        Path staging = tempDir.resolve("staging");
        return new TaskStagingArea(tempDir.resolve("final"), staging,
                staging.resolve("dom-5/dl-1"), "dom/5", "dl-1");
    }

    /** 预置同键 .ready 成品（默认 100 字节与快照一致），模拟上轮完整传输 */
    private void seedReady(TaskStagingArea area, String relativePath) {
        seedReady(area, relativePath, 100);
    }

    private void seedReady(TaskStagingArea area, String relativePath, int bytes) {
        Path part = staging.createPartPath(area, new RemoteFileKey("FTP", relativePath));
        Path ready = part.resolveSibling(
                part.getFileName().toString().replace(".part", ".ready"));
        try {
            Files.createDirectories(ready.getParent());
            Files.write(ready, new byte[bytes]);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private BatchSnapshot snapshot(String... relativePaths) {
        return snapshotFor("FTP", "/st/2026", relativePaths);
    }

    private BatchSnapshot snapshotFor(String endpointId, String seriesRoot,
                                      String... relativePaths) {
        SortedMap<RemoteFileKey, RemoteFileSnapshot> files = new TreeMap<>(
                java.util.Comparator.comparing(RemoteFileKey::toString));
        for (String relative : relativePaths) {
            RemoteFileSnapshot file = new RemoteFileSnapshot(
                    new RemoteFileKey(endpointId, relative),
                    new java.util.TreeSet<String>(Arrays.asList("1.9.2026.9.1.1.1.1.1")),
                    seriesRoot, 100L, null, null, false);
            files.put(file.getKey(), file);
        }
        return new BatchSnapshot(new StudyJobKey("dom", "st/2026", 5L), "st/2026",
                files, Instant.now());
    }

    private DicomProcessingOutput dicomOutput(String study, String seriesUid, String sop,
                                              boolean ok) {
        ParsedDicomMetadata metadata = new ParsedDicomMetadata(study, seriesUid, sop,
                "1.2.840.10008.5.1.4.1.1.7", 1, null, null, null, null, null, null, null,
                null, null, "OT", 1, 1, 1, 1, null, null);
        // 干净成功的解析产出必须带 Series 级头（4.7），检查级头此夹具留空
        com.ykys.dicomparser.domain.model.ParsedSeriesMetadata seriesTags = ok
                ? new com.ykys.dicomparser.domain.model.ParsedSeriesMetadata(
                        seriesUid, null, "OT", null, null, null, null, null, null,
                        null, null, null, null, null, null)
                : null;
        return new DicomProcessingOutput(ok, null, ok ? metadata : null,
                ok ? tempDir.resolve("normalized") : null, ok, Collections.<String>emptyList(),
                null, seriesTags);
    }

    private FtpEndpointResolver resolver(String code, String remotePath) {
        FTPConfig config = new FTPConfig();
        FTPConfig.FTPItem item = new FTPConfig.FTPItem();
        item.setName(code);
        item.setCode(code);
        item.setServer("10.0.0.1");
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

    /** 下载假实现：成功时写 100 字节并回执；失败抛传输异常。
     *  并行传输旋钮下的并发观测（2026-09-28）：线程名集合/在途峰值/可配延时；
     *  sessionOpens 自增与 downloadCalls 记录均在多线程下调用，各自同步 */
    private static final class FakeRemoteRepository implements RemoteFileRepository {
        boolean downloadsSucceed = true;
        /** 会话打开即抛连接级异常（InitialFtpException=登录失败形态） */
        volatile boolean sessionsFail = false;
        /** 每次下载注入的延时（毫秒），并行时序钉用 */
        volatile long downloadDelayMillis = 0L;
        final List<String> downloadCalls = Collections.synchronizedList(new ArrayList<String>());
        /** 指定路径抛传输异常（按文件编排失败场景） */
        final java.util.Set<String> failDownloads = new java.util.HashSet<>();
        int sessionOpens = 0;
        final java.util.Set<String> downloadThreads =
                java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
        final java.util.concurrent.atomic.AtomicInteger downloadsInFlight =
                new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger downloadsPeak =
                new java.util.concurrent.atomic.AtomicInteger();

        public List<RemoteFileSnapshot> scanTree(
                com.ykys.dicomparser.domain.model.FtpEndpoint endpoint, String remoteRoot,
                int entryLimit) {
            throw new UnsupportedOperationException();
        }

        public List<RemoteFileSnapshot> listDirectory(
                com.ykys.dicomparser.domain.model.FtpEndpoint endpoint, String absoluteDir) {
            throw new UnsupportedOperationException();
        }

        public synchronized DownloadSession openDownloadSession(
                com.ykys.dicomparser.domain.model.FtpEndpoint endpoint) {
            if (sessionsFail) {
                throw new com.ykys.dicomparser.common.InitialFtpException("登录失败", null);
            }
            sessionOpens++;
            return new DownloadSession() {
                @Override
                public TransferReceipt download(RemoteFileSnapshot source, Path partFile) {
                    downloadThreads.add(Thread.currentThread().getName());
                    int now = downloadsInFlight.incrementAndGet();
                    downloadsPeak.accumulateAndGet(now, Math::max);
                    try {
                        downloadCalls.add(source.getKey().getRemoteRelativePath());
                        if (!downloadsSucceed
                                || failDownloads.contains(source.getKey().getRemoteRelativePath())) {
                            throw new TransferVerificationException("下载失败（整批将重试）");
                        }
                        if (downloadDelayMillis > 0L) {
                            Thread.sleep(downloadDelayMillis);
                        }
                        Files.write(partFile, new byte[100]);
                        return new TransferReceipt(100L, "cafe");
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    } finally {
                        downloadsInFlight.decrementAndGet();
                    }
                }

                @Override
                public void close() {
                }
            };
        }
    }

    /** 解析假实现：可编程输出/硬失败；outputQueue 非空时按调用序逐个消费（多 Series 夹具） */
    private static final class FakeDicomProcessor implements DicomProcessor {
        DicomProcessingOutput output;
        DicomValidationException hardFailure;
        final List<DicomProcessingOutput> outputQueue = new ArrayList<>();
        final List<String> calls = new ArrayList<>();

        public DicomProcessingOutput parseAndNormalize(Path downloadedFile,
                                                       Path normalizedReadyFile,
                                                       java.util.SortedSet<String> candidates,
                                                       HospitalProfile profile) {
            calls.add(downloadedFile.toString());
            if (hardFailure != null) {
                throw hardFailure;
            }
            try {
                Files.write(normalizedReadyFile, new byte[100]);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            DicomProcessingOutput chosen = outputQueue.isEmpty()
                    ? output : outputQueue.remove(0);
            return chosen == null
                    ? new DicomProcessingOutput(false, "未配置", null, null, false,
                            Collections.<String>emptyList(), null, null)
                    : new DicomProcessingOutput(chosen.isParseSucceeded(),
                            chosen.getFailureReason(), chosen.getMetadata(),
                            normalizedReadyFile, chosen.isReadbackVerified(),
                            chosen.getNotes(), chosen.getStudyTags(), chosen.getSeriesTags());
        }
    }

    /** Series 行集假实现：预置本 job 的接管重建行（阶段 1.5 播种源） */
    private static final class FakeSeriesRepository
            implements com.ykys.dicomparser.port.SyncSeriesRepository {
        final List<com.ykys.dicomparser.domain.model.ParsedSeriesMetadata> rowsByJob =
                new ArrayList<>();

        public void upsertBatch(Long jobId,
                                List<com.ykys.dicomparser.domain.model.ParsedSeriesMetadata> series) {
            throw new UnsupportedOperationException();
        }

        public List<com.ykys.dicomparser.domain.model.ParsedSeriesMetadata> findByJob(Long jobId) {
            return rowsByJob;
        }
    }

    /** 暂存假实现：.part 直接落临时目录，markReady 同目录改名 */
    private static final class FakeStagingRepository implements StagingFileRepository {

        public TaskStagingArea createTaskArea(Path hospitalLocalRoot, String jobScopedKey,
                                              String traceId) {
            throw new UnsupportedOperationException();
        }

        public Path createPartPath(TaskStagingArea area, RemoteFileKey sourceKey) {
            try {
                Path dir = area.getAreaPath();
                Files.createDirectories(dir);
                return dir.resolve(Integer.toHexString(
                        sourceKey.getRemoteRelativePath().hashCode()) + ".part");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        public void verifySize(Path file, long expectedSize) {
            // 假实现固定写 100 字节且快照大小 100，跳过复核
        }

        public Path findReusableReady(Path partFile, long expectedSize) {
            Path ready = partFile.resolveSibling(
                    partFile.getFileName().toString().replace(".part", ".ready"));
            try {
                if (!Files.isRegularFile(ready)) {
                    return null;
                }
                if (Files.size(ready) == expectedSize) {
                    return ready;
                }
                Files.deleteIfExists(ready); // 过期成品让位（与真实现同契约）
                return null;
            } catch (IOException e) {
                // 视作无可复用
            }
            return null;
        }

        public Path markReady(Path partFile) {
            Path ready = partFile.resolveSibling(
                    partFile.getFileName().toString().replace(".part", ".ready"));
            try {
                Files.move(partFile, ready);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            return ready;
        }

        public String sha256(Path readyFile) {
            try {
                return com.ykys.dicomparser.common.IntegrityDigest.sha256(readyFile);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        public void cleanupOwnedArea(TaskStagingArea area) {
            // 测试不验证清理
        }
    }
}
