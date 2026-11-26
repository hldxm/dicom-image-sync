package com.ykys.dicomparser.application;

import com.ykys.dicomparser.application.support.Image360RecordAssembler;
import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.ClaimLostException;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.FilePublicationPlan;
import com.ykys.dicomparser.domain.model.FilePublicationResult;
import com.ykys.dicomparser.domain.model.FinalFileDecision;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ImageBusinessKey;
import com.ykys.dicomparser.domain.model.ImageLookupResult;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.ParsedStudyMetadata;
import com.ykys.dicomparser.domain.model.PublishedFile;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.hospital.HospitalAdapterRegistry;
import com.ykys.dicomparser.hospital.Xxx11HospitalAdapter;
import com.ykys.dicomparser.hospital.Xxx2HospitalAdapter;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * image360 批次发布事务语义（代码设计 6.9 / 18.5，v6）：
 * upsertWithoutDelete 五规则、发布后集合校验、台账 CAS（STAGED→PARSED /
 * APPENDING→REGISTERING）、失败边界。
 * 事务原子性（回滚）由隔离环境故障注入测试验证，本类验证决策逻辑。
 */
class Image360PublishServiceTest {

    private static final Instant NOW = Instant.parse("2026-08-28T02:00:00Z");

    private FakeRepository repository;
    private SyncJobRepository jobRepository;
    private SyncSeriesRepository seriesRepository;
    private com.ykys.dicomparser.port.SyncArtifactRepository artifactRepository;
    private com.ykys.dicomparser.port.UkClaimLedgerRepository ukClaimLedger;
    private Image360PublishService service;

    private final HospitalProfile xxx3 = HospitalProfile.builder()
            .hospitalCode("xxx3").domainId("dom-test").finalRoot("/data/xxx3/ImageData")
            .storageId(141).build();

    private boolean casResult = true;
    private boolean studyWriteResult = true;
    private SyncJobState lastExpected;
    private SyncJobState lastTarget;

    @BeforeEach
    void setUp() {
        repository = new FakeRepository();
        jobRepository = Mockito.mock(SyncJobRepository.class);
        seriesRepository = Mockito.mock(SyncSeriesRepository.class);
        artifactRepository = Mockito.mock(com.ykys.dicomparser.port.SyncArtifactRepository.class);
        ukClaimLedger = Mockito.mock(com.ykys.dicomparser.port.UkClaimLedgerRepository.class);
        service = new Image360PublishService(repository, jobRepository, seriesRepository,
                new Image360RecordAssembler(new HospitalAdapterRegistry(
                        new PathSafetyPolicy(),
                        new Xxx2HospitalAdapter(new PathSafetyPolicy()),
                        new Xxx11HospitalAdapter(new PathSafetyPolicy()))),
                artifactRepository,
                ukClaimLedger);
        when(jobRepository.updateStudyMetadata(anyLong(), any(), any()))
                .thenAnswer(inv -> studyWriteResult);
        when(jobRepository.clearJobCounter(anyLong(), any(), any(JobCounter.class)))
                .thenReturn(true);
        when(jobRepository.compareAndSetState(anyLong(), any(SyncJobState.class),
                any(SyncJobState.class), any(), any(), anyBoolean()))
                .thenAnswer(inv -> {
                    lastExpected = inv.getArgument(1);
                    lastTarget = inv.getArgument(2);
                    return casResult ? StateTransitionResult.SUCCEEDED
                            : StateTransitionResult.CLAIM_LOST;
                });
    }

    @Test
    void replicaEvidenceIsWrittenBeforeClaimReleaseAndRepeatDoesNotAddImageRow() {
        HospitalProfile multi = xxx3.toBuilder()
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .additionalSources(java.util.Collections.singletonList(HospitalProfile.DiscoverySettings.builder()
                        .sourceId("archive").ftpCode("ARCHIVE").build())).build();
        com.ykys.dicomparser.application.download.MultiSourceIdentityService identities =
                Mockito.mock(com.ykys.dicomparser.application.download.MultiSourceIdentityService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "multiSourceIdentity", identities);
        when(identities.lineageActive(multi)).thenReturn(true);
        StagedFileResult file = staged("one.dcm", "one.dcm", FileCategory.STANDARD_DICOM, "sop");
        FilePublicationPlan planned = plan(file);
        service.publishStableBatch(job(), multi, snapshot(), planned, publication(file));
        service.publishStableBatch(job(), multi, snapshot(), planned, publication(file));
        assertEquals(1, repository.rows.size());
        InOrder order = Mockito.inOrder(identities, jobRepository);
        order.verify(identities).completeReplicas(any(), eq(multi), anyList());
        order.verify(jobRepository).compareAndSetState(anyLong(), any(), any(), any(), any(), anyBoolean());
    }

    // ==================== 夹具 ====================

