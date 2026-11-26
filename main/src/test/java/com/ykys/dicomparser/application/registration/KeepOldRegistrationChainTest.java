package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.adapter.dicom.DicomDecoder;
import com.ykys.dicomparser.adapter.dicom.DicomHeaderSeriesUidReader;
import com.ykys.dicomparser.application.support.LedgerStatusWriter;
import com.ykys.dicomparser.application.support.PendingArtifactSweeper;
import com.ykys.dicomparser.application.support.ProcessingTraceFactory;
import com.ykys.dicomparser.application.support.StatusMessageFormatter;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.application.verification.AvailabilityVerificationService;
import com.ykys.dicomparser.config.SyncDicomProperties;
import com.ykys.dicomparser.config.SyncVerificationProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.ImageIdentity;
import com.ykys.dicomparser.mapper.ImageIdentityMapper;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.PlanBuildResult;
import com.ykys.dicomparser.domain.model.RegistrationExamResult;
import com.ykys.dicomparser.domain.model.RegistrationPlan;
import com.ykys.dicomparser.domain.model.RegistrationResult;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.model.UkClaimRecord;
import com.ykys.dicomparser.domain.model.VerificationLevel;
import com.ykys.dicomparser.domain.model.VerificationResult;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.OracleRegistrationRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import com.ykys.dicomparser.port.UkClaimLedgerRepository;
import com.ykys.dicomparser.testsupport.SampleDicomFiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * keep-old dcm 扩展批串联链（2026-10，v3.62）：真工厂（含字面桶采集）×
 * 真注册事务（含 SOP 级实体认领）× 内存 Oracle × 真验证（含 PATH 期望源
 * 并集＋SOP 锚定第四级）——formY 全保留零写、R3 键错位认领补插、非单射
 * 双采集并桶（collision-4，字面键单行＋文件键去重）三形态的注册与验证
 * 同判。单元面钉在各分测（工厂/事务/验证），本类
 * 只钉三段串联后的裁决一致性：工厂采集的桶形态=事务承接/认领的归属裁定
 * =验证的期望面。
 */
class KeepOldRegistrationChainTest {

    private static final String STUDY_UID = "1.2.840.113619.2.55.3.100";
    /** 变换后检查字面值（段 3 换 936，xxx5 实配同形） */
    private static final String LITERAL_STUDY_UID = "1.2.936.113619.2.55.3.100";
    private static final String DOMAIN = "1.3.6.1.4.1.10000.001.001.1.2";
    /** 计划真值 T 与其写侧变换字面 L=transform(T)（段 3 换 933） */
    private static final String TRUTH = "1.2.840.113704.1.111.10660.1789028756.4";
    private static final String LITERAL = "1.2.933.113704.1.111.10660.1789028756.4";
    private static final String NEIGHBOR = "1.2.934.113704.1.111.10660.1789028756.4";
    /** 非单射反例：与 TRUTH 仅段 3 不同——变换后同落 LITERAL */
    private static final String TRUTH2 = "1.2.276.113704.1.111.10660.1789028756.4";
    private static final String SOP_1 = TRUTH + ".11";
    private static final String SOP_2 = TRUTH + ".12";
    private static final String SOP_K = TRUTH + ".13";
    private static final String DOC_DIR = "xxx2/2026/10/08/x";

    @TempDir
    Path tempDir;

    private SyncSeriesRepository seriesRepository;
    private Image360Repository image360Repository;
    private RegistrationPlanFactory factory;
    private SyncJob job;
    private HospitalProfile profile;
    private InMemoryOracle oracle;
    private OracleRegistrationTransaction transaction;
    private AvailabilityVerificationService verificationService;
    private UkClaimLedgerRepository ukClaimLedger;
    private ImageIdentityMapper identities;

    @BeforeEach
    void setUp() {
        seriesRepository = Mockito.mock(SyncSeriesRepository.class);
        image360Repository = Mockito.mock(Image360Repository.class);
        identities = Mockito.mock(ImageIdentityMapper.class);
        PublishedImageResolver resolver = new PublishedImageResolver(identities, image360Repository, testLocator());
        factory = new RegistrationPlanFactory(seriesRepository, image360Repository,
                testLocator(), new SeriesTwinEvidenceVerifier(testLocator(),
                        new DicomHeaderSeriesUidReader(
                                new DicomDecoder(new SyncDicomProperties()))), resolver,
                Mockito.mock(com.ykys.dicomparser.port.SyncArtifactRepository.class), Mockito.mock(ClaimedImagePlanResolver.class));
        job = registeringJob();
        profile = keepOldProfile();
        oracle = new InMemoryOracle();
        transaction = new OracleRegistrationTransaction(oracle);
        // 验证服务：真服务 × 同一内存 Oracle——注册落库形态直接成为验证对象
        SyncVerificationProperties verificationProperties = new SyncVerificationProperties();
        verificationProperties.setEnabled(true);
        ThreadPoolTaskExecutor verificationExecutor = new ThreadPoolTaskExecutor();
        verificationExecutor.setCorePoolSize(1);
        verificationExecutor.setMaxPoolSize(1);
        verificationExecutor.setQueueCapacity(10);
        verificationExecutor.setThreadNamePrefix("keepold-verify-");
        verificationExecutor.initialize();
        ukClaimLedger = Mockito.mock(UkClaimLedgerRepository.class);
        verificationService = new AvailabilityVerificationService(verificationProperties,
                oracle, image360Repository, seriesRepository,
                Mockito.mock(SyncJobRepository.class),
                Mockito.mock(SyncEventRepository.class),
                Mockito.mock(RegistrationAlertPublisher.class),
                new StatusMessageFormatter(), new SyncMetrics(),
                verificationExecutor, testLocator(), resolver, ukClaimLedger);
    }

    @Test
    void formyAllKeptChainHarvestsLiteralBucketZeroWriteCompleteAndVerifies() {
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(TRUTH)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH))
                .thenReturn(Collections.emptyList());
        when(image360Repository.findByDomainAndSeries(DOMAIN, LITERAL))
                .thenReturn(Collections.singletonList(
                        bucketRow(LITERAL, SOP_K, "k1.dcm", "/incoming/pacs/st-a/k1.dcm")));
        oracle.studies.add(seededStudy(7002, LITERAL_STUDY_UID));
        oracle.series.add(seededSeries(8002, 7002, LITERAL, LITERAL_STUDY_UID));
        oracle.images.add(seededImage(SOP_K, 8002, LITERAL, "k1.dcm"));

        RegistrationPlan plan = buildPlan();
        assertEquals(1, plan.getImages().size(), "空真值桶经采集建桶");
        assertEquals(TRUTH, plan.getImages().get(0).getSeriesInstanceUid(),
                "采集行重挂计划真值键");
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty(), "采集不动孪生键");

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        assertEquals(1, oracle.studies.size(), "字面键承接锚定复用，零写入");
        assertEquals(1, oracle.series.size(), "复用旧链字面系列，不插第二个系列");
        assertEquals(1, oracle.images.size(), "已注册影像幂等确认，零新写");

        VerificationResult verified = verificationService.verifyRegistered(
                job, profile, "keepold-formy");
        assertTrue(verified.isPassed(), "全保留形态验证应通过: "
                + verified.getFailures());
        assertTrue(verified.getNotes().toString().contains("变换键Series命中"));
        assertTrue(verified.getNotes().toString().contains("锚定检查验证"));
        assertEquals(1, verified.getCheckedImages(), "字面桶 kept 行计入期望面");
    }

    @Test
    void r3KeyDisplacedChainClaimsEntityInsertsMissingThenVerifies() {
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(TRUTH)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH))
                .thenReturn(Arrays.asList(
                        bucketRow(TRUTH, SOP_1, "a1.dcm", "/incoming/pacs/st-a/a1.dcm"),
                        bucketRow(TRUTH, SOP_2, "a2.dcm", "/incoming/pacs/st-a/a2.dcm")));
        when(image360Repository.findByDomainAndSeries(DOMAIN, LITERAL))
                .thenReturn(Collections.emptyList());
        oracle.studies.add(seededStudy(7001, LITERAL_STUDY_UID));
        oracle.series.add(seededSeries(8001, 7001, NEIGHBOR, LITERAL_STUDY_UID));
        oracle.images.add(seededImage(SOP_1, 8001, NEIGHBOR, "a1.dcm"));

        RegistrationResult result = transaction.register(buildPlan());

        assertTrue(result.isComplete());
        assertEquals(1, oracle.studies.size(), "认领锚定复用，不插检查");
        assertEquals(1, oracle.series.size(), "认领实体复用，不插第二个系列");
        Image inserted = oracle.imageBySop(SOP_2);
        assertNotNull(inserted, "缺的影像（部分缺系列）补插");
        assertEquals(NEIGHBOR, inserted.getSeriesInstanceUid(),
                "补插行挂认领实体（邻号段键，归属两字段同源）");
        assertEquals(Integer.valueOf(8001), inserted.getCommonSeriesId());
        assertEquals(2, result.getConfirmedImageCount());

        VerificationResult verified = verificationService.verifyRegistered(
                job, profile, "keepold-r3");
        assertTrue(verified.isPassed(), "认领形态验证应经第四级通过: "
                + verified.getFailures());
        assertTrue(verified.getNotes().toString().contains("SOP锚定Series命中"));
        assertTrue(verified.getNotes().toString().contains("锚定检查验证"));
        assertEquals(2, verified.getCheckedImages());
    }

    @Test
    void claimGateDeclinesForeignStudyEntityAndFallsBackToInsert() {
        // v3.67 uk 批 6a＋6b（领地补强，R3 键错位形态但实体挂真他检查）：
        // SOP 级认领候选系列挂的 Study 与计划 Study 形态不等价且非窄通道
        //（点分真值）＝真他检查实体——认领门禁拦下不注入（否则影像挂进
        // 他检查系列行），落回全新插入：新检查/新系列/缺行补插；既有影像行
        // claimed-elsewhere 跳过（挂他检查名下、数据在库，WARN 计确认不回滚）
        String foreignStudy = "1.2.840.113619.2.99.3.100";
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(TRUTH)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH))
                .thenReturn(Arrays.asList(
                        bucketRow(TRUTH, SOP_1, "a1.dcm", "/incoming/pacs/st-a/a1.dcm"),
                        bucketRow(TRUTH, SOP_2, "a2.dcm", "/incoming/pacs/st-a/a2.dcm")));
        when(image360Repository.findByDomainAndSeries(DOMAIN, LITERAL))
                .thenReturn(Collections.emptyList());
        // 种子 id 错开内存序列计数器（7001/8001 起），令插入行与既有行 id 恒异
        oracle.studies.add(seededStudy(6901, foreignStudy));
        oracle.series.add(seededSeries(6801, 6901, NEIGHBOR, foreignStudy));
        oracle.images.add(seededImage(SOP_1, 6801, NEIGHBOR, "a1.dcm"));

        RegistrationResult result = transaction.register(buildPlan());

        assertTrue(result.isComplete());
        assertEquals(2, oracle.studies.size(), "不锚定他检查：认领门禁拦下走新检查插入");
        assertEquals(2, oracle.series.size(), "不认领邻号实体：落回插入新系列");
        assertNotNull(oracle.imageBySop(SOP_2), "缺行在新系列名下补插");
        assertEquals(Integer.valueOf(6801), oracle.imageBySop(SOP_1).getCommonSeriesId(),
                "既有影像保留在他检查名下（claimed-elsewhere 跳过不误插）");
    }

    @Test
    void modebForeignStudyAnchorToleratedByImageEvidenceChainVerifies() {
        // v3.70 modeB 44 串联面：系列实体挂真值键但 Study 是源头不一致形态
        //（ct-GE 邻近时间戳族：仅尾段不同，形态不等价且非窄通道）——锚定环
        // 影像全集证据容忍（计划 SOP 全集恰一行全挂该实体）→零写入
        // COMPLETE→验证面同判认领锚定检查行（「形态不等价容忍」留痕），
        // 不再整批回滚 QUAR、不再误报 Study行数=0
        String foreignStudy = "1.2.840.113619.2.55.3.777";
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(TRUTH)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH))
                .thenReturn(Arrays.asList(
                        bucketRow(TRUTH, SOP_1, "a1.dcm", "/incoming/pacs/st-a/a1.dcm"),
                        bucketRow(TRUTH, SOP_2, "a2.dcm", "/incoming/pacs/st-a/a2.dcm")));
        when(image360Repository.findByDomainAndSeries(DOMAIN, LITERAL))
                .thenReturn(Collections.emptyList());
        oracle.studies.add(seededStudy(7001, foreignStudy));
        oracle.series.add(seededSeries(8001, 7001, TRUTH, foreignStudy));
        oracle.images.add(seededImage(SOP_1, 8001, TRUTH, "a1.dcm"));
        oracle.images.add(seededImage(SOP_2, 8001, TRUTH, "a2.dcm"));

        RegistrationResult result = transaction.register(buildPlan());

        assertTrue(result.isComplete());
        assertEquals(1, oracle.studies.size(), "锚定容忍复用既有检查，零写入");
        assertEquals(1, oracle.series.size(), "复用既有系列实体，不插第二个");
        assertEquals(2, oracle.images.size(), "影像全集幂等确认，零新写");
        assertEquals(2, result.getConfirmedImageCount());

        VerificationResult verified = verificationService.verifyRegistered(
                job, profile, "keepold-modeb");
        assertTrue(verified.isPassed(), "modeB 容忍形态验证应通过: "
                + verified.getFailures());
        assertTrue(verified.getNotes().toString().contains("锚定检查验证"));
        assertTrue(verified.getNotes().toString().contains("（形态不等价容忍）"));
        assertEquals(2, verified.getCheckedImages());
    }

    @ParameterizedTest
    @CsvSource({"false, true", "true, true", "false, false", "true, false"})
    void emptyLegacySeriesDoesNotOverrideRegisteredImageAnchor(boolean reverse, boolean directStudy) {
        String foreignStudy = "1.2.840.113619.2.55.3.777";
        String emptySeriesUid = TRUTH + ".22";
        String emptyStudyUid = directStudy ? STUDY_UID : LITERAL_STUDY_UID;
        List<ParsedSeriesMetadata> metadata = new ArrayList<ParsedSeriesMetadata>(
                Arrays.asList(series(TRUTH), series(emptySeriesUid)));
        if (reverse) Collections.reverse(metadata);
        when(seriesRepository.findByJob(100L)).thenReturn(metadata);
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH)).thenReturn(
                Collections.singletonList(bucketRow(TRUTH, SOP_1, "a1.dcm",
                        "/incoming/pacs/st-a/a1.dcm")));
        oracle.studies.add(seededStudy(6901, foreignStudy));
        oracle.studies.add(seededStudy(6902, emptyStudyUid));
        oracle.series.add(seededSeries(6801, 6901, NEIGHBOR, foreignStudy));
        oracle.series.add(seededSeries(6802, 6902, emptySeriesUid, emptyStudyUid));
        oracle.images.add(seededImage(SOP_1, 6801, NEIGHBOR, "a1.dcm"));

        RegistrationPlan plan = buildPlan();
        assertEquals(1, plan.getSeries().size(), "无合格影像的旧系列不进注册计划");
        assertEquals(1, plan.getImages().size());
        assertTrue(transaction.register(plan).isComplete());
        VerificationResult result = verificationService.verifyRegistered(job, profile, "empty-legacy-series");
        assertTrue(result.isPassed(), "旧空壳不得制造跨检查分裂或抢占反查锚点: " + result.getFailures());
        assertEquals(1, result.getCheckedImages());

        // 退出归属裁决不豁免结构检查：旧系列真缺行仍应单独报告。
        oracle.series.removeIf(row -> row.getCommonSeriesId().equals(6802));
        VerificationResult missing = verificationService.verifyRegistered(job, profile, "missing-legacy-series");
        assertFalse(missing.isPassed());
        assertTrue(missing.getFailures().toString().contains("Series行数=0"),
                missing.getFailures().toString());
    }

    @Test
    void modebPartialImageEvidenceStillRejectsLoudly() {
        // 证据不全（SOP_2 缺行）＝不认领照旧响亮（modeB 复活后证据不全残余
        // 回 QUAR→W4 兜底的边界钉）：部分证据绝不放大信任
        String foreignStudy = "1.2.840.113619.2.55.3.777";
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(TRUTH)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH))
                .thenReturn(Arrays.asList(
                        bucketRow(TRUTH, SOP_1, "a1.dcm", "/incoming/pacs/st-a/a1.dcm"),
                        bucketRow(TRUTH, SOP_2, "a2.dcm", "/incoming/pacs/st-a/a2.dcm")));
        when(image360Repository.findByDomainAndSeries(DOMAIN, LITERAL))
                .thenReturn(Collections.emptyList());
        oracle.studies.add(seededStudy(7001, foreignStudy));
        oracle.series.add(seededSeries(8001, 7001, TRUTH, foreignStudy));
        oracle.images.add(seededImage(SOP_1, 8001, TRUTH, "a1.dcm"));

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(buildPlan()));
        assertTrue(e.getMessage().contains("形态不等价"), e.getMessage());
        assertEquals(1, oracle.images.size(), "先于写入回滚，零半成品");
    }

    @Test
    void claimedElsewhereMissingOracleFileFailsDespiteReadableLocalCopy() throws Exception {
        verifyClaimedElsewhereFile(true, false, true);
    }

    @Test
    void claimedElsewhereReadableOracleFilePassesDespiteMissingLocalCopy() throws Exception {
        verifyClaimedElsewhereFile(true, true, false);
    }

    @Test
    void claimedElsewhereSameFilePassesAfterRealClaimRecording() throws Exception {
        verifyClaimedElsewhereFile(false, true, true);
    }

    private void verifyClaimedElsewhereFile(boolean differentPath, boolean oracleFilePresent,
                                          boolean localFilePresent) throws Exception {
        String foreignStudy = "1.2.840.113619.2.99.3.100";
        Image360Record local = bucketRow(TRUTH, SOP_1, "a1.dcm", "/incoming/pacs/st-a/a1.dcm");
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(TRUTH)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH)).thenReturn(Arrays.asList(
                local, bucketRow(TRUTH, SOP_2, "a2.dcm", "/incoming/pacs/st-a/a2.dcm")));
        when(image360Repository.findByDomainAndSeries(DOMAIN, LITERAL))
                .thenReturn(Collections.emptyList());
        when(image360Repository.findByDomainAndSop(DOMAIN, SOP_1))
                .thenReturn(Collections.singletonList(local));
        oracle.studies.add(seededStudy(6901, foreignStudy));
        oracle.series.add(seededSeries(6801, 6901, NEIGHBOR, foreignStudy));
        Image retained = seededImage(SOP_1, 6801, NEIGHBOR, "a1.dcm");
        String oracleDirectory = differentPath ? "xxx2/legacy/other-exam" : DOC_DIR;
        retained.setDocumentPath(oracleDirectory);
        oracle.images.add(retained);
        Path localFile = tempDir.resolve(DOC_DIR).resolve("a1.dcm");
        Path oracleFile = tempDir.resolve(oracleDirectory).resolve("a1.dcm");
        if (differentPath && oracleFilePresent) {
            Files.createDirectories(oracleFile.getParent());
            Files.copy(localFile, oracleFile);
        }

        List<UkClaimRecord> savedClaims = new ArrayList<UkClaimRecord>();
        when(ukClaimLedger.findByJob(100L)).thenReturn(savedClaims);
        Mockito.doAnswer(invocation -> {
            savedClaims.addAll(invocation.getArgument(0));
            return null;
        }).when(ukClaimLedger).insertClaims(Mockito.anyList());
        LedgerStatusWriter statusWriter = Mockito.mock(LedgerStatusWriter.class);
        RegistrationExamService registration = new RegistrationExamService(factory, transaction,
                statusWriter, Mockito.mock(AvailabilityVerificationService.class),
                Mockito.mock(SyncEventRepository.class), new ProcessingTraceFactory(),
                new StatusMessageFormatter(), Mockito.mock(PendingArtifactSweeper.class),
                ukClaimLedger, oracle, Mockito.mock(VerifiedRegistrationCompletion.class));

        RegistrationExamResult registered = registration.process(job, profile);

        assertTrue(registered.isCompleted());
        assertEquals(1, savedClaims.size(), "认领台账必须由真实注册编排写出");
        assertEquals(SOP_1, savedClaims.get(0).getSopInstanceUid());
        assertEquals(2, oracle.images.size(), "只补另一张影像，不重插认领 SOP");
        assertEquals(Integer.valueOf(6801), retained.getCommonSeriesId());
        assertEquals(oracleDirectory, retained.getDocumentPath(), "保留 Oracle 原资产路径");
        Mockito.verify(statusWriter).transition(job, SyncJobState.REGISTERING,
                SyncJobState.REGISTERED, SyncJobState.REGISTERED.chineseLabel(), true);
        if (!localFilePresent) {
            Files.delete(localFile);
        }
        assertEquals(oracleFilePresent, Files.isRegularFile(oracleFile));

        VerificationResult verified = verificationService.verifyRegistered(
                job, profile, "claimed-elsewhere-file");

        assertEquals(oracleFilePresent, verified.isPassed(),
                "FILE 必须跟随 Oracle 保留资产，而非 MySQL 副本: " + verified.getFailures());
        if (oracleFilePresent) {
            assertFalse(verified.getNotes().toString().contains("认领影像文件级核验未完成"),
                    "通过不能靠跳过文件核验");
        } else {
            assertTrue(verified.getFailures().toString().contains("认领影像对手文件缺失或不可读"));
        }
    }

    @Test
    void sameExamForeignSeriesMismatchStillFailsLoudly() {
        // 6b 反例：影像行挂的是同检查（Study 形态等价）的另一系列＝同检查
        // 异系列分歧而非 uk 认领——claimed-elsewhere 不接手，维持响亮契约
        // 冲突整批回滚（修复前后的既定语义，钉死不放宽）
        String otherSeries = "1.2.888.113704.1.111.10660.1789028756.7";
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(TRUTH)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH))
                .thenReturn(Collections.singletonList(
                        bucketRow(TRUTH, SOP_1, "a1.dcm", "/incoming/pacs/st-a/a1.dcm")));
        when(image360Repository.findByDomainAndSeries(DOMAIN, LITERAL))
                .thenReturn(Collections.emptyList());
        oracle.studies.add(seededStudy(6901, LITERAL_STUDY_UID));
        oracle.series.add(seededSeries(6801, 6901, TRUTH, LITERAL_STUDY_UID));
        oracle.series.add(seededSeries(6802, 6901, otherSeries, LITERAL_STUDY_UID));
        oracle.images.add(seededImage(SOP_1, 6802, otherSeries, "a1.dcm"));

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(buildPlan()));

        assertTrue(e.getMessage().contains("不属于预期 Series"), e.getMessage());
    }

    @Test
    void nonInjectiveDoubleHarvestMergesIntoLiteralBucketWithFileKeyDedup() {
        // 非单射反例串联面（collision-4 拍板 2026-10-09）：两个真值（仅段 3
        // 不同）变换后同落一字面 L——两真值各自采集同一条 L 桶行（keep-old
        // 双采集形态），并桶写变换字面键单行、影像按文件键去重（k1 只计一
        // 次）、桶键不在台账＝Series 行元数据合成，检查 REGISTERED——不再
        // 交事务碰撞整批回滚连坐
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TRUTH), series(TRUTH2)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH))
                .thenReturn(Collections.singletonList(
                        bucketRow(TRUTH, SOP_1, "t1.dcm", "/incoming/pacs/st-a/t1.dcm")));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH2))
                .thenReturn(Collections.singletonList(
                        bucketRow(TRUTH2, SOP_2, "t2.dcm", "/incoming/pacs/st-a/t2.dcm")));
        when(image360Repository.findByDomainAndSeries(DOMAIN, LITERAL))
                .thenReturn(Collections.singletonList(
                        bucketRow(LITERAL, SOP_K, "k1.dcm", "/incoming/pacs/st-a/k1.dcm")));

        RegistrationPlan plan = buildPlan();
        assertEquals(1, plan.getSeries().size(), "两真值＋双采集同落一字面并成一桶");
        assertEquals(LITERAL, plan.getSeries().get(0).getSeriesInstanceUid(),
                "桶键=变换字面（非台账键，Series 行元数据合成）");
        assertEquals(3, plan.getImages().size(),
                "t1＋t2＋k1（k1 被两真值各自采集，文件键去重只计一次）");
        for (Image row : plan.getImages()) {
            assertEquals(LITERAL, row.getSeriesInstanceUid());
        }
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty());

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        assertEquals(1, oracle.studies.size());
        assertEquals(1, oracle.series.size());
        assertEquals(3, oracle.images.size());
        assertNotNull(oracle.imageBySop(SOP_K), "采集行随并桶落库");

        // 重试：重建同一计划再注册——并桶定序同形，零新写幂等
        assertTrue(transaction.register(buildPlan()).isComplete());
        assertEquals(3, oracle.images.size(), "重放零新写");
    }

    // ==================== 夹具 ====================

    @Test
    void multiSourceNumericLegacyRowUsesRawLineageThroughRegistrationAndVerification() {
        verifyMultiSourceMapping(LITERAL, true);
    }

    @Test
    void multiSourceArbitraryLegacySeriesWorksWithoutUidTransform() {
        verifyMultiSourceMapping(NEIGHBOR, false);
    }

    private void verifyMultiSourceMapping(String recorded, boolean transform) {
        profile = profile.toBuilder().transform(transform ? profile.getTransform() : null)
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("PRIMARY").build())
                .additionalSources(Collections.singletonList(HospitalProfile.DiscoverySettings.builder()
                        .sourceId("archive").ftpCode("ARCHIVE").build())).build();
        job.setSourceId("archive");
        when(seriesRepository.findByJob(100L)).thenReturn(Collections.singletonList(series(TRUTH)));
        // Old file has no extension and belongs to another source directory/FTP.
        Image360Record row = bucketRow(recorded, SOP_1, SOP_1, "/old/source/" + SOP_1)
                .toBuilder().fileType("11").ftpCode("PRIMARY").build();
        ImageIdentity identity = new ImageIdentity();
        identity.setPublished(true); identity.setHospitalCode(job.getHospitalCode());
        identity.setStudyUid(STUDY_UID); identity.setSeriesUid(TRUTH); identity.setRecordSeriesUid(recorded);
        identity.setSopUid(SOP_1); identity.setFtpCode("PRIMARY"); identity.setStorageId(141);
        identity.setSourceDocumentPath(row.getSourceDocumentPath());
        identity.setFinalPath(testLocator().locate(profile, row).toAbsolutePath().normalize().toString());
        when(identities.findSeries(job.getHospitalCode(), TRUTH)).thenReturn(Collections.singletonList(identity));
        when(image360Repository.findByDomainAndSeries(DOMAIN, recorded)).thenReturn(Collections.singletonList(row));
        String study = transform ? LITERAL_STUDY_UID : STUDY_UID;
        oracle.studies.add(seededStudy(7001, study));
        oracle.series.add(seededSeries(8001, 7001, recorded, study));
        oracle.images.add(seededImage(SOP_1, 8001, recorded, SOP_1));
        RegistrationPlan plan = buildPlan();
        assertEquals(TRUTH, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(1, plan.getImages().size());
        assertTrue(transaction.register(plan).isComplete());
        assertEquals(1, oracle.series.size());
        assertEquals(1, oracle.images.size());
        VerificationResult verified = verificationService.verifyRegistered(job, profile, "multi-source-mapping");
        assertTrue(verified.isPassed(), verified.getFailures().toString());
        assertEquals(1, verified.getCheckedImages());
        // The verification expectation stays independent: loss of the Oracle image must fail.
        oracle.images.clear();
        assertFalse(verificationService.verifyRegistered(job, profile, "missing-image").isPassed());
    }

    @Test
    void enablingAdditionalSourceStillRegistersExistingJobsWithoutCatalogRows() {
        profile = profile.toBuilder().additionalSources(Collections.singletonList(
                HospitalProfile.DiscoverySettings.builder().sourceId("archive").ftpCode("ARCHIVE").build())).build();
        when(seriesRepository.findByJob(100L)).thenReturn(Collections.singletonList(series(TRUTH)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TRUTH)).thenReturn(Collections.singletonList(
                bucketRow(TRUTH, SOP_1, "a1.dcm", "/incoming/pacs/st-a/a1.dcm")));
        RegistrationPlan plan = buildPlan();
        assertTrue(plan.getVerifiedSeriesUids().isEmpty());
        assertTrue(transaction.register(plan).isComplete());
        assertTrue(verificationService.verifyRegistered(job, profile, "old-job").isPassed());
    }

    @Test
    void retiredLastAdditionalSourceKeepsEstablishedIdentityUsable() {
        // 2026-10-08 外审 R3：曾启用多源并建立 sync_image_identity 的院，退役
        // 最后一个附加来源（additionalSources 清空、主源 source_id="" 续跑）后，
        // 持久身份仍须参与解析与验证——修复前 isMultiSource 门控关闭解析器，
        // 计划退回直查空桶→waiting「无可注册影像（防御）」无限重领
        profile = profile.toBuilder()
                .transform(null)
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("PRIMARY").build())
                .build();
        job.setSourceId("");
        when(identities.existsForHospital("xxx2")).thenReturn(1);
        when(seriesRepository.findByJob(100L)).thenReturn(Collections.singletonList(series(TRUTH)));
        Image360Record row = bucketRow(NEIGHBOR, SOP_1, SOP_1, "/old/source/" + SOP_1)
                .toBuilder().fileType("11").ftpCode("PRIMARY").build();
        ImageIdentity identity = new ImageIdentity();
        identity.setPublished(true); identity.setHospitalCode(job.getHospitalCode());
        identity.setStudyUid(STUDY_UID); identity.setSeriesUid(TRUTH); identity.setRecordSeriesUid(NEIGHBOR);
        identity.setSopUid(SOP_1); identity.setFtpCode("PRIMARY"); identity.setStorageId(141);
        identity.setSourceDocumentPath(row.getSourceDocumentPath());
        identity.setFinalPath(testLocator().locate(profile, row).toAbsolutePath().normalize().toString());
        when(identities.findSeries(job.getHospitalCode(), TRUTH)).thenReturn(Collections.singletonList(identity));
        when(image360Repository.findByDomainAndSeries(DOMAIN, NEIGHBOR)).thenReturn(Collections.singletonList(row));
        oracle.studies.add(seededStudy(7001, STUDY_UID));
        oracle.series.add(seededSeries(8001, 7001, NEIGHBOR, STUDY_UID));
        oracle.images.add(seededImage(SOP_1, 8001, NEIGHBOR, SOP_1));

        RegistrationPlan plan = buildPlan();
        assertEquals(1, plan.getImages().size(), "经持久身份解析，不依赖直查桶");
        assertTrue(transaction.register(plan).isComplete());
        assertTrue(verificationService.verifyRegistered(job, profile, "retired-source").isPassed());

        // 反例钉死门控边界：从未建立身份的院（探针 0）不走身份解析，退回直查
        when(identities.existsForHospital("xxx2")).thenReturn(0);
        RegistrationPlanFactory directFactory = new RegistrationPlanFactory(seriesRepository, image360Repository,
                testLocator(), new SeriesTwinEvidenceVerifier(testLocator(),
                        new DicomHeaderSeriesUidReader(
                                new DicomDecoder(new SyncDicomProperties()))),
                new PublishedImageResolver(identities, image360Repository, testLocator()),
                Mockito.mock(com.ykys.dicomparser.port.SyncArtifactRepository.class), Mockito.mock(ClaimedImagePlanResolver.class));
        PlanBuildResult direct = directFactory.build(job, profile);
        assertFalse(direct.isReady(), "无身份院不查身份链（直查空桶→等待）");
    }

    private static RegisteredFileLocator testLocator() {
        com.ykys.dicomparser.domain.policy.PathSafetyPolicy policy =
                new com.ykys.dicomparser.domain.policy.PathSafetyPolicy();
        return new RegisteredFileLocator(new com.ykys.dicomparser.hospital.HospitalAdapterRegistry(
                policy,
                new com.ykys.dicomparser.hospital.Xxx2HospitalAdapter(policy),
                new com.ykys.dicomparser.hospital.Xxx11HospitalAdapter(policy)));
    }

    private RegistrationPlan buildPlan() {
        PlanBuildResult result = factory.build(job, profile);
        assertTrue(result.isReady(), result.getShortMessage());
        return result.getPlan();
    }

    private SyncJob registeringJob() {
        SyncJob job = new SyncJob();
        job.setId(100L);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot("incoming/pacs/st-a");
        job.setState("REGISTERING");
        job.setClaimToken("tok");
        job.setStudyInstanceUid(STUDY_UID);
        job.setPatientId("pat-A");
        job.setPatientName("张^试");
        try {
            job.setStudyDate(new java.text.SimpleDateFormat("yyyyMMdd").parse("20261008"));
        } catch (java.text.ParseException e) {
            throw new IllegalStateException(e);
        }
        return job;
    }

    /** xxx5 形变换档（医院5 C/936/933），finalRoot=临时目录 */
    private HospitalProfile keepOldProfile() {
        return HospitalProfile.builder()
                .hospitalCode("xxx2")
                .domainId(DOMAIN)
                .finalRoot(tempDir.toString())
                .storageId(141)
                .oracleHospitalId(5)
                .oracleHospitalIdConfigured(true)
                .verificationLevel(VerificationLevel.FILE)
                .transform(HospitalProfile.TransformSettings.builder()
                        .patientIdPrefix("C").accessionPrefix("C")
                        .studyUidSegment3("936").seriesUidSegment3("933")
                        .build())
                .build();
    }

    private ParsedSeriesMetadata series(String seriesUid) {
        return new ParsedSeriesMetadata(seriesUid, "FTP", "CT", "1",
                null, null, null, null, null, null, null, null, null, null, null);
    }

    /** 合格 image360 行（行集键=rowKeyUid，1/1＋dcm＋sop，keep-old 采集/
     *  验证共用的 sdp 检查根口径）＋finalRoot 下真实可读的合成 DICOM 文件。 */
    private Image360Record bucketRow(String rowKeyUid, String sop,
                                     String name, String sourcePath) {
        Path file = tempDir.resolve(DOC_DIR).resolve(name);
        try {
            Files.createDirectories(file.getParent());
            SampleDicomFiles.writeStandardDicom(file, STUDY_UID, rowKeyUid, sop);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return Image360Record.builder()
                .domainId(DOMAIN)
                .seriesInstanceUid(rowKeyUid)
                .sopInstanceUid(sop)
                .documentPath(DOC_DIR)
                .documentName(name)
                .transportStatus(1)
                .parseStatus(1)
                .fileType("dcm")
                .storageId(141)
                .modality("CT")
                .sourceDocumentPath(sourcePath)
                .build();
    }

    private static Study seededStudy(int id, String uid) {
        Study study = new Study();
        study.setCommonStudyId(id);
        study.setHospitalId(5);
        study.setStudyInstanceUid(uid);
        study.setPatientId("pat-A");
        study.setStudyTime("00:00:00");
        study.setComments("");
        return study;
    }

    private static Series seededSeries(int id, int studyId, String uid, String studyUid) {
        Series series = new Series();
        series.setCommonSeriesId(id);
        series.setCommonStudyId(studyId);
        series.setStudyInstanceUid(studyUid);
        series.setSeriesInstanceUid(uid);
        series.setModality("CT");
        return series;
    }

    private static Image seededImage(String sop, int seriesId, String seriesUid, String name) {
        Image image = new Image();
        image.setSopInstanceUid(sop);
        image.setCommonSeriesId(seriesId);
        image.setSeriesInstanceUid(seriesUid);
        image.setDocumentPath(DOC_DIR);
        image.setDocumentName(name);
        image.setStorageId(141);
        return image;
    }

    /** 内存 Oracle（判据面与 MyBatis 实现一致：按 UID/SOP 等值过滤、
     *  插入回填序列 id、批量=逐行语义）；仅测试用 */
    private static final class InMemoryOracle implements OracleRegistrationRepository {
        final List<Study> studies = new ArrayList<Study>();
        final List<Series> series = new ArrayList<Series>();
        final List<Image> images = new ArrayList<Image>();
        private int nextStudyId = 7001;
        private int nextSeriesId = 8001;
        private int nextImageId = 9001;

        Image imageBySop(String sop) {
            for (Image image : images) {
                if (sop.equals(image.getSopInstanceUid())) {
                    return image;
                }
            }
            return null;
        }

        @Override
        public List<Study> findStudiesByInstanceUid(String studyInstanceUid) {
            List<Study> rows = new ArrayList<Study>();
            for (Study row : studies) {
                if (studyInstanceUid.equals(row.getStudyInstanceUid())) {
                    rows.add(row);
                }
            }
            return rows;
        }

        @Override
        public List<Study> findStudiesByInstanceUids(List<String> uids) {
            List<Study> rows = new ArrayList<Study>();
            for (Study row : studies) {
                if (uids.contains(row.getStudyInstanceUid())) {
                    rows.add(row);
                }
            }
            return rows;
        }

        @Override
        public List<Series> findSeriesByInstanceUid(String seriesInstanceUid) {
            List<Series> rows = new ArrayList<Series>();
            for (Series row : series) {
                if (seriesInstanceUid.equals(row.getSeriesInstanceUid())) {
                    rows.add(row);
                }
            }
            return rows;
        }

        @Override
        public List<Series> findSeriesByInstanceUids(List<String> seriesInstanceUids) {
            List<Series> rows = new ArrayList<Series>();
            for (Series row : series) {
                if (seriesInstanceUids.contains(row.getSeriesInstanceUid())) {
                    rows.add(row);
                }
            }
            return rows;
        }

        @Override
        public List<Image> findImagesBySopInstanceUid(String sopInstanceUid) {
            List<Image> rows = new ArrayList<Image>();
            for (Image row : images) {
                if (sopInstanceUid.equals(row.getSopInstanceUid())) {
                    rows.add(row);
                }
            }
            return rows;
        }

        @Override
        public List<Image> findImagesBySopInstanceUids(List<String> sops) {
            List<Image> rows = new ArrayList<Image>();
            for (Image row : images) {
                if (sops.contains(row.getSopInstanceUid())) {
                    rows.add(row);
                }
            }
            return rows;
        }

        @Override
        public List<Image> findImagesBySeriesInstanceUid(String seriesInstanceUid) {
            List<Image> rows = new ArrayList<Image>();
            for (Image row : images) {
                if (seriesInstanceUid.equals(row.getSeriesInstanceUid())) {
                    rows.add(row);
                }
            }
            return rows;
        }

        @Override
        public List<Integer> nextImageIds(int count) {
            List<Integer> ids = new ArrayList<Integer>(count);
            for (int i = 0; i < count; i++) {
                ids.add(nextImageId++);
            }
            return ids;
        }

        @Override
        public int insertStudy(Study study) {
            study.setCommonStudyId(nextStudyId++);
            studies.add(study);
            return 1;
        }

        @Override
        public int insertSeries(Series row) {
            row.setCommonSeriesId(nextSeriesId++);
            series.add(row);
            return 1;
        }

        @Override
        public int insertImage(Image image) {
            image.setCommonImageId(nextImageId++);
            images.add(image);
            return 1;
        }

        @Override
        public int insertImages(List<Image> batch) {
            for (Image image : batch) {
                image.setCommonImageId(nextImageId++);
            }
            images.addAll(batch);
            return batch.size();
        }
    }
}