    @Test
    void canonicalRecordKeyDoesNotOverwriteParsedSeriesLineage() {
        HospitalProfile multi = xxx3.toBuilder()
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .additionalSources(java.util.Collections.singletonList(HospitalProfile.DiscoverySettings.builder()
                        .sourceId("archive").ftpCode("ARCHIVE").build())).build();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "multiSourceIdentity",
                Mockito.mock(com.ykys.dicomparser.application.download.MultiSourceIdentityService.class));
        StagedFileResult original = staged("one.dcm", "one.dcm", FileCategory.STANDARD_DICOM, "sop");
        com.ykys.dicomparser.domain.model.ImageIdentity identity = new com.ykys.dicomparser.domain.model.ImageIdentity();
        identity.setRecordSeriesUid("1.8.777"); identity.setSourceDocumentPath("/old/one.dcm");
        identity.setFtpCode("OLD"); identity.setStorageId(141);
        StagedFileResult canonical = new StagedFileResult(identity, original.getSource(), original.getCategory(),
                true, true, original.getReadyPath(), original.getIntendedFinalPath(), original.getStagedSize(),
                original.getStagedSha256(), original.getDicom(), original.getStudyTags(), null, original.getAttributedSeries());
        service.publishStableBatch(job(), multi, snapshot(), plan(canonical), publication(canonical));
        assertEquals("1.8.777", repository.rows.get(0).getSeriesInstanceUid());
        assertEquals("OLD", repository.rows.get(0).getFtpCode());
        ArgumentCaptor<List> rows = ArgumentCaptor.forClass(List.class);
        verify(seriesRepository).upsertBatch(eq(100L), rows.capture());
        assertEquals("1.9.1", ((ParsedSeriesMetadata) rows.getValue().get(0)).getSeriesInstanceUid());
    }

    private SyncJob job() {
        SyncJob job = new SyncJob();
        job.setId(100L);
        job.setHospitalCode("xxx3");
        job.setRemoteStudyRoot("st/20260101");
        job.setState("STAGED");
        job.setClaimToken("tok");
        return job;
    }

    private BatchSnapshot snapshot() {
        return new BatchSnapshot(new StudyJobKey("xxx3", "st/20260101", 100L),
                "st/20260101", new TreeMap<>(), NOW);
    }

    private ParsedSeriesMetadata series() {
        return new ParsedSeriesMetadata("1.9.1", "FTP");
    }

    private StagedFileResult staged(String remoteName, String finalName, FileCategory category,
                                    String sop) {
        return staged(remoteName, finalName, category, sop, null);
    }

    private StagedFileResult staged(String remoteName, String finalName, FileCategory category,
                                    String sop, ParsedStudyMetadata studyTags) {
        ParsedDicomMetadata dicom = category.isDicomParseable()
                ? new ParsedDicomMetadata("1.2.3", "1.9.1", sop,
                        "1.2.840.10008.5.1.4.1.1.7", 7, null, null, null, null, null,
                        null, null, null, null, "OT", 8, 6, 8, 8, null, null)
                : null;
        return new StagedFileResult(
                new RemoteFileSnapshot(
                        new RemoteFileKey("ftp1", "st/20260101/" + remoteName),
                        new TreeSet<String>(Arrays.asList("1.9.1")),
                        "/st/20260101", 1024L, null, null, false),
                category, true, category.isDicomParseable(), null,
                Paths.get("/data/xxx3/ImageData/st/20260101", finalName),
                1024L, "abc", dicom, studyTags, null, series());
    }

    private ParsedStudyMetadata study(String patientId, String accession) {
        return new ParsedStudyMetadata(patientId, "张三",
                new Date(0), "M", "040Y", new Date(0), "080000",
                accession, null, null, null);
    }

    private FilePublicationPlan plan(StagedFileResult... staged) {
        List<FinalFileDecision> decisions = new ArrayList<FinalFileDecision>();
        for (StagedFileResult s : staged) {
            decisions.add(new FinalFileDecision(
                    FinalFileDecision.Type.CREATE_NEW, s.getIntendedFinalPath(),
                    s.getStagedSha256(), null));
        }
        return new FilePublicationPlan(new StudyJobKey("xxx3", "st/20260101", 100L),
                new ArrayList<StagedFileResult>(Arrays.asList(staged)), decisions);
    }

    private FilePublicationResult publication(StagedFileResult... staged) {
        List<PublishedFile> files = new ArrayList<PublishedFile>();
        for (StagedFileResult s : staged) {
            files.add(new PublishedFile(s.getIntendedFinalPath(), s.getStagedSha256(), true));
        }
        return new FilePublicationResult(files);
    }

    private Image360Record seededRow(String sop, String docName, Integer transport,
                                     Integer parse, String sourcePath) {
        return Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid("1.9.1").sopInstanceUid(sop)
                .storageId(141)
                .documentPath("xxx3/ImageData/st/20260101")
                .documentName(docName)
                .transportStatus(transport).parseStatus(parse)
                .fileType("dcm")
                .sourceDocumentPath(sourcePath != null ? sourcePath : "/st/20260101/x.dcm")
                .ftpCode("FTP")
                .build();
    }

    /** 旧链失败残骸（B#2 形态）：sop 空、series 携 DWD 归属（≠计划文件真值
     *  1.9.1）、transport=1/parse=-1、来源路径与暂存结果同文件 */
    private Image360Record legacyDwdFailureRow(String sourcePath) {
        return Image360Record.builder()
                .domainId("dom-test")
                .seriesInstanceUid("1.20260820172139.933.3315")
                .sopInstanceUid(null)
                .storageId(141)
                .documentPath("xxx3/ImageData/st/20260101")
                .documentName("a.dcm")
                .transportStatus(1).parseStatus(-1)
                .fileType("dcm")
                .sourceDocumentPath(sourcePath)
                .ftpCode("FTP")
                .build();
    }

    /** 旧链失败残骸 sop 等值形态（xxx5 陈年 36＋新鲜 41 笔解锁面）：老链 dcm
     *  失败边界行 SOP=文件名去扩展名，与解析真值相等=同一文件身份自证 */
    private Image360Record legacySopFailureRow(String sourcePath, String docName, String sop) {
        return Image360Record.builder()
                .domainId("dom-test")
                .seriesInstanceUid("1.20260820172139.933.3315")
                .sopInstanceUid(sop)
                .storageId(141)
                .documentPath("xxx3/ImageData/st/20260101")
                .documentName(docName)
                .transportStatus(1).parseStatus(-1)
                .fileType("dcm")
                .sourceDocumentPath(sourcePath)
                .ftpCode("FTP")
                .build();
    }

    // ==================== 发布事务 ====================

    @Test
    void publishInsertsAllWhenScopeEmptyAndCasSucceeds() {
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom, jpg),
                publication(dicom, jpg));

        assertEquals(2, repository.rows.size());
        assertTrue(repository.rows.get(0).isSuccessRow());
        assertEquals(SyncJobState.STAGED, lastExpected);
        assertEquals(SyncJobState.PARSED, lastTarget);
    }

    @Test
    void appendingJobHandsOverToRegistering() {
        SyncJob appending = job();
        appending.setState("APPENDING");
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(appending, xxx3, snapshot(), plan(dicom),
                publication(dicom));

        assertEquals(SyncJobState.APPENDING, lastExpected);
        assertEquals(SyncJobState.REGISTERING, lastTarget, "追加链沿同一条原边交接（6.9）");
    }

    @Test
    void clearsParseFailureCounterBeforeHandoverCas() {
        // PR-V6e：成功轮清零在发布事务内、交接 CAS 之前——CAS 清令牌后再写计数
        // 必撞令牌守卫（每作业成功轮一次 ContractViolation，测试集 B03-0026）
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        InOrder inOrder = Mockito.inOrder(jobRepository);
        inOrder.verify(jobRepository).clearJobCounter(100L, "tok", JobCounter.PARSE_FAILURE);
        inOrder.verify(jobRepository).compareAndSetState(anyLong(),
                any(SyncJobState.class), any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void appendingChainClearsParseFailureCounterOnSuccess() {
        SyncJob appending = job();
        appending.setState("APPENDING");
        appending.setParseFailureCount(4);
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(appending, xxx3, snapshot(), plan(dicom),
                publication(dicom));

        verify(jobRepository).clearJobCounter(100L, "tok", JobCounter.PARSE_FAILURE);
    }

    @Test
    void claimLostOnSuccessRoundClearAbortsHandover() {
        // 清零 0 行=令牌被接管：抛 ClaimLost 整体停写，绝不做无守卫的交接 CAS
        when(jobRepository.clearJobCounter(anyLong(), any(), any(JobCounter.class)))
                .thenReturn(false);
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(ClaimLostException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
        verify(jobRepository, never()).compareAndSetState(anyLong(),
                any(SyncJobState.class), any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void publishSkipsExistingIdenticalSuccessRow() {
        repository.rows.add(seededRow("sop-1", "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        assertEquals(0, repository.insertCount, "已成功行跳过，不重复插入（幂等重入）");
        assertEquals(0, repository.repairCount);
        verify(jobRepository).compareAndSetState(anyLong(), any(SyncJobState.class),
                any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void publishRepairsExistingFailureRowToSuccess() {
        repository.rows.add(seededRow("sop-1", "a.dcm", -1, null, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        assertEquals(0, repository.insertCount);
        assertEquals(1, repository.repairCount);
        assertTrue(repository.rows.get(0).isSuccessRow(), "失败行受限修复为 1/1");
        assertEquals("OT", repository.rows.get(0).getModality(), "元数据随之刷新");
    }

    @Test
    void publishRepairsOwnNullSopFailureRowOnResume() {
        // 断点续传：传输失败行 sop 为空（解析从未产出元数据），重试成功后补全而非判冲突
        repository.rows.add(seededRow(null, "a.dcm", -1, null, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        assertEquals(1, repository.repairCount, "自家失败行按受限修复补全");
        assertEquals("sop-1", repository.rows.get(0).getSopInstanceUid());
        assertTrue(repository.rows.get(0).isSuccessRow());
        assertEquals(SyncJobState.PARSED, lastTarget, "断点续传收敛到 PARSED");
    }

    @Test
    void publishRepairsOwnNullSopParseFailureRowOnResume() {
        repository.rows.add(seededRow(null, "a.dcm", 1, -1, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        assertEquals(1, repository.repairCount);
        assertTrue(repository.rows.get(0).isSuccessRow(), "解析失败行同样自愈");
    }

    @Test
    void foreignSuccessSopOnSamePathStillConflicts() {
        // D01 口径：同路径不同内容（两个非空且不同的 sop）仍是归属冲突
        repository.rows.add(seededRow("sop-9", "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
        verify(jobRepository, never()).compareAndSetState(anyLong(),
                any(SyncJobState.class), any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void failureRowWithDifferentNonNullSopStillConflicts() {
        // 仅 sop 从空到有算补全；失败行自带异 sop（历史/人工数据）仍按冲突处理
        repository.rows.add(seededRow("sop-9", "a.dcm", -1, null, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
    }

    @Test
    void nullSopFailureRowWithDifferentSourceStillConflicts() {
        // 来源路径不同不是自家续传（A06 夹具缺 source_document_path 的形状）
        repository.rows.add(seededRow(null, "a.dcm", -1, null, "/other/source/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
    }

    @Test
    void publishFailsWhenScopeHasMultipleRows() {
        repository.rows.add(seededRow("sop-1", "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        repository.rows.add(seededRow("sop-2", "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
        // 冲突整批阻断，不 CAS
        verify(jobRepository, never()).compareAndSetState(anyLong(),
                any(SyncJobState.class), any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void publishFailsWhenExistingRowIdentityMismatches() {
        repository.rows.add(seededRow("sop-1", "a.dcm", -1, null, "/other/source/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)),
                "source_document_path 归属不同即冲突（5.5）");
    }

    @Test
    void casMissFencesWithClaimLost() {
        casResult = false;
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        assertThrows(ClaimLostException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)),
                "台账 CAS 未命中即围栏：整体回滚，不补偿写");
    }

    @Test
    void unattributedExtraSuccessRowBlocksBatch() {
        // P1 源端删除（2026-09-11 灰度审查）后口径收紧：检查根前缀内=自家目录
        // 历史行放行（见 sourceDeletedHistoryRowWithinRootPasses）；真正要阻断的
        // 是前缀外的跨目录污染行——Series 被别处写入的迹象
        repository.rows.add(Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid("1.9.1").sopInstanceUid("sop-x")
                .storageId(141)
                .documentPath("xxx3/ImageData/st/20260101")
                .documentName("ghost.dcm")
                .transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath("/other/study/ghost.dcm").ftpCode("FTP").build());
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)),
                "Series 内前缀外成功记录：不删除、整批阻断（6.9）");
        verify(jobRepository, never()).compareAndSetState(anyLong(),
                any(SyncJobState.class), any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void sourceDeletedHistoryRowWithinRootPasses() {
        // P1 正解（2026-09-11 灰度审查）：源端删掉单文件后其旧成功行仍在
        // Series 内——整系删除本就放行，单文件删除同口径：按检查根前缀归因为
        // 自家目录历史行放行，不再整批回滚死锁（每轮重下整目录永无成功）
        repository.rows.add(seededRow("sop-x", "ghost.dcm", 1, 1,
                "/st/20260101/ghost.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        assertEquals(1, repository.insertCount, "历史行放行，a.dcm 正常插入");
        assertEquals(2, repository.rows.size());
        verify(jobRepository).compareAndSetState(anyLong(), any(SyncJobState.class),
                any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void nullSourcePathExtraSuccessRowStillConflicts() {
        // 归因依据 source_document_path 为空的历史行无法判定归属：保守冲突
        // （seededRow 夹具对 null 有缺省兜底，这里内联构造真 null 行）
        repository.rows.add(Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid("1.9.1").sopInstanceUid("sop-x")
                .storageId(141)
                .documentPath("xxx3/ImageData/st/20260101")
                .documentName("ghost.dcm")
                .transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath(null).ftpCode("FTP").build());
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
    }

    @Test
    void attributionPrefixHonorsDiscoveryRoot() {
        // 归因前缀=发现根+检查根（prependDiscoveryRoot），不是裸检查根：
        // 配了发现根的院，不带发现根前缀的路径不算自家历史
        HospitalProfile rooted = HospitalProfile.builder()
                .hospitalCode("xxx3").domainId("dom-test")
                .finalRoot("/data/xxx3/ImageData").storageId(141)
                .discovery(HospitalProfile.DiscoverySettings.builder()
                        .ftpCode("FTP").discoveryRoot("disc").build())
                .build();
        repository.rows.add(seededRow("sop-x", "ghost.dcm", 1, 1, "/st/20260101/ghost.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), rooted, snapshot(), plan(dicom), publication(dicom)),
                "前缀应为 /disc/st/20260101/，裸检查根路径不算自家历史行");
    }

    @Test
    void jpgTransportOnlyUnknownStateRowStillConflicts() {
        // 1/NULL（传输完成、解析留空）＝未识别状态：附件面保守硬冲突，
        // 不得经 identityEquals 受限修复洗成成功（外审 C25-2；真值字面
        // 与旧行重合同样命中快捷判据，不限变换院）
        repository.rows.add(seededRow(null, "w.jpg", 1, null, "/st/20260101/w.jpg"));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(jpg), publication(jpg)));
        assertEquals(0, repository.repairCount, "未识别态不得走受限修复");
    }

    @Test
    void otherCurrentRowToleratesBlankParse() {
        StagedFileResult other = staged("readme.txt", "readme.txt",
                FileCategory.OTHER_CURRENT, null);
        service.publishStableBatch(job(), xxx3, snapshot(), plan(other), publication(other));
        assertNull(repository.rows.get(0).getParseStatus());
        assertEquals(SyncJobState.PARSED, lastTarget);
    }

    @Test
    void repairAffectingZeroRowsIsConflict() {
        repository.rows.add(seededRow("sop-1", "a.dcm", -1, null, "/st/20260101/a.dcm"));
        repository.repairReturnOverride = 0;
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
    }

    @Test
    void insertDuplicateKeySurfacesAsTypedDataConflict() {
        repository.insertThrowsDuplicateKey = true;
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        DataConflictException e = assertThrows(DataConflictException.class, () ->
                service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom),
                        publication(dicom)));

        assertTrue(e.getMessage().contains("唯一索引冲突"));
        assertTrue(e.getMessage().contains("idx_uid"));
        verify(jobRepository, never()).compareAndSetState(anyLong(),
                any(SyncJobState.class), any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void parentViolationWithDuplicateEntrySurfacesAsTypedDataConflict() {
        // 20260927 外审核验：动态数据源（360=MySQL/master=Oracle 共享
        // RoutingDataSource）翻译器错误码表按首次翻译上下文缓存，MySQL 1062
        // 可只翻到父类 DataIntegrityViolationException——按 Duplicate entry
        // 消息判据兜住；且 MyBatis 消息带完整 SQL（千字级），不取 rootCause
        // 短消息会超 sync_job.message VARCHAR(512) 令终局 CAS 报错反成新循环
        repository.insertThrowsParent = new DataIntegrityViolationException(
                "PreparedStatementCallback; SQL [INSERT INTO image360 (domain_id, "
                        + "sop_instance_uid, document_path, document_name) VALUES "
                        + "('dom-test', 'sop-1', 'xxx3/ImageData/st/20260101', 'a.dcm')]; "
                        + "Duplicate entry 'sop-1' for key 'idx_uid'; nested exception is "
                        + "java.sql.SQLIntegrityConstraintViolationException: "
                        + "Duplicate entry 'sop-1' for key 'idx_uid'",
                new java.sql.SQLIntegrityConstraintViolationException(
                        "Duplicate entry 'sop-1' for key 'idx_uid'"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        DataConflictException e = assertThrows(DataConflictException.class, () ->
                service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom),
                        publication(dicom)));

        assertTrue(e.getMessage().contains("唯一索引冲突"));
        // rootCause 数据库短消息优先，千字级 SQL 不进终局消息
        assertTrue(e.getMessage().contains("Duplicate entry 'sop-1' for key 'idx_uid'"));
        assertTrue(e.getMessage().length() <= 512);
        assertFalse(e.getMessage().contains("INSERT INTO"));
        verify(jobRepository, never()).compareAndSetState(anyLong(),
                any(SyncJobState.class), any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void nonDuplicateIntegrityViolationIsNotDisguisedAsConflict() {
        // 非重复键完整性违例（非空约束等）不冒充数据冲突——原样上抛走兜底，
        // 基础设施问题不得被错计成确定性冲突终局
        repository.insertThrowsParent = new DataIntegrityViolationException(
                "PreparedStatementCallback; SQL [...]; Column 'domain_id' cannot be null");
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataIntegrityViolationException.class, () ->
                service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom),
                        publication(dicom)));
    }

    @Test
    void ukClaimedSameSopSkipsInsertsNothingAndFinalizesArtifact() {
        // v3.67 uk 批（xxx5 形态 b）：同 SOP 已被旧链注册在同日邻号检查名下
        //（series/路径皆异＝作用域两键查无行），裸 INSERT 撞 idx_uid——域内
        // 按 SOP 点查恰 1 成功行＝认领：跳过重插、发布后集合校验按对手行在
        // 场闭合、照常落 PARSED；认领文件工件终局 FAILED+UK_CLAIMED
        //（countPending 不计，防注册完成后无限 APPENDING）
        repository.insertThrowsDuplicateKey = true;
        repository.rows.add(neighborExamRow("1.9.2", "xxx3/ImageData/st/20260102", 1, 1));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        assertEquals(SyncJobState.PARSED, lastTarget, "认领跳过后照常落 PARSED");
        assertEquals(1, repository.rows.size(), "对手行原样保留、零新写");
        assertEquals(0, repository.insertCount, "重插被跳过");
        verify(artifactRepository).markFailed(eq(100L),
                eq(java.util.Collections.singletonList("a.dcm")),
                eq(Image360PublishService.UK_CLAIMED_ERROR_CLASS));
        // v3.68 证据批：认领映射与工件终局同事务落台账（no-op 出口按 SOP 验
        // Oracle 在场、验证面按认领口径核对的持久化面）
        verify(ukClaimLedger).insertClaims(Mockito.argThat(
                (java.util.List<com.ykys.dicomparser.domain.model.UkClaimRecord> records) ->
                        records != null && records.size() == 1
                                && "sop-1".equals(records.get(0).getSopInstanceUid())
                                && Long.valueOf(100L).equals(records.get(0).getJobId())
                                && "xxx3/ImageData/st/20260101"
                                        .equals(records.get(0).getDocumentPath())
                                && "/st/20260102/a.dcm"
                                        .equals(records.get(0).getOpponentRef())));
    }

    @Test
    void ukClaimOpponentRowWithoutSourcePathStillFinalizesArtifactAndLedger() {
        // v3.69 证据批（外审 R4）：对手成功行 sourceDocumentPath 缺失（历史行
        // 形态）不改变认领事实——null 不得复用为「未认领」信号，工件终局
        // FAILED+UK_CLAIMED 与认领台账照常落库（opponent_ref 列可空）。
        // 修复前：返回 null 被调用方当「未认领」——工件悬 PENDING、台账
        // 不写，发布却照常推进 PARSED，认领文件回到 countPending 悬行
        repository.insertThrowsDuplicateKey = true;
        repository.rows.add(Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid("1.9.2").sopInstanceUid("sop-1")
                .storageId(141)
                .documentPath("xxx3/ImageData/st/20260102")
                .documentName("a.dcm")
                .transportStatus(1).parseStatus(1)
                .fileType("dcm")
                .sourceDocumentPath(null)
                .ftpCode("FTP")
                .build());
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        assertEquals(SyncJobState.PARSED, lastTarget, "认领跳过后照常落 PARSED");
        assertEquals(0, repository.insertCount, "重插被跳过");
        verify(artifactRepository).markFailed(eq(100L),
                eq(java.util.Collections.singletonList("a.dcm")),
                eq(Image360PublishService.UK_CLAIMED_ERROR_CLASS));
        // 认领映射照常落台账（opponent_ref=null 合法，仅留痕元数据）
        verify(ukClaimLedger).insertClaims(Mockito.argThat(
                (java.util.List<com.ykys.dicomparser.domain.model.UkClaimRecord> records) ->
                        records != null && records.size() == 1
                                && "sop-1".equals(records.get(0).getSopInstanceUid())
                                && Long.valueOf(100L).equals(records.get(0).getJobId())
                                && records.get(0).getOpponentRef() == null));
    }

    @Test
    void ukClaimOpponentFailureRowIsNotClaimed() {
        // 反例：域内同 SOP 行是失败行（残骸非资产）——不认领，维持类型化
        // 冲突整批回滚，工件不终局（保留 PENDING 由后续轮次处置）
        repository.insertThrowsDuplicateKey = true;
        repository.rows.add(neighborExamRow("1.9.2", "xxx3/ImageData/st/20260102", 1, -1));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        DataConflictException e = assertThrows(DataConflictException.class, () ->
                service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom),
                        publication(dicom)));

        assertTrue(e.getMessage().contains("唯一索引冲突"));
        verify(artifactRepository, never()).markFailed(anyLong(), anyList(), any());
    }

    @Test
    void ukClaimOpponentMultipleRowsIsNotClaimed() {
        // 反例（防御）：域内同 SOP 多行＝归属不明——恰 1 行门禁不满足，
        // 维持类型化冲突交人工
        repository.insertThrowsDuplicateKey = true;
        repository.rows.add(neighborExamRow("1.9.2", "xxx3/ImageData/st/20260102", 1, 1));
        repository.rows.add(neighborExamRow("1.9.3", "xxx3/ImageData/st/20260103", 1, 1));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
    }

    @Test
    void sameSeriesSopAtOtherPathPassesPreflightAndAllClaimedSeriesDoesNotPullForeignRows() {
        repository.rows.add(neighborExamRow("1.9.1", "xxx3/ImageData/st/20260102", 1, 1));
        repository.rows.add(neighborExamRow("1.9.1", "xxx3/ImageData/st/20260102", 1, 1)
                .toBuilder().sopInstanceUid("other-sop").documentName("other.dcm").build());
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        service.preflightStableBatch(job(), xxx3, snapshot(), plan(dicom));
        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));
        assertEquals(SyncJobState.PARSED, lastTarget);
        assertEquals(0, repository.insertCount + repository.repairCount + repository.absorbCount);
        verify(artifactRepository).markFailed(anyLong(), eq(Arrays.asList("a.dcm")), eq("UK_CLAIMED"));
        verify(ukClaimLedger).insertClaims(Mockito.argThat(records -> records.size() == 1));
    }

    @Test
    void failedNewPathRemnantAndSuccessfulOldSopConvergeWithoutRewritingEitherRow() {
        for (String oldSeries : Arrays.asList("1.9.1", "legacy-series")) {
            repository.rows.clear();
            Image360Record remnant = legacyDwdFailureRow("/st/20260101/a.dcm");
            Image360Record owner = neighborExamRow(oldSeries, "xxx3/ImageData/st/20260102", 1, 1);
            repository.rows.add(remnant);
            repository.rows.add(owner);
            StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
            service.preflightStableBatch(job(), xxx3, snapshot(), plan(dicom));
            service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));
            assertEquals(Arrays.asList(remnant, owner), repository.rows);
            assertEquals(0, repository.insertCount + repository.repairCount + repository.absorbCount);
            assertEquals(SyncJobState.PARSED, lastTarget);
        }
    }

    @Test
    void ukClaimDoesNotHideConflictingSuccessOrOtherSourceFailureAtPlannedPath() {
        Image360Record owner = neighborExamRow("1.9.1", "xxx3/ImageData/st/20260102", 1, 1);
        for (Image360Record collision : Arrays.asList(
                seededRow("different-sop", "a.dcm", 1, 1, "/st/20260101/a.dcm"),
                legacyDwdFailureRow("/st/20260101/a.dcm").toBuilder().ftpCode("OTHER_FTP").build(),
                legacyDwdFailureRow("/st/20260101/a.dcm").toBuilder().storageId(999).build())) {
            repository.rows.clear(); repository.rows.add(owner); repository.rows.add(collision);
            StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
            assertThrows(DataConflictException.class,
                    () -> service.preflightStableBatch(job(), xxx3, snapshot(), plan(dicom)));
            assertThrows(DataConflictException.class,
                    () -> service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
        }
        verify(artifactRepository, never()).markFailed(anyLong(), anyList(), any());
    }

    @Test
    void mixedOwnedAndClaimedSeriesStillRejectsUnexplainedForeignRows() {
        Image360Record owner = neighborExamRow("1.9.1", "xxx3/ImageData/st/20260102", 1, 1);
        repository.rows.add(owner);
        StagedFileResult claimed = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        StagedFileResult own = staged("b.dcm", "b.dcm", FileCategory.STANDARD_DICOM, "sop-2");
        service.publishStableBatch(job(), xxx3, snapshot(), plan(claimed, own), publication(claimed, own));
        assertEquals(SyncJobState.PARSED, lastTarget);
        repository.rows.add(owner.toBuilder().sopInstanceUid("unknown-sop").documentName("x.dcm").build());
        DataConflictException error = assertThrows(DataConflictException.class,
                () -> service.publishStableBatch(job(), xxx3, snapshot(), plan(claimed, own), publication(claimed, own)));
        assertTrue(error.getMessage().contains("额外成功记录"));
    }

    @Test
    void changedClaimEvidenceBeforeVerificationCannotCompleteOrFinalizeArtifacts() {
        repository.rows.add(neighborExamRow("1.9.1", "xxx3/ImageData/st/20260102", 1, 1));
        repository.beforeSecondSopLookup = () -> repository.rows.clear();
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        DataConflictException error = assertThrows(DataConflictException.class,
                () -> service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
        assertTrue(error.getMessage().contains("认领依据已变化"));
        verify(artifactRepository, never()).markFailed(anyLong(), anyList(), any());
        verify(ukClaimLedger, never()).insertClaims(anyList());
        assertNull(lastTarget);
    }

    /** 邻号检查名下的同 SOP 行（uk 认领对手面）：series/路径与计划行皆异——
     *  作用域两键查无行，只有域内 SOP 点查能命中 */
    private Image360Record neighborExamRow(String seriesUid, String documentPath,
                                           Integer transport, Integer parse) {
        return Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid(seriesUid).sopInstanceUid("sop-1")
                .storageId(141)
                .documentPath(documentPath)
                .documentName("a.dcm")
                .transportStatus(transport).parseStatus(parse)
                .fileType("dcm")
                .sourceDocumentPath(documentPath.replace("xxx3/ImageData", "") + "/a.dcm")
                .ftpCode("FTP")
                .build();
    }

    @Test
    void planWithoutFinalPathForGatedFileIsContractViolation() {
        StagedFileResult bad = new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("ftp1", "st/x"),
                        new TreeSet<String>(Arrays.asList("1.9.1")), "/st", 1L, null, null,
                        false),
                FileCategory.STANDARD_DICOM, true, true, null, null, 1L, "abc",
                null, null, null, series());
        assertThrows(com.ykys.dicomparser.contract.ContractViolationException.class,
                () -> service.publishStableBatch(
                        job(), xxx3, snapshot(), plan(bad), publication(bad)));
    }

    @Test
    void publicationMustCorrelateWithPlan() {
        StagedFileResult a = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        StagedFileResult b = staged("b.dcm", "b.dcm", FileCategory.STANDARD_DICOM, "sop-2");
        assertThrows(com.ykys.dicomparser.contract.ContractViolationException.class,
                () -> service.publishStableBatch(
                        job(), xxx3, snapshot(), plan(a, b), publication(a)));
    }

    // ==================== 血缘持久化（4.7，PR-V4）====================

    @Test
    void publishPersistsAggregatedStudyTagsBeforeCas() {
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM,
                "sop-1", study("P-1", "ACC-1"));

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        ArgumentCaptor<ParsedStudyMetadata> captor =
                ArgumentCaptor.forClass(ParsedStudyMetadata.class);
        verify(jobRepository).updateStudyMetadata(anyLong(), any(), captor.capture());
        assertEquals("P-1", captor.getValue().getPatientId());
        assertEquals("ACC-1", captor.getValue().getAccessionNumber());
        verify(seriesRepository).upsertBatch(anyLong(), anyList());
    }

    @Test
    void studyTagsAggregateFirstNonNullAcrossFiles() {
        StagedFileResult first = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM,
                "sop-1", study("P-1", null));
        StagedFileResult second = staged("b.dcm", "b.dcm", FileCategory.STANDARD_DICOM,
                "sop-2", study(null, "ACC-2"));

        service.publishStableBatch(job(), xxx3, snapshot(), plan(first, second),
                publication(first, second));

        ArgumentCaptor<ParsedStudyMetadata> captor =
                ArgumentCaptor.forClass(ParsedStudyMetadata.class);
        verify(jobRepository).updateStudyMetadata(anyLong(), any(), captor.capture());
        assertEquals("P-1", captor.getValue().getPatientId(), "null 不覆盖既有值");
        assertEquals("ACC-2", captor.getValue().getAccessionNumber(), "后文件可补齐缺失字段");
    }

    @Test
    void conflictingStudyTagsKeepFirstValueAndStillPublish() {
        // 2026-09-28 QUAR 裁决批旧链对齐：原冲突即抛 DataConflictException 整批回滚
        //（xxx5 设备字段漂移 370 笔影像被挡在发布事务外零行落库），现首见保留
        // WARN 观测、照常发布——检查身份判据在 Study UID 不在这些字段
        StagedFileResult first = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM,
                "sop-1", study("P-1", "ACC-1"));
        StagedFileResult second = staged("b.dcm", "b.dcm", FileCategory.STANDARD_DICOM,
                "sop-2", study("P-2", null));

        service.publishStableBatch(job(), xxx3, snapshot(), plan(first, second),
                publication(first, second));

        ArgumentCaptor<ParsedStudyMetadata> captor =
                ArgumentCaptor.forClass(ParsedStudyMetadata.class);
        verify(jobRepository).updateStudyMetadata(anyLong(), any(), captor.capture());
        assertEquals("P-1", captor.getValue().getPatientId(), "冲突首见保留：不整批回滚");
        assertEquals("ACC-1", captor.getValue().getAccessionNumber());
        verify(jobRepository).compareAndSetState(anyLong(), any(SyncJobState.class),
                any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void studyWriteFencingRollsBackBeforeCas() {
        studyWriteResult = false;
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM,
                "sop-1", study("P-1", "ACC-1"));

        assertThrows(ClaimLostException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)),
                "检查级元数据写入令牌被接管：整体回滚，不推进 CAS");
        verify(jobRepository, never()).compareAndSetState(anyLong(),
                any(SyncJobState.class), any(SyncJobState.class), any(), any(), anyBoolean());
        verify(seriesRepository, never()).upsertBatch(anyLong(), anyList());
    }

    @Test
    void attachmentOnlyBatchWritesSeriesRowsWithNullStudyPayload() {
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.publishStableBatch(job(), xxx3, snapshot(), plan(jpg), publication(jpg));

        // 纯附件批无检查级载荷：null 直通（不算失败），但归属 Series 照常落 sync_series
        verify(jobRepository).updateStudyMetadata(anyLong(), any(), any());
        ArgumentCaptor<List<ParsedSeriesMetadata>> captor =
                ArgumentCaptor.forClass((Class) List.class);
        verify(seriesRepository).upsertBatch(anyLong(), captor.capture());
        assertEquals(1, captor.getValue().size());
        assertEquals("1.9.1", captor.getValue().get(0).getSeriesInstanceUid());
    }

    // ==================== 预检 ====================

    @Test
    void preflightDetectsConflictWithoutWriting() {
        repository.rows.add(seededRow("sop-1", "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        repository.rows.add(seededRow("sop-2", "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.preflightStableBatch(
                job(), xxx3, snapshot(), plan(dicom)));
        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.repairCount);
    }

    @Test
    void preflightPassesOnConsistentExistingRow() {
        repository.rows.add(seededRow("sop-1", "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        service.preflightStableBatch(job(), xxx3, snapshot(), plan(dicom));
        assertEquals(0, repository.insertCount, "预检只读，不修复不插入");
    }

    @Test
    void preflightPassesOverOwnNullSopFailureRow() {
        // 断点续传预检：自家失败行不再被误判"归属不一致"而永久停 0
        repository.rows.add(seededRow(null, "a.dcm", -1, null, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        service.preflightStableBatch(job(), xxx3, snapshot(), plan(dicom));
        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.repairCount, "预检只读，修复留给发布事务");
    }

    // ==================== 旧链失败残骸吸收（2026-09-24 换包批 B#2） ====================

    @Test
    void publishAbsorbsLegacyFailureRowWithDwdSeries() {
        // 旧链失败残骸：sop 空、series 携 DWD 归属（与文件真值不同）——
        // 五重身份钉死同一物理文件后整行覆写重归属，不再判冲突
        repository.rows.add(legacyDwdFailureRow("/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        assertEquals(1, repository.absorbCount);
        assertEquals(0, repository.insertCount, "吸收不产生新行");
        Image360Record absorbed = repository.rows.get(0);
        assertEquals("1.9.1", absorbed.getSeriesInstanceUid(), "series 按文件真值归属重写");
        assertEquals("sop-1", absorbed.getSopInstanceUid());
        assertTrue(absorbed.isSuccessRow(), "吸收后为成功行");
        assertEquals("/st/20260101/a.dcm", absorbed.getSourceDocumentPath(), "来源路径保留");
        assertEquals(SyncJobState.PARSED, lastTarget, "吸收后批次正常交接");
    }

    @Test
    void preflightPassesOverAbsorbableLegacyFailureRow() {
        // 预检同判据放行（只读）；吸收发生在发布事务
        repository.rows.add(legacyDwdFailureRow("/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        service.preflightStableBatch(job(), xxx3, snapshot(), plan(dicom));
        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.repairCount);
        assertEquals(0, repository.absorbCount, "预检只读，吸收留给发布事务");
    }

    @Test
    void legacyFailureRowWithDifferentSourceStillConflicts() {
        // 吸收五重身份之一（来源 FTP 路径）不同=不同物理文件，不得吸收
        repository.rows.add(legacyDwdFailureRow("/other/source/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
        assertEquals(0, repository.absorbCount);
    }

    @Test
    void absorbAffectingZeroRowsIsConflict() {
        repository.rows.add(legacyDwdFailureRow("/st/20260101/a.dcm"));
        repository.absorbReturnOverride = 0;
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
    }

    @Test
    void nullSopSuccessRowUnderPathNeverAbsorbedOrRepaired() {
        // 边界钉：成功行（1/1）即使 sop 为空也不在吸收面（吸收要求失败边界行）
        repository.rows.add(seededRow(null, "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
        assertEquals(0, repository.absorbCount);
    }

    // ==================== 吸收 sop 等值扩展（2026-09-29，xxx5 陈年 36＋新鲜 41） ====================

    @Test
    void publishAbsorbsLegacyFailureRowWithNonNullMatchingSop() {
        // sop 等值形态：老链 dcm 失败行 SOP=文件名去扩展名，与解析真值相等
        // ——五重身份＋sop 自证后吸收重归属，不再判冲突
        repository.rows.add(legacySopFailureRow("/st/20260101/sop-1.dcm",
                "sop-1.dcm", "sop-1"));
        StagedFileResult dicom = staged("sop-1.dcm", "sop-1.dcm",
                FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom), publication(dicom));

        assertEquals(1, repository.absorbCount);
        assertEquals(0, repository.insertCount, "吸收不产生新行");
        Image360Record absorbed = repository.rows.get(0);
        assertEquals("1.9.1", absorbed.getSeriesInstanceUid(), "series 按文件真值归属重写");
        assertEquals("sop-1", absorbed.getSopInstanceUid(), "sop 等值时覆写无操作");
        assertTrue(absorbed.isSuccessRow(), "吸收后为成功行");
        assertEquals(SyncJobState.PARSED, lastTarget, "吸收后批次正常交接");
    }

    @Test
    void preflightPassesOverAbsorbableLegacySopFailureRow() {
        // 预检同判据放行（只读）；吸收发生在发布事务
        repository.rows.add(legacySopFailureRow("/st/20260101/sop-1.dcm",
                "sop-1.dcm", "sop-1"));
        StagedFileResult dicom = staged("sop-1.dcm", "sop-1.dcm",
                FileCategory.STANDARD_DICOM, "sop-1");
        service.preflightStableBatch(job(), xxx3, snapshot(), plan(dicom));
        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.repairCount);
        assertEquals(0, repository.absorbCount, "预检只读，吸收留给发布事务");
    }

    @Test
    void legacySopFailureRowWithDifferentNonNullSopStillConflicts() {
        // 非空且不同的 sop=同路径不同内容（D01 口径），不吸收不修复，冲突
        repository.rows.add(legacySopFailureRow("/st/20260101/sop-1.dcm",
                "sop-1.dcm", "sop-9"));
        StagedFileResult dicom = staged("sop-1.dcm", "sop-1.dcm",
                FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
        assertEquals(0, repository.absorbCount);
    }

    // ==================== keep-old dcm（2026-10 keep-old 扩展批：两拦笔/formY/R3 复活面） ====================

    private Image360Record legacyDcmSuccessRow(String seriesUid, String docName, String sop,
                                               String fileType) {
        return Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid(seriesUid).sopInstanceUid(sop)
                .storageId(141)
                .documentPath("xxx3/ImageData/st/20260101")
                .documentName(docName)
                .transportStatus(1).parseStatus(1)
                .fileType(fileType)
                .sourceDocumentPath("/st/20260101/" + docName)
                .ftpCode("FTP")
                .build();
    }

    @Test
    void publishKeepsLegacyDcmSuccessRowForTransformHospital() {
        // ① keep-old dcm：旧链已抽成功（1/1、sop 相等、六重身份钉死同一物理
        // 文件）、series 豁免——不覆写不重归属；发布后集合校验同判据认 kept
        // 行，extra-success 归因按 T 键查询对挂 L 键的 kept 行天然不可见
        repository.rows.add(legacyDcmSuccessRow("1.9.933", "a.dcm", "sop-1", "dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3WithSeriesTransform(), snapshot(),
                plan(dicom), publication(dicom));

        assertEquals(0, repository.insertCount, "成功行保留不插入");
        assertEquals(0, repository.repairCount);
        assertEquals(0, repository.absorbCount);
        assertEquals("1.9.933", repository.rows.get(0).getSeriesInstanceUid(),
                "kept 行原样保留（series 豁免）");
        assertEquals(SyncJobState.PARSED, lastTarget, "保留后批次正常交接");
    }

    @Test
    void keepOldDcmKeptPlusNewFileInSameBatch() {
        // 两拦笔 kept-N＋新-1 形态：同批 a.dcm 撞旧链成功行保留、b.dcm 全新
        // 插入真值键——一个批次内两种落点并存
        repository.rows.add(legacyDcmSuccessRow("1.9.933", "a.dcm", "sop-1", "dcm"));
        StagedFileResult kept = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        StagedFileResult fresh = staged("b.dcm", "b.dcm", FileCategory.STANDARD_DICOM, "sop-2");

        service.publishStableBatch(job(), xxx3WithSeriesTransform(), snapshot(),
                plan(kept, fresh), publication(kept, fresh));

        assertEquals(1, repository.insertCount, "b.dcm 正常插入");
        assertEquals(2, repository.rows.size());
        assertEquals("1.9.1", repository.rows.get(1).getSeriesInstanceUid(), "新行写真值键");
        assertEquals(SyncJobState.PARSED, lastTarget);
    }

    @Test
    void legacyDcmSuccessRowWithoutTransformStillConflicts() {
        // 未配变换院不准入（族⑤语义不动）：series 分歧无法推导字面桶，硬冲突
        repository.rows.add(legacyDcmSuccessRow("1.9.933", "a.dcm", "sop-1", "dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
    }

    @Test
    void legacyDcmSuccessRowSopMismatchStillConflicts() {
        // 两侧 sop 非空且不等＝同路径不同内容（D01 口径），文件身份未自证不保留
        repository.rows.add(legacyDcmSuccessRow("1.9.933", "a.dcm", "sop-9", "dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3WithSeriesTransform(), snapshot(), plan(dicom), publication(dicom)));
        assertEquals(0, repository.insertCount);
    }

    @Test
    void numericTailFileTypeLegacyDcmSuccessRowStillKept() {
        // fileType 不入身份：无扩展名 DICOM 老行 file_type 显形为数字尾段，
        // 按扩展名收紧会把可保留资产误判冲突（census 铁律不裸判 file_type）
        repository.rows.add(legacyDcmSuccessRow("1.9.933", "a.dcm", "sop-1", "20260101120000"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3WithSeriesTransform(), snapshot(),
                plan(dicom), publication(dicom));

        assertEquals(0, repository.insertCount, "数字尾 file_type 不影响保留判定");
        assertEquals("1.9.933", repository.rows.get(0).getSeriesInstanceUid());
        assertEquals(SyncJobState.PARSED, lastTarget);
    }

    @Test
    void legacyDcmFailureRowNotKeptAndStillAbsorbs() {
        // 失败行不入保留面（keep 要求成功行）：变换院 sop 等值失败残骸照旧走
        // 吸收重归属——keep 分支在 absorb 之前，谓词不命中自然落到吸收
        repository.rows.add(legacySopFailureRow("/st/20260101/sop-1.dcm", "sop-1.dcm", "sop-1"));
        StagedFileResult dicom = staged("sop-1.dcm", "sop-1.dcm",
                FileCategory.STANDARD_DICOM, "sop-1");

        service.publishStableBatch(job(), xxx3WithSeriesTransform(), snapshot(),
                plan(dicom), publication(dicom));

        assertEquals(1, repository.absorbCount, "失败行按 sop 等值吸收（非保留）");
        assertEquals(0, repository.insertCount);
    }

    @Test
    void preflightPassesOverKeepableLegacyDcmSuccessRow() {
        // 预检三落点同判据：只读放行，保留发生在发布事务
        repository.rows.add(legacyDcmSuccessRow("1.9.933", "a.dcm", "sop-1", "dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        service.preflightStableBatch(job(), xxx3WithSeriesTransform(), snapshot(), plan(dicom));

        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.absorbCount);
    }

    @Test
    void unrelatedLegacySeriesIsRejectedBeforeHandoffInsteadOfWaitingForever() {
        Image360Record old = legacyDcmSuccessRow("1.8.777", "a.dcm", "sop-1", "dcm");
        repository.rows.add(old);
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        assertThrows(DataConflictException.class, () -> service.preflightStableBatch(
                job(), xxx3WithSeriesTransform(), snapshot(), plan(dicom)));
        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3WithSeriesTransform(), snapshot(), plan(dicom), publication(dicom)));
        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.repairCount);
        assertEquals(0, repository.absorbCount);
        org.junit.jupiter.api.Assertions.assertNotEquals(SyncJobState.PARSED, lastTarget);
        org.junit.jupiter.api.Assertions.assertSame(old, repository.rows.get(0));
    }

    // ==================== 附件双分支（2026-09-29 族⑥代码批，jpg 332 笔） ====================

    /** 老链附件行夹具：series 携写侧变换/合成归属（≠计划归属），sop 恒空 */
    private Image360Record legacyAttachmentRow(String seriesUid, Integer transport,
                                               Integer parse) {
        return legacyAttachmentRow(seriesUid, transport, parse, "jpg");
    }

    /** 同上，file_type 可变（老链无扩展名 DICOM 在该列显形为数字尾段） */
    private Image360Record legacyAttachmentRow(String seriesUid, Integer transport,
                                               Integer parse, String fileType) {
        return Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid(seriesUid).sopInstanceUid(null)
                .storageId(141)
                .documentPath("xxx3/ImageData/st/20260101")
                .documentName("w.jpg")
                .transportStatus(transport).parseStatus(parse)
                .fileType(fileType)
                .sourceDocumentPath("/st/20260101/w.jpg")
                .ftpCode("FTP")
                .build();
    }

    /** 配了 Series 段 3 变换（933）的院档：附件 series 落库前套同一变换 */
    private HospitalProfile xxx3WithSeriesTransform() {
        return HospitalProfile.builder()
                .hospitalCode("xxx3").domainId("dom-test")
                .finalRoot("/data/xxx3/ImageData").storageId(141)
                .transform(HospitalProfile.TransformSettings.builder()
                        .patientIdPrefix("C").accessionPrefix("C")
                        .studyUidSegment3("936").seriesUidSegment3("933")
                        .build())
                .build();
    }

    @Test
    void publishAbsorbsLegacyAttachmentMarkerRow() {
        // 形态 A（老链「已见未抽」标记行 -1/NULL）：旧 repair/absorb 谓词要求
        // expected.sop 非空、附件结构性无 SOP 恒不可达——附件分支吸收重归属
        repository.rows.add(legacyAttachmentRow("1.2.933.888.1777345145.4", -1, null));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.publishStableBatch(job(), xxx3, snapshot(), plan(jpg), publication(jpg));

        assertEquals(1, repository.absorbAttachmentCount);
        assertEquals(0, repository.insertCount, "吸收不产生新行");
        Image360Record absorbed = repository.rows.get(0);
        assertEquals("1.9.1", absorbed.getSeriesInstanceUid(), "series 按计划归属重写（未配变换=真值）");
        assertTrue(absorbed.isSuccessRow(), "标记行吸收后为成功行");
        assertEquals(SyncJobState.PARSED, lastTarget, "吸收后批次正常交接");
    }

    @Test
    void publishAbsorbsLegacyAttachmentParseFailureRow() {
        // 形态 A 变体（近期失败行 1/-1）：同分支吸收
        repository.rows.add(legacyAttachmentRow("1.2.933.888.1777345145.4", 1, -1));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.publishStableBatch(job(), xxx3, snapshot(), plan(jpg), publication(jpg));

        assertEquals(1, repository.absorbAttachmentCount);
        assertTrue(repository.rows.get(0).isSuccessRow());
    }

    @Test
    void publishKeepsLegacyAttachmentSuccessRow() {
        // 形态 B（老链已抽成功 1/1，文件已在存储位）：keep-old 不写不删不改，
        // series 豁免；verifyPublishedSet 同判据认可 kept 行（否则集合校验炸）
        repository.rows.add(legacyAttachmentRow("1.2.933.888.1777345145.4", 1, 1));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.publishStableBatch(job(), xxx3, snapshot(), plan(jpg), publication(jpg));

        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.absorbAttachmentCount, "成功行不吸收不覆写");
        assertEquals("1.2.933.888.1777345145.4",
                repository.rows.get(0).getSeriesInstanceUid(), "kept 行原样保留");
        assertEquals(SyncJobState.PARSED, lastTarget, "保留后批次正常交接");
    }

    @Test
    void keptAttachmentRowInvisibleToExtraSuccessCheckAlongsideDicom() {
        // kept 附件行 series 在计划系列之外：verifyNoExtraSuccessRows 只遍历
        // 计划系列，kept 行构造上不可见；同批 DICOM 正常插入不受影响
        repository.rows.add(legacyAttachmentRow("1.2.933.888.1777345145.4", 1, 1));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.publishStableBatch(job(), xxx3, snapshot(), plan(dicom, jpg),
                publication(dicom, jpg));

        assertEquals(1, repository.insertCount, "DICOM 正常插入");
        assertEquals(2, repository.rows.size());
        assertEquals(SyncJobState.PARSED, lastTarget);
    }

    @Test
    void sharedSiblingSuccessRowAttributedNotConflict() {
        // 2026-10-13 共享目录贯通：同一 Study 两目录先后发布，姊妹目录的
        // 同 Series 成功行（检查根前缀外）按 bind/link 关联归因放行，不再
        // DataConflict 整批回滚——归因只放行不并账（各目录行原样保留）
        SyncJob job = job();
        job.setStudyInstanceUid("1.2.3");
        repository.rows.add(seededRow("sop-x", "x.dcm", 1, 1, "/st/20260102/x.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        com.ykys.dicomparser.mapper.ImageIdentityMapper identities =
                Mockito.mock(com.ykys.dicomparser.mapper.ImageIdentityMapper.class);
        SyncJob sibling = new SyncJob();
        sibling.setId(101L);
        sibling.setHospitalCode("xxx3");
        sibling.setRemoteStudyRoot("st/20260102");
        when(identities.findStudyDirectories("xxx3", "1.2.3"))
                .thenReturn(java.util.Collections.singletonList(sibling));
        org.springframework.test.util.ReflectionTestUtils.setField(service,
                "sharedStudyDirectories",
                new com.ykys.dicomparser.application.download.SharedStudyDirectoryService(
                        identities, Mockito.mock(com.ykys.dicomparser.port.SyncEventRepository.class)));

        service.publishStableBatch(job, xxx3, snapshot(), plan(dicom), publication(dicom));

        assertEquals(1, repository.insertCount, "姊妹目录行归因放行后本批正常插入");
        assertEquals(2, repository.rows.size(), "姊妹目录行原样保留不并账");
        assertEquals(SyncJobState.PARSED, lastTarget);
    }

    @Test
    void foreignSuccessRowWithoutSharedRelationStillConflicts() {
        // 负面控制：前缀外成功行无 bind/link 关联（本检查未绑 Study）＝真
        // 跨目录污染，冲突整批回滚维持
        repository.rows.add(seededRow("sop-x", "x.dcm", 1, 1, "/st/20260102/x.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
    }

    @Test
    void attachmentSeriesWrittenAsTransformLiteralForConfiguredHospital() {
        // 旧链 image360 落写侧变换字面空间（Series 段3→933）：本链附件行同口径
        // 写加工值（复用 Oracle 写侧变换同一规则源）；DICOM 行不在此列恒写真值
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.publishStableBatch(job(), xxx3WithSeriesTransform(), snapshot(),
                plan(dicom, jpg), publication(dicom, jpg));

        Image360Record dicomRow = repository.rows.get(0);
        Image360Record jpgRow = repository.rows.get(1);
        assertEquals("1.9.1", dicomRow.getSeriesInstanceUid(), "DICOM 行恒写真值");
        assertEquals("1.9.933", jpgRow.getSeriesInstanceUid(), "附件行写变换字面（段3→933）");
    }

    @Test
    void transformedAttachmentLiteralPassesIdenticallyAgainstLegacyRow() {
        // 归属一致＋同侧字面：加工值与老链成功行 series 重合 → keep-old 谓词
        // 承接同系列幂等（series 豁免下必命中）——不写不吸收不修复
        repository.rows.add(legacyAttachmentRow("1.9.933", 1, 1));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.publishStableBatch(job(), xxx3WithSeriesTransform(), snapshot(),
                plan(jpg), publication(jpg));

        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.absorbAttachmentCount, "幂等复用无分支动作");
        assertEquals(0, repository.repairCount, "同系列幂等不得绕到受限修复");
        assertEquals("1.9.933", repository.rows.get(0).getSeriesInstanceUid());
    }

    @Test
    void unknownStateAttachmentRowStillConflicts() {
        // 0/0 未识别状态不命中明确失败态谓词：保守保持硬冲突（PF765-3）
        repository.rows.add(legacyAttachmentRow("1.2.933.888.1777345145.4", 0, 0));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(jpg), publication(jpg)));
        assertEquals(0, repository.absorbAttachmentCount);
        verify(jobRepository, never()).compareAndSetState(anyLong(),
                any(SyncJobState.class), any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void transportOnlyUnknownStateAttachmentRowStillConflicts() {
        // 1/NULL 同为未识别状态：不借附件规则放行
        repository.rows.add(legacyAttachmentRow("1.2.933.888.1777345145.4", 1, null));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(jpg), publication(jpg)));
    }

    @Test
    void attachmentAbsorbRejectsFtpMismatch() {
        // 身份列之一不符（来源 FTP 码）＝不同物理文件，不得吸收
        Image360Record otherFtp = Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid("1.2.933.888.4")
                .sopInstanceUid(null).storageId(141)
                .documentPath("xxx3/ImageData/st/20260101").documentName("w.jpg")
                .transportStatus(-1).parseStatus(null).fileType("jpg")
                .sourceDocumentPath("/st/20260101/w.jpg").ftpCode("OTHER_FTP")
                .build();
        repository.rows.add(otherFtp);
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(jpg), publication(jpg)));
        assertEquals(0, repository.absorbAttachmentCount);
    }

    @Test
    void attachmentAbsorbRejectsFileTypeMismatch() {
        // file_type 是身份之一：同路径旧行 file_type 与 expected 不等
        //（老链无扩展名 DICOM 在该列显形为数字尾段）＝身份不符，不得吸收
        Image360Record digitTailRow = Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid("1.2.933.888.4")
                .sopInstanceUid(null).storageId(141)
                .documentPath("xxx3/ImageData/st/20260101").documentName("w.jpg")
                .transportStatus(-1).parseStatus(null).fileType("001")
                .sourceDocumentPath("/st/20260101/w.jpg").ftpCode("FTP")
                .build();
        repository.rows.add(digitTailRow);
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(jpg), publication(jpg)));
        assertEquals(0, repository.absorbAttachmentCount);
    }

    @Test
    void keepOldRequiresNullSopOnExistingRow() {
        // 旧行 sop 非空＝不是附件形态：keep-old 谓词不命中，保持冲突
        repository.rows.add(Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid("1.2.933.888.4")
                .sopInstanceUid("sop-x").storageId(141)
                .documentPath("xxx3/ImageData/st/20260101").documentName("w.jpg")
                .transportStatus(1).parseStatus(1).fileType("jpg")
                .sourceDocumentPath("/st/20260101/w.jpg").ftpCode("FTP")
                .build());
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(jpg), publication(jpg)));
        assertEquals(0, repository.absorbAttachmentCount);
    }

    @Test
    void dicomExpectedAgainstLegacySuccessRowStillConflicts() {
        // 族⑤语义不动（form Y 形态照旧硬冲突留裁决轨）：DICOM expected 撞
        // 旧链成功行（series 不同、sop 空）——attachment 标志只在附件计划行，
        // DICOM 侧三旧谓词全死保持冲突
        repository.rows.add(Image360Record.builder()
                .domainId("dom-test").seriesInstanceUid("1.2.933.888.4")
                .sopInstanceUid(null).storageId(141)
                .documentPath("xxx3/ImageData/st/20260101").documentName("a.dcm")
                .transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath("/st/20260101/a.dcm").ftpCode("FTP")
                .build());
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(dicom), publication(dicom)));
        assertEquals(0, repository.absorbAttachmentCount);
        assertEquals(0, repository.absorbCount);
    }

    @Test
    void attachmentAbsorbZeroRowsConvergesWhenRowBecameSuccess() {
        // PF765-3 并发窗：Java 读校验时是失败行、UPDATE 时点旧行已被老链转成功
        // ——影响 0 行后重读分类，同来源成功附件转保留，不强行覆盖
        repository.rows.add(legacyAttachmentRow("1.2.933.888.4", 1, -1));
        repository.absorbAttachmentReturnOverride = 0;
        repository.onAbsorbAttachmentMiss = () -> repository.rows.set(0,
                legacyAttachmentRow("1.2.933.888.4", 1, 1));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.publishStableBatch(job(), xxx3, snapshot(), plan(jpg), publication(jpg));

        assertEquals(1, repository.absorbAttachmentCount);
        assertEquals(SyncJobState.PARSED, lastTarget, "窗口收敛转保留，批次正常交接");
    }

    @Test
    void attachmentAbsorbZeroRowsStillFailingIsConflict() {
        // 影响行数异常且重读仍非可保留形态：响亮失败，不强行覆盖
        repository.rows.add(legacyAttachmentRow("1.2.933.888.4", 1, -1));
        repository.absorbAttachmentReturnOverride = 0;
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3, snapshot(), plan(jpg), publication(jpg)));
    }

    @Test
    void preflightPassesOverAbsorbableAttachmentMarkerRow() {
        // 预检同判据放行（只读）：765 族的产点在 assertSingleConsistentRow
        repository.rows.add(legacyAttachmentRow("1.2.933.888.1777345145.4", -1, null));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.preflightStableBatch(job(), xxx3, snapshot(), plan(jpg));

        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.absorbAttachmentCount, "预检只读，吸收留给发布事务");
    }

    @Test
    void preflightPassesOverKeepableAttachmentSuccessRow() {
        repository.rows.add(legacyAttachmentRow("1.2.933.888.1777345145.4", 1, 1));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.preflightStableBatch(job(), xxx3, snapshot(), plan(jpg));

        assertEquals(0, repository.insertCount);
    }

    @Test
    void preflightStillConflictsOnUnknownStateAttachmentRow() {
        repository.rows.add(legacyAttachmentRow("1.2.933.888.4", 0, 0));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.preflightStableBatch(
                job(), xxx3, snapshot(), plan(jpg)));
    }

    // ==================== 附件准入前置（20260929 外审 C25-2：同系列字面不绕过附件判据） ====================

    @Test
    void sameTransformedSeriesUnknownStateRowStillConflicts() {
        // 附件 series 写变换字面后与旧行字面重合（identityEquals 可命中）：
        // 0/0 未识别态仍保守硬冲突，不得被旧修复 SQL 洗成成功
        repository.rows.add(legacyAttachmentRow("1.9.933", 0, 0));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3WithSeriesTransform(), snapshot(), plan(jpg), publication(jpg)));
        assertEquals(0, repository.repairCount, "未识别态不得走受限修复");
        assertEquals(0, repository.absorbAttachmentCount);
    }

    @Test
    void sameTransformedSeriesTransportOnlyRowStillConflicts() {
        // 1/NULL 同为未识别状态：identityEquals 命中也不放行
        repository.rows.add(legacyAttachmentRow("1.9.933", 1, null));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3WithSeriesTransform(), snapshot(), plan(jpg), publication(jpg)));
        assertEquals(0, repository.repairCount);
    }

    @Test
    void sameTransformedSeriesFileTypeMismatchStillConflicts() {
        // 同系列成功行但 file_type 不符（老链无扩展名 DICOM 在该列显形为
        // 数字尾段）：类型不符不得借 identityEquals 静默放行零写入保过
        repository.rows.add(legacyAttachmentRow("1.9.933", 1, 1, "001"));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(), xxx3WithSeriesTransform(), snapshot(), plan(jpg), publication(jpg)));
        assertEquals(0, repository.repairCount);
        assertEquals(0, repository.insertCount, "类型不符不得静默放行");
    }

    @Test
    void sameTransformedSeriesMarkerRowAbsorbedViaAttachmentSql() {
        // 同系列明确失败行：走带写点守卫的专用吸收——repairExisting 旧 SQL
        // 无 ftp/storage/file_type 守卫，不得承接附件面
        repository.rows.add(legacyAttachmentRow("1.9.933", -1, null));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.publishStableBatch(job(), xxx3WithSeriesTransform(), snapshot(),
                plan(jpg), publication(jpg));

        assertEquals(1, repository.absorbAttachmentCount, "同系列失败行走专用吸收");
        assertEquals(0, repository.repairCount, "不得绕到旧修复 SQL");
        assertTrue(repository.rows.get(0).isSuccessRow(), "吸收覆写为成功行");
        assertEquals(SyncJobState.PARSED, lastTarget);
    }

    @Test
    void sameTransformedSeriesUnknownStatePreflightConflicts() {
        // 预检同口径：identityEquals 快捷判据在附件面失效，0/0 照旧冲突
        repository.rows.add(legacyAttachmentRow("1.9.933", 0, 0));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.preflightStableBatch(
                job(), xxx3WithSeriesTransform(), snapshot(), plan(jpg)));
    }

    @Test
    void sameTransformedSeriesFileTypeMismatchPreflightConflicts() {
        repository.rows.add(legacyAttachmentRow("1.9.933", 1, 1, "001"));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        assertThrows(DataConflictException.class, () -> service.preflightStableBatch(
                job(), xxx3WithSeriesTransform(), snapshot(), plan(jpg)));
    }

    @Test
    void attachmentFailureRowNeverRewritesExistingRow() {
        // 失败行写入路径同口径：附件失败行 identityEquals 命中同系列旧行
        //（含 0/0 未识别态）只告警不改写——repairExisting 无附件身份守卫
        repository.rows.add(legacyAttachmentRow("1.9.933", 0, 0));
        StagedFileResult jpg = staged("w.jpg", "w.jpg", FileCategory.IMAGE_ATTACHMENT, null);

        service.recordParseFailure(jpg, xxx3WithSeriesTransform());

        assertEquals(0, repository.repairCount, "附件失败行不改写既有行");
        assertEquals(0, repository.insertCount);
        assertEquals(Integer.valueOf(0), repository.rows.get(0).getTransportStatus(),
                "旧行原样保留");
    }

    // ==================== 最终路径成功行反查（B#3 门禁） ====================

    @Test
    void hasSuccessRowUnderPathTrueForSuccessRow() {
        repository.rows.add(seededRow("sop-1", "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        assertTrue(service.hasSuccessRowUnderPath(dicom, xxx3));
    }

    @Test
    void hasSuccessRowUnderPathFalseForFailureRowOnly() {
        // 失败残骸行不构成认领：残骸吸收门禁看的是成功行
        repository.rows.add(legacyDwdFailureRow("/st/20260101/a.dcm"));
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        assertFalse(service.hasSuccessRowUnderPath(dicom, xxx3));
    }

    @Test
    void hasSuccessRowUnderPathFalseWhenEmpty() {
        StagedFileResult dicom = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, "sop-1");
        assertFalse(service.hasSuccessRowUnderPath(dicom, xxx3));
    }

    @Test
    void hasSuccessRowForSopFollowsLibraryEvidence() {
        // 归属冲突证据分拆（2026-10-13）：域内 SOP 成功行=有主，失败残骸/
        // 查空=无主——工件终局类据此分 ATTRIBUTION_CONFLICT / UNATTRIBUTED
        repository.rows.add(seededRow("sop-9", "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        repository.rows.add(seededRow("sop-f", "b.dcm", -1, null, "/st/20260101/b.dcm"));

        assertTrue(service.hasSuccessRowForSop("dom-test", "sop-9"));
        assertFalse(service.hasSuccessRowForSop("dom-test", "sop-f"), "失败残骸行不构成在库证据");
        assertFalse(service.hasSuccessRowForSop("dom-test", "sop-none"), "查空=无主");
    }

    @Test
    void hasSuccessRowUnderPathTreatsIncompleteIdentityAsClaimed() {
        // 成功记录身份不完整=无法证明无主，按有主处理不吸收（保守面）
        StagedFileResult bad = new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("ftp1", "st/x"),
                        new TreeSet<String>(Arrays.asList("1.9.1")), "/st", 1L, null, null,
                        false),
                FileCategory.STANDARD_DICOM, true, true, null, null, 1L, "abc",
                null, null, null, null);
        assertTrue(service.hasSuccessRowUnderPath(bad, xxx3));
    }

    // ==================== 失败边界 ====================

    @Test
    void recordTransportFailureInsertsMinusOneRowOnly() {
        StagedFileResult failed = staged("a.dcm.pk", "a.dcm",
                FileCategory.COMPRESSED_DICOM, null);
        service.recordTransportFailure(failed, xxx3);
        assertEquals(1, repository.rows.size());
        assertEquals(Integer.valueOf(-1), repository.rows.get(0).getTransportStatus());
        assertNull(repository.rows.get(0).getParseStatus());
        // 失败边界绝不改台账状态
        verify(jobRepository, never()).compareAndSetState(anyLong(),
                any(SyncJobState.class), any(SyncJobState.class), any(), any(), anyBoolean());
    }

    @Test
    void recordParseFailureWritesOneMinusOne() {
        StagedFileResult failed = staged("a.dcm", "a.dcm", FileCategory.STANDARD_DICOM, null);
        service.recordParseFailure(failed, xxx3);
        assertEquals(Integer.valueOf(1), repository.rows.get(0).getTransportStatus());
        assertEquals(Integer.valueOf(-1), repository.rows.get(0).getParseStatus());
    }

    @Test
    void failureBoundarySkipsWhenIdentityIncomplete() {
        StagedFileResult noSeries = new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("ftp1", "st/x.dcm"),
                        new TreeSet<String>(Arrays.asList("1.9.1")), "/st", 1L, null, null,
                        false),
                FileCategory.STANDARD_DICOM, false, false, null, null, 0L, null,
                null, null, null, null);
        service.recordTransportFailure(noSeries, xxx3);
        service.recordParseFailure(noSeries, xxx3);
        assertEquals(0, repository.rows.size(), "不制造匿名失败行（6.9）");
    }

    @Test
    void failureBoundaryNeverDegradesSuccessRow() {
        repository.rows.add(seededRow(null, "a.dcm", 1, 1, "/st/20260101/a.dcm"));
        StagedFileResult failed = staged("a.dcm", "a.dcm",
                FileCategory.STANDARD_DICOM, null);
        service.recordTransportFailure(failed, xxx3);
        assertTrue(repository.rows.get(0).isSuccessRow(), "已成功行不回退");
        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.repairCount);
    }

    @Test
    void failureBoundaryIdempotentForSameFailureShape() {
        repository.rows.add(seededRow(null, "a.dcm", 1, -1, "/st/20260101/a.dcm"));
        StagedFileResult failed = staged("a.dcm", "a.dcm",
                FileCategory.STANDARD_DICOM, null);
        service.recordParseFailure(failed, xxx3);
        assertEquals(0, repository.insertCount);
        assertEquals(0, repository.repairCount, "同失败形态幂等跳过");
    }

    // ==================== 内联假件 ====================

    /** 内存版仓储：镜像 ScopedMapper SQL 语义（两套作用域查询 + 受限修复行数） */
    private static final class FakeRepository implements Image360Repository {

        final List<Image360Record> rows = new ArrayList<Image360Record>();
        int insertCount = 0;
        int repairCount = 0;
        int repairReturnOverride = -1;
        int absorbCount = 0;
        int absorbReturnOverride = -1;
        int absorbAttachmentCount = 0;
        int absorbAttachmentReturnOverride = -1;
        /** 吸收 0 行时点模拟旧行并发变化（重读收敛窗），默认无 */
        Runnable onAbsorbAttachmentMiss = null;
        boolean insertThrowsDuplicateKey = false;
        DataIntegrityViolationException insertThrowsParent = null;
        Runnable beforeSecondSopLookup;
        int sopLookupCount;

        @Override
        public ImageLookupResult findScoped(ImageBusinessKey key) {
            List<Image360Record> byUid = new ArrayList<Image360Record>();
            if (key.getSopInstanceUid() != null) {
                for (Image360Record r : rows) {
                    if (eq(key.getDomainId(), r.getDomainId())
                            && eq(key.getSeriesInstanceUid(), r.getSeriesInstanceUid())
                            && eq(key.getSopInstanceUid(), r.getSopInstanceUid())) {
                        byUid.add(r);
                    }
                }
            }
            List<Image360Record> byPath = new ArrayList<Image360Record>();
            for (Image360Record r : rows) {
                if (eq(key.getDomainId(), r.getDomainId())
                        && eq(key.getDocumentPath(), r.getDocumentPath())
                        && eq(key.getDocumentName(), r.getDocumentName())) {
                    byPath.add(r);
                }
            }
            return new ImageLookupResult(byUid, byPath);
        }

        @Override
        public List<Image360Record> findByDomainAndSeries(String domainId, String seriesUid) {
            List<Image360Record> matched = new ArrayList<Image360Record>();
            for (Image360Record r : rows) {
                if (eq(domainId, r.getDomainId()) && eq(seriesUid, r.getSeriesInstanceUid())) {
                    matched.add(r);
                }
            }
            return matched;
        }

        @Override
        public List<Image360Record> findByDomainAndSop(String domainId, String sopUid) {
            if (++sopLookupCount == 2 && beforeSecondSopLookup != null) beforeSecondSopLookup.run();
            List<Image360Record> matched = new ArrayList<Image360Record>();
            for (Image360Record r : rows) {
                if (eq(domainId, r.getDomainId()) && eq(sopUid, r.getSopInstanceUid())) {
                    matched.add(r);
                }
            }
            return matched;
        }

        @Override
        public List<Image360Record> findByDomainPathAndName(String domainId, String documentPath,
                                                            String documentName) {
            List<Image360Record> matched = new ArrayList<Image360Record>();
            for (Image360Record r : rows) {
                if (eq(domainId, r.getDomainId()) && eq(documentPath, r.getDocumentPath())
                        && eq(documentName, r.getDocumentName())) {
                    matched.add(r);
                }
            }
            return matched;
        }

        @Override
        public List<Image360Record> findTransportedRecordsUnder(String pathPrefix,
                                                                String ftpCode) {
            List<Image360Record> matched = new ArrayList<Image360Record>();
            for (Image360Record r : rows) {
                if (r.getSourceDocumentPath() != null
                        && r.getSourceDocumentPath().startsWith(pathPrefix)
                        && eq(ftpCode, r.getFtpCode())
                        && r.getTransportStatus() != null && r.getTransportStatus() == 1) {
                    matched.add(r);
                }
            }
            return matched;
        }

        @Override
        public void insert(Image360Record record) {
            if (insertThrowsDuplicateKey) {
                throw new DuplicateKeyException("Duplicate entry 'sop-1' for key 'idx_uid'");
            }
            if (insertThrowsParent != null) {
                throw insertThrowsParent;
            }
            insertCount++;
            rows.add(record);
        }

        @Override
        public int repairExisting(ImageBusinessKey key, Image360Record expected) {
            repairCount++;
            if (repairReturnOverride >= 0) {
                return repairReturnOverride;
            }
            int affected = 0;
            for (int i = 0; i < rows.size(); i++) {
                Image360Record r = rows.get(i);
                boolean sameRow = eq(key.getDomainId(), r.getDomainId())
                        && eq(key.getSeriesInstanceUid(), r.getSeriesInstanceUid())
                        && eq(key.getDocumentPath(), r.getDocumentPath())
                        && eq(key.getDocumentName(), r.getDocumentName())
                        && (eq(key.getSopInstanceUid(), r.getSopInstanceUid())
                                || r.getSopInstanceUid() == null);
                if (sameRow && !r.isSuccessRow()) {
                    rows.set(i, Image360Record.builder()
                            .domainId(r.getDomainId()).seriesInstanceUid(r.getSeriesInstanceUid())
                            .sopInstanceUid(expected.getSopInstanceUid())
                            .instanceNumber(expected.getInstanceNumber())
                            .patientOrientation(expected.getPatientOrientation())
                            .imageType(expected.getImageType())
                            .instanceCreationDate(expected.getInstanceCreationDate())
                            .instanceCreationTime(expected.getInstanceCreationTime())
                            .acquisitionNumber(expected.getAcquisitionNumber())
                            .acquisitionDate(expected.getAcquisitionDate())
                            .acquisitionTime(expected.getAcquisitionTime())
                            .imageComments(expected.getImageComments())
                            .storageId(r.getStorageId())
                            .documentPath(r.getDocumentPath())
                            .documentName(r.getDocumentName())
                            .imagePosition(expected.getImagePosition())
                            .receiveTime(r.getReceiveTime())
                            .modality(expected.getModality())
                            .sopClassUid(expected.getSopClassUid())
                            .imageHeight(expected.getImageHeight())
                            .imageWidth(expected.getImageWidth())
                            .bitsAllocated(expected.getBitsAllocated())
                            .bitsStored(expected.getBitsStored())
                            .imageOrientation(expected.getImageOrientation())
                            .transportStatus(expected.getTransportStatus())
                            .parseStatus(expected.getParseStatus())
                            .fileType(expected.getFileType())
                            .sourceDocumentPath(r.getSourceDocumentPath())
                            .ftpCode(r.getFtpCode())
                            .build());
                    affected++;
                }
            }
            return affected;
        }

        @Override
        public int absorbLegacyFailureRowByPath(Image360Record expected) {
            // 镜像 absorbLegacyFailureRowByPath SQL：路径作用域五重身份 + sop 空
            // 或与 expected 相等 + 非成功行，series/sop/标志/元数据按 expected
            // 覆写（行 UID 权威），身份列与 receive_time 保留旧行
            absorbCount++;
            if (absorbReturnOverride >= 0) {
                return absorbReturnOverride;
            }
            int affected = 0;
            for (int i = 0; i < rows.size(); i++) {
                Image360Record r = rows.get(i);
                boolean sameRow = eq(expected.getDomainId(), r.getDomainId())
                        && eq(expected.getDocumentPath(), r.getDocumentPath())
                        && eq(expected.getDocumentName(), r.getDocumentName())
                        && eq(expected.getSourceDocumentPath(), r.getSourceDocumentPath())
                        && (r.getSopInstanceUid() == null
                            || eq(expected.getSopInstanceUid(), r.getSopInstanceUid()))
                        && !r.isSuccessRow();
                if (sameRow) {
                    rows.set(i, Image360Record.builder()
                            .domainId(r.getDomainId())
                            .seriesInstanceUid(expected.getSeriesInstanceUid())
                            .sopInstanceUid(expected.getSopInstanceUid())
                            .instanceNumber(expected.getInstanceNumber())
                            .patientOrientation(expected.getPatientOrientation())
                            .imageType(expected.getImageType())
                            .instanceCreationDate(expected.getInstanceCreationDate())
                            .instanceCreationTime(expected.getInstanceCreationTime())
                            .acquisitionNumber(expected.getAcquisitionNumber())
                            .acquisitionDate(expected.getAcquisitionDate())
                            .acquisitionTime(expected.getAcquisitionTime())
                            .imageComments(expected.getImageComments())
                            .storageId(r.getStorageId())
                            .documentPath(r.getDocumentPath())
                            .documentName(r.getDocumentName())
                            .imagePosition(expected.getImagePosition())
                            .receiveTime(r.getReceiveTime())
                            .modality(expected.getModality())
                            .sopClassUid(expected.getSopClassUid())
                            .imageHeight(expected.getImageHeight())
                            .imageWidth(expected.getImageWidth())
                            .bitsAllocated(expected.getBitsAllocated())
                            .bitsStored(expected.getBitsStored())
                            .imageOrientation(expected.getImageOrientation())
                            .transportStatus(expected.getTransportStatus())
                            .parseStatus(expected.getParseStatus())
                            .fileType(expected.getFileType())
                            .sourceDocumentPath(r.getSourceDocumentPath())
                            .ftpCode(r.getFtpCode())
                            .build());
                    affected++;
                }
            }
            return affected;
        }

        @Override
        public int absorbAttachmentRowByPath(Image360Record expected) {
            // 镜像 absorbAttachmentRowByPath SQL：六重身份等值（domain/path/name/
            // sdp/ftp/storage/file_type）+ sop 空 + 明确失败态（-1 任一侧），
            // series/标志/元数据按 expected 覆写，身份列与 receive_time 保留旧行
            absorbAttachmentCount++;
            if (absorbAttachmentReturnOverride >= 0) {
                if (absorbAttachmentReturnOverride == 0 && onAbsorbAttachmentMiss != null) {
                    onAbsorbAttachmentMiss.run();
                }
                return absorbAttachmentReturnOverride;
            }
            int affected = 0;
            for (int i = 0; i < rows.size(); i++) {
                Image360Record r = rows.get(i);
                boolean sameRow = eq(expected.getDomainId(), r.getDomainId())
                        && eq(expected.getDocumentPath(), r.getDocumentPath())
                        && eq(expected.getDocumentName(), r.getDocumentName())
                        && eq(expected.getSourceDocumentPath(), r.getSourceDocumentPath())
                        && eq(expected.getFtpCode(), r.getFtpCode())
                        && eq(expected.getFileType(), r.getFileType())
                        && java.util.Objects.equals(expected.getStorageId(), r.getStorageId())
                        && r.getSopInstanceUid() == null
                        && (Integer.valueOf(-1).equals(r.getTransportStatus())
                                || Integer.valueOf(-1).equals(r.getParseStatus()));
                if (sameRow) {
                    rows.set(i, Image360Record.builder()
                            .domainId(r.getDomainId())
                            .seriesInstanceUid(expected.getSeriesInstanceUid())
                            .sopInstanceUid(expected.getSopInstanceUid())
                            .instanceNumber(expected.getInstanceNumber())
                            .patientOrientation(expected.getPatientOrientation())
                            .imageType(expected.getImageType())
                            .instanceCreationDate(expected.getInstanceCreationDate())
                            .instanceCreationTime(expected.getInstanceCreationTime())
                            .acquisitionNumber(expected.getAcquisitionNumber())
                            .acquisitionDate(expected.getAcquisitionDate())
                            .acquisitionTime(expected.getAcquisitionTime())
                            .imageComments(expected.getImageComments())
                            .storageId(r.getStorageId())
                            .documentPath(r.getDocumentPath())
                            .documentName(r.getDocumentName())
                            .imagePosition(expected.getImagePosition())
                            .receiveTime(r.getReceiveTime())
                            .modality(expected.getModality())
                            .sopClassUid(expected.getSopClassUid())
                            .imageHeight(expected.getImageHeight())
                            .imageWidth(expected.getImageWidth())
                            .bitsAllocated(expected.getBitsAllocated())
                            .bitsStored(expected.getBitsStored())
                            .imageOrientation(expected.getImageOrientation())
                            .transportStatus(expected.getTransportStatus())
                            .parseStatus(expected.getParseStatus())
                            .fileType(expected.getFileType())
                            .sourceDocumentPath(r.getSourceDocumentPath())
                            .ftpCode(r.getFtpCode())
                            .build());
                    affected++;
                }
            }
            return affected;
        }

        private static boolean eq(String a, String b) {
            return a == null ? b == null : a.equals(b);
        }
    }
}
