package com.ykys.dicomparser.application.verification;

import com.ykys.dicomparser.application.registration.RegisteredFileLocator;
import com.ykys.dicomparser.application.registration.RegistrationAlertPublisher;
import com.ykys.dicomparser.application.support.StatusMessageFormatter;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.config.SyncVerificationProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.MessageUpdateResult;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.RegistrationPlan;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.model.UkClaimRecord;
import com.ykys.dicomparser.domain.model.VerificationLevel;
import com.ykys.dicomparser.domain.model.VerificationResult;
import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;
import com.ykys.dicomparser.hospital.HospitalAdapterRegistry;
import com.ykys.dicomparser.hospital.Xxx11HospitalAdapter;
import com.ykys.dicomparser.hospital.Xxx2HospitalAdapter;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.OracleRegistrationRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 只读可见性验证（代码设计 12 章，v6）：分级检查、VIEWER 回落 FILE、
 * image360 独立期望源（Series 期望取注册计划/台账行集）、失败只告警不回退
 * REGISTERED、查询异常按未通过、非 dcm/未成功行不计期望、失败写
 * verify_remark（REGISTERED 守卫 + 固定前缀 + 复核通过自愈）与
 * availability.verify.failed 事件。
 */
class AvailabilityVerificationServiceTest {

    private static final String STUDY_UID = "1.2.840.113619.2.55.3.2831183777.781.1692954357.999";
    private static final String SERIES_UID = "1.2.840.113619.2.55.3.2831183777.781.1692954357.998";
    private static final String SOP_UID = "1.2.840.113619.2.55.3.2831183777.781.1692954357.997";
    // 旧链锚定形态（与注册事务测试同款样本）：库内检查行 936 形、
    // job 绑文件真值 692 形——直查恒 0 行
    private static final String LEGACY_STUDY_UID = "1.20260820172138.936.3312";
    private static final String DEVICE_STUDY_UID = "1.20260820172138.692.3312";
    // 变换档落库字面值（2026-09-24 写侧转化批）：真值 840 形第 3 段换字面量
    // 后的 Series 933 形/Study 936 形——Oracle 侧行集，job/台账恒绑真值
    private static final String TRANSFORMED_SERIES_UID = "1.2.933.113619.2.55.3.2831183777.781.1692954357.998";
    private static final String TRANSFORMED_STUDY_UID = "1.2.936.113619.2.55.3.2831183777.781.1692954357.999";

    @TempDir
    Path tempDir;

    private OracleRegistrationRepository oracleRepository;
    private Image360Repository image360Repository;
    private SyncSeriesRepository seriesRepository;
    private SyncJobRepository jobRepository;
    private SyncEventRepository eventRepository;
    private RegistrationAlertPublisher alertPublisher;
    private StatusMessageFormatter messageFormatter;
    private SyncMetrics metrics;
    private SyncVerificationProperties properties;
    private ThreadPoolTaskExecutor executor;
    private RegisteredFileLocator fileLocator;
    private com.ykys.dicomparser.port.UkClaimLedgerRepository ukClaimLedger;
    private AvailabilityVerificationService service;

    private SyncJob job;
    private HospitalProfile profile;

    @BeforeEach
    void setUp() {
        ukClaimLedger = Mockito.mock(com.ykys.dicomparser.port.UkClaimLedgerRepository.class);
        oracleRepository = Mockito.mock(OracleRegistrationRepository.class);
        image360Repository = Mockito.mock(Image360Repository.class);
        seriesRepository = Mockito.mock(SyncSeriesRepository.class);
        jobRepository = Mockito.mock(SyncJobRepository.class);
        eventRepository = Mockito.mock(SyncEventRepository.class);
        alertPublisher = Mockito.mock(RegistrationAlertPublisher.class);
        messageFormatter = new StatusMessageFormatter();
        metrics = new SyncMetrics();
        properties = new SyncVerificationProperties();
        properties.setEnabled(true); // 默认开；disabled 场景测试自行关闭
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(10);
        executor.setThreadNamePrefix("verify-test-");
        executor.initialize();
        fileLocator = Mockito.spy(testLocator());
        service = new AvailabilityVerificationService(properties, oracleRepository,
                image360Repository, seriesRepository, jobRepository, eventRepository,
                alertPublisher, messageFormatter, metrics, executor, fileLocator,
                Mockito.mock(com.ykys.dicomparser.application.registration.PublishedImageResolver.class),
                ukClaimLedger);
        job = registeredJob();
        profile = HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .storageId(141).finalRoot(tempDir.toString())
                .verificationLevel(VerificationLevel.FILE).build();
    }

    @Test
    void verifyAsyncDisabledSkipsEverything() {
        properties.setEnabled(false);
        service.verifyAsync(job, profile, plan(), "trace-1");
        awaitQuiescence();
        verifyNoInteractions(oracleRepository);
        verifyNoInteractions(eventRepository);
    }

    @Test
    void fullChainPassesAtFileLevel() throws Exception {
        Path imageFile = finalImageFile("data/xxx2/2026", "a.dcm");
        stubConsistentOracle(imageFile);

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed());
        assertEquals(VerificationLevel.FILE, result.getExecutedLevel());
        assertEquals(1, result.getCheckedSeries());
        assertEquals(1, result.getCheckedImages());
        verify(alertPublisher, never()).availabilityVerificationFailed(
                any(), any(), anyString(), anyString(), anyList());
        verify(eventRepository, never()).record(anyLong(), anyString(), anyString(), anyString());
        assertEquals(Long.valueOf(1L), metrics.snapshot().get(
                "sync_availability_verify_total{hospital=xxx2, level=FILE, outcome=passed}"));
    }

    @Test
    void verifyAsyncUsesPlanSeriesAsExpectation() throws Exception {
        properties.setEnabled(true);
        Path imageFile = finalImageFile("data/xxx2/2026", "a.dcm");
        stubConsistentOracle(imageFile);

        service.verifyAsync(job, profile, plan(), "trace-2");
        awaitQuiescence();

        // 期望 Series 取计划（台账行集）：不逐 Series 再查自有表，直接对 Oracle
        verify(oracleRepository).findSeriesByInstanceUid(SERIES_UID);
        verify(alertPublisher, never()).availabilityVerificationFailed(
                any(), any(), anyString(), anyString(), anyList());
    }

    @Test
    void studyMissingFailsDatabase() {
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.emptyList());

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(result.getFailures().get(0).contains("Study行数=0"));
    }

    // ==================== 锚定形态检查行解析（2026-09-22 外审 U2）====================

    @Test
    void anchoredLegacyStudyResolvesInImmediateVerification() throws Exception {
        // 注册锚定复用旧 Study（零写入 COMPLETE）后：Oracle 检查行是 936 形、
        // job 绑文件真值 692 形——直查恒 0 行。验证须经期望 Series 行归属
        // 反查锚定检查行（形态等价门禁），不得误报 Study行数=0
        finalImageFile("data/xxx2/2026", "a.dcm");
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        stubAnchoredLegacyOracle();

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "锚定形态应反查锚定检查行通过: " + result.getFailures());
        assertTrue(result.getNotes().toString().contains("锚定检查验证"));
        verify(alertPublisher, never()).availabilityVerificationFailed(
                any(), any(), anyString(), anyString(), anyList());
    }

    @Test
    void anchoredLegacyStudyResolvesInPeriodicRecheck() throws Exception {
        // 周期复核同入口同判据：期望取 sync_series 行集（行 UID 权威），
        // 锚定反查同样成立（只修即时传参救不了周期面，外审 U2 点名）
        finalImageFile("data/xxx2/2026", "a.dcm");
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        stubAnchoredLegacyOracle();
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(parsedSeries()));

        VerificationResult result = service.verifyRegistered(job, profile, "recheck-100");

        assertTrue(result.isPassed(), "周期复核应同反查判据通过: " + result.getFailures());
    }

    @Test
    void numericJobUidResolvesAnchoredDottedStudyViaNarrowChannel() throws Exception {
        // dr 纯数字真值（2026-09-24 窄通道批）：注册锚定 936 形旧 Study 后，
        // 验证按同一判据认领锚定检查行；Series 归属交叉核对仍全量执行
        finalImageFile("data/xxx2/2026", "a.dcm");
        job.setStudyInstanceUid("1147650");
        stubAnchoredLegacyOracle();

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "纯数字 job UID 应经窄通道认领锚定检查行: "
                + result.getFailures());
        assertTrue(result.getNotes().toString().contains("锚定检查验证"));
    }

    @Test
    void dottedJobUidAgainstNumericAnchorIsNotClaimed() {
        // 窄通道单向门：点分 job UID 撞数字锚行不认领（与注册同判据），
        // 维持 Study行数=0 正确失败信号
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.emptyList());
        Series numericStudy = new Series();
        numericStudy.setCommonStudyId(9999);
        numericStudy.setCommonSeriesId(8001);
        numericStudy.setStudyInstanceUid("1147650");
        numericStudy.setSeriesInstanceUid(SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(numericStudy));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(containedStartsWith(result, "Study行数=0"));
    }

    @Test
    void nonEquivalentAnchoredStudyIsNotClaimedAndFails() {
        // 反查到的 Series 行归属 Study 与 job UID 形态不等价（真不同检查/
        // 跨检查污染）：不得认领，维持 Study行数=0 失败——正确的失败信号，
        // 勿为过验证而放宽门禁
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.emptyList());
        Series foreign = new Series();
        foreign.setCommonStudyId(9999);
        foreign.setCommonSeriesId(8001);
        foreign.setStudyInstanceUid("1.20260820172138.936.9999");
        foreign.setSeriesInstanceUid(SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(foreign));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(containedStartsWith(result, "Study行数=0"));
        verify(alertPublisher).availabilityVerificationFailed(
                eq(job), eq(VerificationLevel.FILE), anyString(), any(), anyList());
    }

    // ==================== 变换档（2026-09-24 写侧转化批） ====================

    @Test
    void transformProfileVerifiesLiteralSeriesAndAnchoredLiteralStudy() throws Exception {
        // 变换档注册后 Oracle 侧全是字面值（Series 933 形/Study 936 形），
        // job/台账恒绑真值：Series 真值 0 行时按变换值再查（PATH 行集随之
        // 按字面 UID 取），检查行经锚定反查（形态等价门禁）；image360 期望
        // 源恒按真值（台账即真值），不做字面值查询
        finalImageFile("data/xxx2/2026", "a.dcm");
        profile = transformProfile();
        stubTransformedLiteralOracle();

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "变换档双键验证应通过: " + result.getFailures());
        assertTrue(result.getNotes().toString().contains("变换键Series命中"));
        assertTrue(result.getNotes().toString().contains("锚定检查验证"));
        // keep-old dcm（2026-10 扩展批）：PATH 期望源并集后字面桶参与查询
        //（空集不加期望，kept 行需 sop＋检查根前缀准入）——旧「恒不查字面
        // 桶」断言随语义升级作废
        verify(image360Repository).findByDomainAndSeries("dom", TRANSFORMED_SERIES_UID);
    }

    @Test
    void transformPlanVerificationDelegatesToLedgerExpectation() throws Exception {
        // 变换档注册事务把插入路径的计划行对象改写为字面值——计划不再承载
        // 文件真值，verifyWithPlan 改走台账行集（恒真值，与周期复核同源）
        finalImageFile("data/xxx2/2026", "a.dcm");
        profile = transformProfile();
        stubTransformedLiteralOracle();
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(parsedSeries()));

        service.verifyWithPlan(job, profile, planWithTransform(), "trace-4");

        assertEquals(Long.valueOf(1L), metrics.snapshot().get(
                "sync_availability_verify_total{hospital=xxx2, level=FILE, outcome=passed}"),
                "变换档计划验证应经台账行集通过");
        verify(seriesRepository).findByJob(100L);
    }

    @Test
    void nullTransformPlanKeepsPlanExpectationPath() throws Exception {
        // 未配变换：计划即真值，维持计划行集期望原路径——不落台账查询
        stubConsistentOracle(finalImageFile("data/xxx2/2026", "a.dcm"));

        service.verifyWithPlan(job, profile, plan(), "trace-5");

        assertEquals(Long.valueOf(1L), metrics.snapshot().get(
                "sync_availability_verify_total{hospital=xxx2, level=FILE, outcome=passed}"));
        verify(seriesRepository, never()).findByJob(anyLong());
    }

    @Test
    void transformProfileRawSeriesHitSkipsLiteralFallback() throws Exception {
        // 真值键命中（双写窗口认真值空间/锚定接管行集）：不做字面值再查——
        // 原始键优先，与注册事务同判据
        Path imageFile = finalImageFile("data/xxx2/2026", "a.dcm");
        profile = transformProfile();
        stubConsistentOracle(imageFile);

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "真值行集齐备应直接通过: " + result.getFailures());
        verify(oracleRepository, never()).findSeriesByInstanceUid(TRANSFORMED_SERIES_UID);
    }

    // ==================== keep-old dcm（2026-10 扩展批，v3.62：字面桶期望源并集
    //                      ＋SOP 锚定第四级）====================

    private static final String NEIGHBOR_SERIES_UID =
            "1.2.934.113619.2.55.3.2831183777.781.1692954357.995";

    /** keep-old 保留的字面桶 image360 行：series=L、1/1、sop 非空、
     *  sourceDocumentPath 落本检查根前缀（job 无发现根=裸检查根口径） */
    private static Image360Record keptLiteral360Row(String sop, String name, String sdp) {
        return Image360Record.builder().domainId("dom")
                .seriesInstanceUid(TRANSFORMED_SERIES_UID)
                .sopInstanceUid(sop)
                .documentPath("data/xxx2/2026").documentName(name)
                .storageId(141)
                .transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath(sdp).build();
    }

    @Test
    void claimedSeriesResolvesViaSopAnchorAndVerifies() throws Exception {
        // 认领形（R3 键错位）：{真值,字面} 双键皆空、实体挂邻号段合成键——
        // 验证第四级按本检查 image360 成功行 SOP 集锚定实体（与注册事务 SOP
        // 级认领同一判据），Study 经锚定反查；修复前认领形 job 验证误报
        // Series行数=0（验证假失败陷阱）。周期复核同判（无计划对象，期望源
        // 从 image360 自推导）
        finalImageFile("data/xxx2/2026", "a.dcm");
        profile = transformProfile();
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.emptyList());
        Study literalFormStudy = new Study();
        literalFormStudy.setCommonStudyId(7001);
        literalFormStudy.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(TRANSFORMED_STUDY_UID))
                .thenReturn(Collections.singletonList(literalFormStudy));
        Series claimed = new Series();
        claimed.setCommonStudyId(7001);
        claimed.setCommonSeriesId(8001);
        claimed.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        claimed.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(claimed));
        Image existing = oracleImage("data/xxx2/2026", "a.dcm");
        existing.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(existing));
        when(oracleRepository.findImagesBySeriesInstanceUid(NEIGHBOR_SERIES_UID))
                .thenReturn(Collections.singletonList(existing));
        // image360 期望源：真值桶（本链发布行，发布成注册死形态）
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));

        VerificationResult immediate = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(immediate.isPassed(), "认领形应经 SOP 锚定解析通过: "
                + immediate.getFailures());
        assertTrue(immediate.getNotes().toString().contains("SOP锚定Series命中"));
        assertTrue(immediate.getNotes().toString().contains("锚定检查验证"));
        assertEquals(1, immediate.getCheckedImages());

        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(parsedSeries()));
        VerificationResult recheck = service.verifyRegistered(job, profile, "recheck-c");
        assertTrue(recheck.isPassed(), "周期复核同判: " + recheck.getFailures());
    }

    // ==================== uk 认领证据批（v3.68，外审 R3 认领感知）====================

    @Test
    void partialClaimRowSkipsExamScopeCheckAndVerifiesByPresence() throws Exception {
        // 认领行挂他检查系列：跳过本检查归属/路径核对，但 FILE 仍须验证
        // Oracle 实际保留的对手资产；未认领行照常全链路核对。
        finalImageFile("xxx2/2026", "a.dcm");
        finalImageFile("data/xxx2/2026", "b.dcm");
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series(7001, 8001)));
        // 本检查系列名下只有未认领行（认领行挂他检查系列）
        Image normal = oracleImage("data/xxx2/2026", "b.dcm");
        normal.setSopInstanceUid(SOP_UID + ".2");
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(normal));
        // 在场核验批查：认领 SOP 返回他检查名下的行
        Image foreign = oracleImage("xxx2/2026", "a.dcm");
        foreign.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(foreign));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Arrays.asList(image360Row("xxx2/2026", "a.dcm"),
                        Image360Record.builder().domainId("dom").seriesInstanceUid(SERIES_UID)
                                .sopInstanceUid(SOP_UID + ".2")
                                .documentPath("data/xxx2/2026").documentName("b.dcm")
                                .storageId(141).transportStatus(1).parseStatus(1).fileType("dcm")
                                .sourceDocumentPath("/incoming/pacs/st-a/b.dcm").build()));
        when(ukClaimLedger.findByJob(100L)).thenReturn(Collections.singletonList(
                new UkClaimRecord(100L, "xxx2/2026/a.dcm", SOP_UID, null)));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "部分认领应按 Oracle 对手资产核验通过: " + result.getFailures());
        assertTrue(result.getNotes().toString().contains("uk认领在场核验通过"));
        assertFalse(result.getNotes().toString().contains("认领影像文件级核验未完成"),
                result.getNotes().toString());
        assertEquals(1, result.getCheckedImages());
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @Test
    void fullyClaimedRecheckSuppressesEmptyStudySeriesFailures() throws Exception {
        // 全认领 no-op 收口的 job 本检查 Oracle 合法零行：Study/Series
        // 空缺放行不代表跳过 FILE，对手 Oracle 资产实在且可读才算完整核验。
        finalImageFile("xxx2/2026", "a.dcm");
        stubFullyClaimedOracle(oracleImage("xxx2/2026", "a.dcm"));
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(parsedSeries()));

        VerificationResult result = service.verifyRegistered(job, profile, "recheck-claim");

        assertTrue(result.isPassed(), "全认领复核应放行: " + result.getFailures());
        assertTrue(result.getNotes().toString().contains("uk认领全量形态"));
        assertFalse(result.getNotes().toString().contains("认领影像文件级核验未完成"),
                result.getNotes().toString());
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @Test
    void reusedRegistrationRecheckUsesActualForeignKeysDespiteDuplicateUids() {
        stubReusedRegistration();
        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.DATABASE, "reused-proof");
        assertTrue(result.isPassed(), result.getFailures().toString());
    }

    @Test
    void reusedRegistrationRecheckRejectsOrphanAndWrongPatient() {
        stubReusedRegistration();
        when(oracleRepository.findStudiesByInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(study(9999)));
        VerificationResult orphan = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.DATABASE, "reused-orphan");
        assertFalse(orphan.isPassed());
        assertTrue(orphan.getFailures().toString().contains("关联的检查行缺失"));
        Study wrongPatient = study(7001);
        wrongPatient.setPatientId("other-patient");
        job.setPatientId("expected-patient");
        when(oracleRepository.findStudiesByInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(wrongPatient));
        assertFalse(service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.DATABASE, "reused-patient").isPassed());
    }

    @Test
    void reusedRegistrationRecheckStillRejectsMissingNewImage() {
        stubReusedRegistration();
        Image360Record missing = Image360Record.builder().domainId("dom").seriesInstanceUid(SERIES_UID)
                .sopInstanceUid("missing-new-sop").documentPath("xxx2/2026").documentName("new.dcm")
                .storageId(141).transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath("/incoming/pacs/st-a/new.dcm").build();
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Arrays.asList(image360Row("xxx2/2026", "a.dcm"), missing));
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series(7001, 8001)));
        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.DATABASE, "reused-mixed");
        assertFalse(result.isPassed());
        assertTrue(result.getFailures().toString().contains("Oracle缺影像行"));
    }

    private void stubReusedRegistration() {
        profile = HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .reuseExistingOracleRegistration(true).verificationLevel(VerificationLevel.DATABASE).build();
        Image existing = oracleImage("xxx2/2026", "a.dcm");
        existing.setCommonImageId(9001);
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(existing));
        List<Series> duplicateSeries = Arrays.asList(series(7001, 8001), series(9999, 9999));
        List<Study> duplicateStudies = Arrays.asList(study(7001), study(9999));
        when(oracleRepository.findSeriesByInstanceUids(anyList())).thenReturn(duplicateSeries);
        when(oracleRepository.findStudiesByInstanceUids(anyList())).thenReturn(duplicateStudies);
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID)).thenReturn(duplicateStudies);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID)).thenReturn(duplicateSeries);
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row("xxx2/2026", "a.dcm")));
        when(ukClaimLedger.findByJob(100L)).thenReturn(Collections.singletonList(
                new UkClaimRecord(100L, "xxx2/2026", SOP_UID, null)));
    }

    @Test
    void claimedSopMissingFromOracleFailsLoudly() {
        // v3.68 证据批（外审 R2/R3 收口面）：认领台账在而 Oracle 对手影像
        // 缺行＝证据不足——在场核验失败响亮，全认领形态的放行不掩盖缺行
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series(7001, 8001)));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.emptyList());
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.emptyList());
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row("xxx2/2026", "a.dcm")));
        when(ukClaimLedger.findByJob(100L)).thenReturn(Collections.singletonList(
                new UkClaimRecord(100L, "xxx2/2026/a.dcm", SOP_UID, null)));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(result.getFailures().toString().contains("认领影像Oracle缺行"));
    }

    @Test
    void claimedJobWithUnclaimedRowOnMissingSeriesFailsLoudly() throws Exception {
        // v3.69 证据批（外审 R1）：缺系列的期望行不得被「全认领」裁决短路——
        // 未认领行必须计入并逐 SOP 报缺、Series 空缺信号维持响亮（修复前：
        // 认领台账非空＋缺系列 continue 短路计数 → 零未认领 → 空缺放行
        // ＝真数据丢失漏报、周期复核假通过并清失败备注）
        finalImageFile("xxx2/2026", "a.dcm");
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.emptyList());
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.emptyList());
        Image foreign = oracleImage("xxx2/2026", "a.dcm");
        foreign.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(foreign));
        // 期望面两行：认领行（单独核验对手资产）＋未认领行（缺系列下仍须计数）
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Arrays.asList(image360Row("xxx2/2026", "a.dcm"),
                        Image360Record.builder().domainId("dom").seriesInstanceUid(SERIES_UID)
                                .sopInstanceUid(SOP_UID + ".2")
                                .documentPath("data/xxx2/2026").documentName("b.dcm")
                                .storageId(141).transportStatus(1).parseStatus(1).fileType("dcm")
                                .sourceDocumentPath("/incoming/pacs/st-a/b.dcm").build()));
        when(ukClaimLedger.findByJob(100L)).thenReturn(Collections.singletonList(
                new UkClaimRecord(100L, "xxx2/2026/a.dcm", SOP_UID, null)));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(result.getFailures().toString().contains("Series行数=0"));
        assertTrue(result.getFailures().toString().contains("Oracle缺影像行"));
    }

    @Test
    void claimedJobWithUnclaimedRowAndMissingStudyFailsLoudly() throws Exception {
        // v3.69 证据批（外审 R1 变体 2）：Study 行缺失同样不得被全认领裁决
        // 吞掉——期望面有未认领行即维持 Study行数=0 失败（锚定反查也拿不到
        // 系列行，anchored=null 维持原口径）
        finalImageFile("xxx2/2026", "a.dcm");
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.emptyList());
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.emptyList());
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.emptyList());
        Image foreign = oracleImage("xxx2/2026", "a.dcm");
        foreign.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(foreign));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Arrays.asList(image360Row("xxx2/2026", "a.dcm"),
                        Image360Record.builder().domainId("dom").seriesInstanceUid(SERIES_UID)
                                .sopInstanceUid(SOP_UID + ".2")
                                .documentPath("data/xxx2/2026").documentName("b.dcm")
                                .storageId(141).transportStatus(1).parseStatus(1).fileType("dcm")
                                .sourceDocumentPath("/incoming/pacs/st-a/b.dcm").build()));
        when(ukClaimLedger.findByJob(100L)).thenReturn(Collections.singletonList(
                new UkClaimRecord(100L, "xxx2/2026/a.dcm", SOP_UID, null)));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(result.getFailures().toString().contains("Study行数=0"));
        assertTrue(result.getFailures().toString().contains("Oracle缺影像行"));
    }

    @Test
    void claimedSopOpponentFileMissingFailsFileLevel() {
        // 全认领形态允许本检查 Study/Series 空缺，但认领 SOP 的 Oracle
        // 实体指向的文件缺失仍是真失败，不能拿 MySQL 路径代验或降为未验证。
        stubFullyClaimedOracle(oracleImage("xxx2/2026", "a.dcm"));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed(), "对手文件缺失应响亮失败（不得虚报 FILE 通过）");
        assertTrue(containedStartsWith(result, "认领影像对手文件缺失或不可读"));
        assertFalse(result.getNotes().toString().contains("认领影像文件级核验未完成"));
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @Test
    void claimedSopFileLevelFollowsOracleAssetWithoutMysqlSopLookup() throws Exception {
        // 同一 SOP：image360 记账仍指 A，claimed-elsewhere 后 Oracle 保留 B。
        // A 在/B 缺必须失败；A 缺/B 在必须完整通过，两个方向都不再 SOP 点查 MySQL。
        Path mysqlFile = finalImageFile("xxx2/2026", "a.dcm");
        stubFullyClaimedOracle(oracleImage("xxx2/2026", "b.dcm"));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row("xxx2/2026", "a.dcm")));

        VerificationResult oracleMissing = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "oracle-file-missing");

        assertTrue(Files.isReadable(mysqlFile));
        assertFalse(oracleMissing.isPassed(), "MySQL A 可读不能掩盖 Oracle B 丢失");
        assertTrue(containedStartsWith(oracleMissing, "认领影像对手文件缺失或不可读"));
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());

        Files.delete(mysqlFile);
        finalImageFile("xxx2/2026", "b.dcm");
        VerificationResult oraclePresent = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "oracle-file-present");

        assertFalse(Files.exists(mysqlFile));
        assertTrue(oraclePresent.isPassed(), "MySQL A 丢失不能误报 Oracle B 缺文件: "
                + oraclePresent.getFailures());
        assertEquals(VerificationLevel.FILE, oraclePresent.getExecutedLevel());
        assertFalse(oraclePresent.getNotes().toString().contains("认领影像文件级核验未完成"),
                oraclePresent.getNotes().toString());
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @Test
    void claimedSopOracleFileWithZeroBytesFailsFileLevel() throws Exception {
        Path oracleFile = finalImageFile("xxx2/2026", "b.dcm");
        Files.write(oracleFile, new byte[0]);
        stubFullyClaimedOracle(oracleImage("xxx2/2026", "b.dcm"));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "oracle-file-empty");

        assertFalse(result.isPassed());
        assertTrue(containedStartsWith(result, "认领影像对手文件大小为0"));
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @Test
    void claimedSopOracleFileDisappearingBeforeSizeReadFailsFileLevel() {
        stubFullyClaimedOracle(oracleImage("xxx2/2026", "b.dcm"));
        // 模拟可读性检查后文件被移走：保留真实定位和 Files.size，后者自然
        // 抛 NoSuchFileException，不能被「路径未知」的未验证分支吞掉。
        Mockito.doReturn(true).when(fileLocator).isReadableFile(any(Path.class));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "oracle-file-disappeared");

        assertFalse(result.isPassed());
        assertTrue(containedStartsWith(result, "认领影像对手文件大小读取失败"));
        assertFalse(result.getNotes().toString().contains("认领影像文件级核验未完成"));
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @ParameterizedTest
    @CsvSource({"141, 142", "141,", ",141", ","})
    void claimedSopUnknownStorageLeavesFileVerificationIncomplete(
            Integer profileStorageId, Integer oracleStorageId) {
        profile = HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .storageId(profileStorageId).finalRoot(tempDir.toString())
                .verificationLevel(VerificationLevel.FILE).build();
        Image foreign = oracleImage("xxx2/2026", "a.dcm");
        foreign.setStorageId(oracleStorageId);
        stubFullyClaimedOracle(foreign);

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "oracle-storage-unknown");

        assertTrue(result.isPassed(), "未知存储不能误报缺文件: " + result.getFailures());
        assertEquals(VerificationLevel.FILE, result.getExecutedLevel());
        assertTrue(result.getNotes().stream().anyMatch(note ->
                note.startsWith("认领影像文件级核验未完成") && note.contains("存储或路径契约外")),
                result.getNotes().toString());
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @Test
    void duplicateClaimedOracleRowsLeaveFileVerificationIncompleteInEitherOrder() throws Exception {
        finalImageFile("xxx2/2026", "b.dcm");
        Image readable = oracleImage("xxx2/2026", "b.dcm");
        Image missing = oracleImage("xxx2/2026", "c.dcm");
        stubFullyClaimedOracle(readable, missing);

        VerificationResult readableFirst = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "duplicate-readable-first");
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Arrays.asList(missing, readable));
        VerificationResult missingFirst = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "duplicate-missing-first");

        for (VerificationResult result : Arrays.asList(readableFirst, missingFirst)) {
            assertTrue(result.isPassed(), "Oracle 多行不得任选首行报缺: " + result.getFailures());
            assertEquals(VerificationLevel.FILE, result.getExecutedLevel());
            assertTrue(result.getNotes().stream().anyMatch(note ->
                    note.startsWith("认领影像文件级核验未完成") && note.contains("Oracle行不唯一")),
                    result.getNotes().toString());
        }
        assertEquals(readableFirst.getFailures(), missingFirst.getFailures());
        verifyNoInteractions(fileLocator);
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @Test
    void claimedSopWithoutFinalRootLeavesFileVerificationIncomplete() {
        profile = HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .storageId(141).verificationLevel(VerificationLevel.FILE).build();
        stubFullyClaimedOracle(oracleImage("xxx2/2026", "a.dcm"));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "oracle-root-unknown");

        assertTrue(result.isPassed(), "无 finalRoot 不能误报缺文件: " + result.getFailures());
        assertEquals(VerificationLevel.FILE, result.getExecutedLevel());
        assertTrue(result.getNotes().stream().anyMatch(note ->
                note.startsWith("认领影像文件级核验未完成") && note.contains("存储或路径契约外")),
                result.getNotes().toString());
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @Test
    void claimedSopOutsideOraclePathContractLeavesFileVerificationIncomplete() {
        // 默认锚是 xxx2，data/xxx2/... 无法通过 Oracle 专用路径往返校验。
        stubFullyClaimedOracle(oracleImage("data/xxx2/2026", "a.dcm"));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "oracle-path-outside-contract");

        assertTrue(result.isPassed(), "契约外路径不能误报缺文件: " + result.getFailures());
        assertEquals(VerificationLevel.FILE, result.getExecutedLevel());
        assertTrue(result.getNotes().stream().anyMatch(note ->
                note.startsWith("认领影像文件级核验未完成") && note.contains("存储或路径契约外")),
                result.getNotes().toString());
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @Test
    void claimedSopPathLevelChecksOnlyOraclePresenceWithoutFileAccess() {
        // Oracle 行在场但资产未落盘，PATH 级只核验在场，不触碰定位器或 FILE。
        stubFullyClaimedOracle(oracleImage("xxx2/2026", "b.dcm"));

        VerificationResult present = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.PATH, "claim-path-present");

        assertTrue(present.isPassed(), present.getFailures().toString());
        assertEquals(VerificationLevel.PATH, present.getExecutedLevel());
        assertTrue(present.getNotes().toString().contains("uk认领在场核验通过"));
        assertFalse(present.getNotes().toString().contains("认领影像文件级核验未完成"));

        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.emptyList());
        VerificationResult missing = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.PATH, "claim-path-missing");

        assertFalse(missing.isPassed());
        assertTrue(containedStartsWith(missing, "认领影像Oracle缺行"));
        verifyNoInteractions(fileLocator);
        verify(image360Repository, never()).findByDomainAndSop(anyString(), anyString());
    }

    @Test
    void keptLiteralRowsCountedInPathExpectation() throws Exception {
        // 字面桶可见性：变换档 PATH 期望源并集——真值桶（本链新发布行）∪
        // 字面桶（keep-old 保留的旧链成功行挂 L）都计入核对面，桶别分流
        //（真值行 dcm 口径/字面行保留口径 sop＋检查根前缀）
        finalImageFile("data/xxx2/2026", "t.dcm");
        finalImageFile("data/xxx2/2026", "l.dcm");
        profile = transformProfile();
        String sopLit = "1.2.840.113619.2.55.3.2831183777.781.1692954357.996";
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        Series literalSeries = series(7001, 8001);
        literalSeries.setSeriesInstanceUid(TRANSFORMED_SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(TRANSFORMED_SERIES_UID))
                .thenReturn(Collections.singletonList(literalSeries));
        Image truthImage = oracleImage("data/xxx2/2026", "t.dcm");
        Image litImage = oracleImage("data/xxx2/2026", "l.dcm");
        litImage.setSopInstanceUid(sopLit);
        litImage.setSeriesInstanceUid(TRANSFORMED_SERIES_UID);
        when(oracleRepository.findImagesBySeriesInstanceUid(TRANSFORMED_SERIES_UID))
                .thenReturn(Arrays.asList(truthImage, litImage));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "t.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", TRANSFORMED_SERIES_UID))
                .thenReturn(Collections.singletonList(keptLiteral360Row(
                        sopLit, "l.dcm", "/incoming/pacs/st-a/l.dcm")));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "字面桶 kept 行应计入期望并通过: "
                + result.getFailures());
        assertEquals(1, result.getCheckedSeries());
        assertEquals(2, result.getCheckedImages(), "真值 1＋字面 kept 1");
        assertTrue(result.getNotes().toString().contains("变换键Series命中"));
    }

    @Test
    void keptLiteralRowOutsideExamRootNotCounted() throws Exception {
        // 检查根前缀守卫：共享字面键的他检查行（来源路径不在本检查根下）不
        // 入期望面——不核对即不误报（前缀外行交给发布面归因管辖）
        finalImageFile("data/xxx2/2026", "t.dcm");
        profile = transformProfile();
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        Series literalSeries = series(7001, 8001);
        literalSeries.setSeriesInstanceUid(TRANSFORMED_SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(TRANSFORMED_SERIES_UID))
                .thenReturn(Collections.singletonList(literalSeries));
        when(oracleRepository.findImagesBySeriesInstanceUid(TRANSFORMED_SERIES_UID))
                .thenReturn(Collections.singletonList(oracleImage(
                        "data/xxx2/2026", "t.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "t.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", TRANSFORMED_SERIES_UID))
                .thenReturn(Collections.singletonList(keptLiteral360Row(
                        "sop-foreign", "l.dcm", "/other/study/l.dcm")));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "前缀外字面行不入期望不误报: "
                + result.getFailures());
        assertEquals(1, result.getCheckedImages());
    }

    @Test
    void sopAnchorCrossEntityNotClaimedAndFails() throws Exception {
        // SOP 集在库内分属多个 Series 实体＝真分歧不选边：第四级返回空，
        // 维持 Series行数=0 正确失败信号（只读哨兵不替注册事务响亮，
        // 宁可误报交人工）
        finalImageFile("data/xxx2/2026", "a.dcm");
        profile = transformProfile();
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));
        Image first = oracleImage("data/xxx2/2026", "a.dcm");
        first.setCommonSeriesId(8001);
        Image second = oracleImage("data/xxx2/2026", "a.dcm");
        second.setCommonSeriesId(8002);
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Arrays.asList(first, second));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(containedStartsWith(result, "Series行数=0"));
    }

    @Test
    void sopAnchorNonEquivalentStudyClaimsSeriesButFailsWithoutStudyRow() throws Exception {
        // v3.70 语义升级：认领实体归属 Study 与 job UID 形态不等价，但影像
        // 全集证据成立（期望 SOP 恰一行挂该实体）——系列行经 SOP 锚定认领
        //（不再维持 Series行数=0 假失败）；锚定检查行缺失（库内查无该形态
        // Study 行）仍正确失败——验证是只读哨兵，不替注册事务补行。fail 形态
        // 工厂不携带 notes，认领留痕断言只能落在失败面的形状上
        finalImageFile("data/xxx2/2026", "a.dcm");
        profile = transformProfile();
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.emptyList());
        Series claimed = new Series();
        claimed.setCommonStudyId(7001);
        claimed.setCommonSeriesId(8001);
        claimed.setStudyInstanceUid("1.20260820172138.936.9999");
        claimed.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(claimed));
        Image existing = oracleImage("data/xxx2/2026", "a.dcm");
        existing.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(existing));
        // 认领实体名下的影像可查（PATH 面一致），令唯一失败=锚定检查行缺失
        when(oracleRepository.findImagesBySeriesInstanceUid(NEIGHBOR_SERIES_UID))
                .thenReturn(Collections.singletonList(existing));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed(), "锚定检查行缺失必须失败: " + result.getFailures());
        assertTrue(containedStartsWith(result, "Study行数=0"),
                "锚定检查行缺失是唯一失败信号: " + result.getFailures());
        assertFalse(containedStartsWith(result, "Series行数=0"),
                "影像全集证据成立＝系列行经 SOP 锚定认领，不再误报: "
                        + result.getFailures());
    }

    // ==================== v3.70 modeB 影像证据认领（2026-10-12） ====================

    @Test
    void modebForeignAnchoredStudyToleratedByImageEvidenceVerifies() throws Exception {
        // modeB 44 注册后形态（v3.70 容忍锚定落库）：系列实体挂真值键、归属
        // Study 是源头不一致形态（尾段不同）——直查 0 行、反查形态不等价，
        // 影像全集证据（期望 SOP 恰一行挂该实体）成立＝容忍认领锚定检查行，
        // 备注「（形态不等价容忍）」留痕，不再误报 Study行数=0
        finalImageFile("data/xxx2/2026", "a.dcm");
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.emptyList());
        Series foreignOwned = new Series();
        foreignOwned.setCommonStudyId(1424488);
        foreignOwned.setCommonSeriesId(8001);
        foreignOwned.setStudyInstanceUid("1.20260820172138.936.9999");
        foreignOwned.setSeriesInstanceUid(SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(foreignOwned));
        Study foreignStudy = new Study();
        foreignStudy.setCommonStudyId(1424488);
        foreignStudy.setStudyInstanceUid("1.20260820172138.936.9999");
        when(oracleRepository.findStudiesByInstanceUid("1.20260820172138.936.9999"))
                .thenReturn(Collections.singletonList(foreignStudy));
        Image onEntity = oracleImage("data/xxx2/2026", "a.dcm");
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(onEntity));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(onEntity));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "modeB 容忍形态应经影像全集证据锚定通过: "
                + result.getFailures());
        assertTrue(result.getNotes().toString().contains("锚定检查验证"));
        assertTrue(result.getNotes().toString().contains("（形态不等价容忍）"));
        assertEquals(1, result.getCheckedImages());
        verify(alertPublisher, never()).availabilityVerificationFailed(
                any(), any(), anyString(), anyString(), anyList());
    }

    @Test
    void modebAnchorPartialImageEvidenceNotClaimedAndFails() throws Exception {
        // 证据不全（期望两 SOP 库内只一行挂实体）＝不认领：维持 Study行数=0
        // 正确失败信号＋缺行照常响亮——只读哨兵不替注册事务放宽门禁
        finalImageFile("data/xxx2/2026", "a.dcm");
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.emptyList());
        Series foreignOwned = new Series();
        foreignOwned.setCommonStudyId(1424488);
        foreignOwned.setCommonSeriesId(8001);
        foreignOwned.setStudyInstanceUid("1.20260820172138.936.9999");
        foreignOwned.setSeriesInstanceUid(SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(foreignOwned));
        Image partial = oracleImage("data/xxx2/2026", "a.dcm");
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(partial));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(partial));
        Image360Record secondRow = Image360Record.builder().domainId("dom")
                .seriesInstanceUid(SERIES_UID)
                .sopInstanceUid("1.2.840.113619.2.55.3.2831183777.781.1692954357.996")
                .documentPath("data/xxx2/2026").documentName("b.dcm")
                .storageId(141).transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath("/incoming/pacs/st-a/b.dcm").build();
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Arrays.asList(image360Row("data/xxx2/2026", "a.dcm"),
                        secondRow));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(containedStartsWith(result, "Study行数=0"));
        assertTrue(containedStartsWith(result, "Oracle缺影像行"));
        assertEquals(2, result.getCheckedImages());
    }

    @Test
    void modebJobStudyRowPresentSopAnchoredSeriesToleratedVerifies() throws Exception {
        // v3.72 R2：job 直查 Study X 在场（注册锚定了 X 的既有行，系列经
        // 认领门禁第三通道全集证据容忍认领在 Y 名下＝注册已知形态）——
        // 直查非空不再解析锚定 Study，系列行经第四级 SOP 锚定命中 Y 实体，
        // 归属核对按锚定检查分流备注留痕不判失败（修复前必报
        // 「Series归属不符」且周期复核同入口无法自愈）；直查/变换/孪生命中
        // 与多行等不确定信号的归属检查照旧响亮
        finalImageFile("data/xxx2/2026", "a.dcm");
        profile = transformProfile();
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        Study jobStudy = new Study();
        jobStudy.setCommonStudyId(7001);
        jobStudy.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.singletonList(jobStudy));
        // v3.73：容忍认领的归属裁决要求实际锚定检查行唯一在场——注册锚定
        // 环本就要求 Y 行存在唯一，此处按注册落库现实补桩
        Study foreignStudy = new Study();
        foreignStudy.setCommonStudyId(1424488);
        foreignStudy.setStudyInstanceUid("1.20260820172138.936.9999");
        when(oracleRepository.findStudiesByInstanceUid("1.20260820172138.936.9999"))
                .thenReturn(Collections.singletonList(foreignStudy));
        // 计划系列真值/字面键均无行——认领实体挂邻号段合成键、归属 Y
        Series claimedEntity = new Series();
        claimedEntity.setCommonStudyId(1424488);
        claimedEntity.setCommonSeriesId(8001);
        claimedEntity.setStudyInstanceUid("1.20260820172138.936.9999");
        claimedEntity.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(claimedEntity));
        Image onEntity = oracleImage("data/xxx2/2026", "a.dcm");
        onEntity.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(onEntity));
        when(oracleRepository.findImagesBySeriesInstanceUid(NEIGHBOR_SERIES_UID))
                .thenReturn(Collections.singletonList(onEntity));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "job 直查 Study 在场的容忍认领形态应通过: "
                + result.getFailures());
        assertTrue(result.getNotes().toString().contains("SOP锚定Series命中"));
        assertTrue(result.getNotes().toString()
                .contains("Series归属=锚定检查（形态不等价容忍）"));
        assertFalse(containedStartsWith(result, "Series归属不符"));
        assertEquals(1, result.getCheckedImages());
    }

    // ==================== v3.73 归属统一裁决（2026-10-12 外审 R2/R3 修复） ====================

    /** 容忍认领共用桩：job 直查 Study X 在场、计划系列经 SOP 锚定命中 Y 实体
     *  （全集证据成立）、Y 检查行按 yStudies 桩（空参＝不桩，验缺行形态） */
    private void stubToleratedClaimOnForeignStudy(Study... yStudies) throws Exception {
        finalImageFile("data/xxx2/2026", "a.dcm");
        profile = transformProfile();
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        Study jobStudy = new Study();
        jobStudy.setCommonStudyId(7001);
        jobStudy.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.singletonList(jobStudy));
        Series claimedEntity = new Series();
        claimedEntity.setCommonStudyId(1424488);
        claimedEntity.setCommonSeriesId(8001);
        claimedEntity.setStudyInstanceUid("1.20260820172138.936.9999");
        claimedEntity.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(claimedEntity));
        Image onEntity = oracleImage("data/xxx2/2026", "a.dcm");
        onEntity.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(onEntity));
        when(oracleRepository.findImagesBySeriesInstanceUid(NEIGHBOR_SERIES_UID))
                .thenReturn(Collections.singletonList(onEntity));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));
        if (yStudies.length > 0) {
            when(oracleRepository.findStudiesByInstanceUid("1.20260820172138.936.9999"))
                    .thenReturn(Arrays.asList(yStudies));
        }
    }

    @Test
    void toleratedClaimWithAnchoredStudyRowMissingFailsLoudly() throws Exception {
        // v3.73 R2-1：分流容忍只证明了系列实体的全集证据，没证明实际锚定
        // 检查行在场——Y 行缺失（注册锚定环必落 Y 行，缺失=后续删除/异常）
        // 时不得放行：归属不符恢复响亮＋锚定检查行数显式报缺（修复前 note
        // 掩盖归属交叉检查，FILE 假通过）
        stubToleratedClaimOnForeignStudy();

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed(), "锚定检查行缺失不得容忍放行: " + result.getFailures());
        assertTrue(containedStartsWith(result, "Series归属不符"));
        assertTrue(containedStartsWith(result, "Series锚定检查行数=0"));
        assertFalse(result.getNotes().toString()
                .contains("Series归属=锚定检查（形态不等价容忍）"));
    }

    @Test
    void toleratedClaimWithDuplicateAnchoredStudyRowsFailsLoudly() throws Exception {
        // v3.73 R2-2：Y 同 UID 多行（不同 ID）＝锚定检查身份歧义，同款响亮
        //（修复前复核只查 X，Y 的歧义完全不被发现，FILE 假通过）
        Study first = new Study();
        first.setCommonStudyId(1424488);
        first.setStudyInstanceUid("1.20260820172138.936.9999");
        Study second = new Study();
        second.setCommonStudyId(1424489);
        second.setStudyInstanceUid("1.20260820172138.936.9999");
        stubToleratedClaimOnForeignStudy(first, second);

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed(), "锚定检查行歧义不得容忍放行: " + result.getFailures());
        assertTrue(containedStartsWith(result, "Series归属不符"));
        assertTrue(containedStartsWith(result, "Series锚定检查行数=2"));
    }

    @Test
    void independentForeignStudyCandidatesCannotVerifyAsOneUnclaimedExam() throws Exception {
        // v3.73 R2-3：job 直查空、A/B 两系列各自经 SOP 锚定到不等价 Y/Z——
        // 没有统一 Study 的期望集不得判通过（原跨检查守卫语义）；锚定解析
        // 先吃 Y 后，B/Z 的归属冲突也不得分流豁免（修复前 v3.72 标志放过
        // B，FILE 假通过）
        finalImageFile("data/xxx2/2026", "a.dcm");
        finalImageFile("data/xxx2/2026", "b.dcm");
        profile = transformProfile();
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.emptyList());
        String series2 = SERIES_UID + ".2";
        String sop2 = SOP_UID + ".2";
        Series ySeries = new Series();
        ySeries.setCommonStudyId(1424488);
        ySeries.setCommonSeriesId(8001);
        ySeries.setStudyInstanceUid("1.20260820172138.936.9999");
        ySeries.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        Series zSeries = new Series();
        zSeries.setCommonStudyId(1424489);
        zSeries.setCommonSeriesId(8002);
        zSeries.setStudyInstanceUid("1.20260820172138.936.8888");
        zSeries.setSeriesInstanceUid(NEIGHBOR_SERIES_UID + "9");
        when(oracleRepository.findSeriesByInstanceUids(anyList())).thenAnswer(invocation -> {
            List<String> uids = invocation.getArgument(0);
            List<Series> rows = new java.util.ArrayList<Series>();
            for (String uid : uids) {
                if (NEIGHBOR_SERIES_UID.equals(uid)) {
                    rows.add(ySeries);
                }
                if ((NEIGHBOR_SERIES_UID + "9").equals(uid)) {
                    rows.add(zSeries);
                }
            }
            return rows;
        });
        Image yImage = oracleImage("data/xxx2/2026", "a.dcm");
        yImage.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        Image zImage = oracleImage("data/xxx2/2026", "b.dcm");
        zImage.setSopInstanceUid(sop2);
        zImage.setSeriesInstanceUid(NEIGHBOR_SERIES_UID + "9");
        zImage.setCommonSeriesId(8002);
        when(oracleRepository.findImagesBySopInstanceUids(anyList())).thenAnswer(invocation -> {
            List<String> sops = invocation.getArgument(0);
            List<Image> rows = new java.util.ArrayList<Image>();
            for (String sop : sops) {
                if (SOP_UID.equals(sop)) {
                    rows.add(yImage);
                }
                if (sop2.equals(sop)) {
                    rows.add(zImage);
                }
            }
            return rows;
        });
        when(oracleRepository.findImagesBySeriesInstanceUid(NEIGHBOR_SERIES_UID))
                .thenReturn(Collections.singletonList(yImage));
        when(oracleRepository.findImagesBySeriesInstanceUid(NEIGHBOR_SERIES_UID + "9"))
                .thenReturn(Collections.singletonList(zImage));
        Study yStudy = new Study();
        yStudy.setCommonStudyId(1424488);
        yStudy.setStudyInstanceUid("1.20260820172138.936.9999");
        when(oracleRepository.findStudiesByInstanceUid("1.20260820172138.936.9999"))
                .thenReturn(Collections.singletonList(yStudy));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", series2))
                .thenReturn(Collections.singletonList(Image360Record.builder()
                        .domainId("dom").seriesInstanceUid(series2)
                        .sopInstanceUid(sop2)
                        .documentPath("data/xxx2/2026").documentName("b.dcm")
                        .storageId(141).transportStatus(1).parseStatus(1).fileType("dcm")
                        .sourceDocumentPath("/incoming/pacs/st-a/b.dcm").build()));

        VerificationResult result = service.verifyExpectation(job, profile,
                Arrays.asList(SERIES_UID, series2), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed(), "两不等价锚定检查不得判一次检查通过: "
                + result.getFailures());
        assertTrue(containedStartsWith(result, "Series归属不符"));
        assertFalse(result.getNotes().toString()
                .contains("Series归属=锚定检查（形态不等价容忍）"),
                "锚定解析先吃 Y 也不得分流豁免 B/Z 冲突");
        assertEquals(2, result.getCheckedImages());
    }

    @Test
    void directSeriesModeBWithExistingJobStudyAlsoVerifies() throws Exception {
        // v3.73 R3（父版本同款残留）：系列真值键直查命中 Y 实体（不经第四级
        // SOP 锚定）＋ job 直查 Study X 在场——全集证据成立时与 SOP 锚定
        // 命中同判容忍（修复前容忍标志只在第四级置位，直查命中恒报
        // 「Series归属不符」假失败，注册成功后复核不自愈）
        finalImageFile("data/xxx2/2026", "a.dcm");
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        Study jobStudy = new Study();
        jobStudy.setCommonStudyId(7001);
        jobStudy.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.singletonList(jobStudy));
        Series foreignOwned = new Series();
        foreignOwned.setCommonStudyId(1424488);
        foreignOwned.setCommonSeriesId(8001);
        foreignOwned.setStudyInstanceUid("1.20260820172138.936.9999");
        foreignOwned.setSeriesInstanceUid(SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(foreignOwned));
        Study foreignStudy = new Study();
        foreignStudy.setCommonStudyId(1424488);
        foreignStudy.setStudyInstanceUid("1.20260820172138.936.9999");
        when(oracleRepository.findStudiesByInstanceUid("1.20260820172138.936.9999"))
                .thenReturn(Collections.singletonList(foreignStudy));
        Image onEntity = oracleImage("data/xxx2/2026", "a.dcm");
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(onEntity));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(onEntity));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "直查命中的 modeB 形态应同判容忍通过: "
                + result.getFailures());
        assertTrue(result.getNotes().toString()
                .contains("Series归属=锚定检查（形态不等价容忍）"));
        assertFalse(containedStartsWith(result, "Series归属不符"));
        assertEquals(1, result.getCheckedImages());
    }

    // ==================== v3.74 归属裁决补全（2026-10-12 外审 R1/R2/R3）====================

    @Test
    void mixedDirectOwnAndToleratedSeriesMustNotPassTogether() throws Exception {
        // v3.74 R1：job 直查 Study X 在场，系列 A 直查命中异检查 Y（全集证据
        // 成立）、系列 B 直查命中 X 本检查——own＋tolerated 混存＝期望内系列
        // 分属两个检查（注册锚定环同判拒绝「跨多个检查」），容忍子集自身
        // 锚定一致也不放行（修复前 B/X 被提前跳过、A/Y 作为唯一容忍锚放行，
        // FILE 假通过）。正倒序同判：收集在循环后统一裁决，不依赖期望序
        finalImageFile("data/xxx2/2026", "a.dcm");
        finalImageFile("data/xxx2/2026", "b.dcm");
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        Study jobStudy = new Study();
        jobStudy.setCommonStudyId(7001);
        jobStudy.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.singletonList(jobStudy));
        String series2 = SERIES_UID + ".2";
        String sop2 = SOP_UID + ".2";
        Series ySeries = new Series();
        ySeries.setCommonStudyId(1424488);
        ySeries.setCommonSeriesId(8001);
        ySeries.setStudyInstanceUid("1.20260820172138.936.9999");
        ySeries.setSeriesInstanceUid(SERIES_UID);
        Series ownSeries = new Series();
        ownSeries.setCommonStudyId(7001);
        ownSeries.setCommonSeriesId(8002);
        ownSeries.setStudyInstanceUid(DEVICE_STUDY_UID);
        ownSeries.setSeriesInstanceUid(series2);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(ySeries));
        when(oracleRepository.findSeriesByInstanceUid(series2))
                .thenReturn(Collections.singletonList(ownSeries));
        Study yStudy = new Study();
        yStudy.setCommonStudyId(1424488);
        yStudy.setStudyInstanceUid("1.20260820172138.936.9999");
        when(oracleRepository.findStudiesByInstanceUid("1.20260820172138.936.9999"))
                .thenReturn(Collections.singletonList(yStudy));
        Image yImage = oracleImage("data/xxx2/2026", "a.dcm");
        Image ownImage = oracleImage("data/xxx2/2026", "b.dcm");
        ownImage.setSopInstanceUid(sop2);
        ownImage.setCommonSeriesId(8002);
        ownImage.setSeriesInstanceUid(series2);
        when(oracleRepository.findImagesBySopInstanceUids(anyList())).thenAnswer(invocation -> {
            List<String> sops = invocation.getArgument(0);
            List<Image> rows = new java.util.ArrayList<Image>();
            for (String sop : sops) {
                if (SOP_UID.equals(sop)) {
                    rows.add(yImage);
                }
                if (sop2.equals(sop)) {
                    rows.add(ownImage);
                }
            }
            return rows;
        });
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(yImage));
        when(oracleRepository.findImagesBySeriesInstanceUid(series2))
                .thenReturn(Collections.singletonList(ownImage));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", series2))
                .thenReturn(Collections.singletonList(Image360Record.builder()
                        .domainId("dom").seriesInstanceUid(series2)
                        .sopInstanceUid(sop2)
                        .documentPath("data/xxx2/2026").documentName("b.dcm")
                        .storageId(141).transportStatus(1).parseStatus(1).fileType("dcm")
                        .sourceDocumentPath("/incoming/pacs/st-a/b.dcm").build()));

        for (List<String> order : Arrays.asList(Arrays.asList(SERIES_UID, series2),
                Arrays.asList(series2, SERIES_UID))) {
            VerificationResult result = service.verifyExpectation(job, profile,
                    order, VerificationLevel.FILE, "trace-1");

            assertFalse(result.isPassed(), "own＋tolerated 混存不得放行: " + result.getFailures());
            assertEquals(1, result.getFailures().size(),
                    "混合分裂只报异检查系列归属不符: " + result.getFailures());
            assertTrue(containedStartsWith(result, "Series归属不符 uid="));
            assertFalse(result.getNotes().toString()
                    .contains("Series归属=锚定检查（形态不等价容忍）"),
                    "混合分裂不得记容忍备注");
        }
    }

    @ParameterizedTest
    @CsvSource({"empty, true", "failed, true", "attachment, true", "foreign-root, true",
            "qualified, false", "literal, false", "missing-sop, false"})
    void attributionUsesQualifiedImagesIncludingKeptLiteralRows(String kind, boolean shouldPass)
            throws Exception {
        Study anchor = new Study();
        anchor.setCommonStudyId(1424488);
        anchor.setStudyInstanceUid("1.20260820172138.936.9999");
        stubToleratedClaimOnForeignStudy(anchor);
        String ownUid = SERIES_UID + ".2";
        Series ownSeries = series(7001, 8002);
        ownSeries.setSeriesInstanceUid(ownUid);
        ownSeries.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findSeriesByInstanceUid(ownUid))
                .thenReturn(Collections.singletonList(ownSeries));
        Image360Record row = image360Row("data/xxx2/2026", "b.dcm").toBuilder()
                .seriesInstanceUid(ownUid).sopInstanceUid(SOP_UID + ".2").build();
        String bucketUid = ownUid;
        if ("failed".equals(kind)) row = row.toBuilder().parseStatus(0).build();
        if ("attachment".equals(kind)) row = row.toBuilder().fileType("jpg").build();
        if ("foreign-root".equals(kind)) {
            row = row.toBuilder().sourceDocumentPath("/other/study/b.dcm").build();
        }
        if ("missing-sop".equals(kind)) row = row.toBuilder().sopInstanceUid(null).build();
        if ("literal".equals(kind)) {
            bucketUid = OracleWriteTransform.from(profile).applySeriesUid(ownUid);
            row = row.toBuilder().seriesInstanceUid(bucketUid).fileType("11").build();
        }
        if (!"empty".equals(kind)) {
            when(image360Repository.findByDomainAndSeries("dom", bucketUid))
                    .thenReturn(Collections.singletonList(row));
        }
        if ("qualified".equals(kind) || "literal".equals(kind)) {
            finalImageFile("data/xxx2/2026", "b.dcm");
            Image ownImage = oracleImage("data/xxx2/2026", "b.dcm");
            ownImage.setSopInstanceUid(SOP_UID + ".2");
            ownImage.setCommonSeriesId(8002);
            ownImage.setSeriesInstanceUid(ownUid);
            when(oracleRepository.findImagesBySeriesInstanceUid(ownUid))
                    .thenReturn(Collections.singletonList(ownImage));
        }
        for (List<String> order : Arrays.asList(Arrays.asList(SERIES_UID, ownUid),
                Arrays.asList(ownUid, SERIES_UID))) {
            VerificationResult result = service.verifyExpectation(job, profile,
                    order, VerificationLevel.FILE, "qualified-attribution");
            assertEquals(shouldPass, result.isPassed(), kind + ": " + result.getFailures());
            if (shouldPass) {
                assertEquals(1, result.getCheckedImages());
            } else {
                assertTrue(containedStartsWith(result, "Series归属不符"), result.getFailures().toString());
                assertEquals(2, result.getCheckedImages());
            }
        }
    }

    @Test
    void directToleratedAnchorStudyIdMismatchFailsLoudly() throws Exception {
        // v3.74 R2（直查命中分支）：Y 行按 UID 唯一在场，但数字 ID 已非系列
        // 挂接的父 ID（无任何 Study 实体承接系列引用）＝悬空——UID 行数核对
        // 补不上 ID 关联一致性：归属不符恢复响亮＋行 ID 不符显式报（修复前
        // 唯一行即放行，FILE 假通过）
        finalImageFile("data/xxx2/2026", "a.dcm");
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        Study jobStudy = new Study();
        jobStudy.setCommonStudyId(7001);
        jobStudy.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.singletonList(jobStudy));
        Series foreignOwned = new Series();
        foreignOwned.setCommonStudyId(1424488);
        foreignOwned.setCommonSeriesId(8001);
        foreignOwned.setStudyInstanceUid("1.20260820172138.936.9999");
        foreignOwned.setSeriesInstanceUid(SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(foreignOwned));
        Study driftedStudy = new Study();
        driftedStudy.setCommonStudyId(1424999);
        driftedStudy.setStudyInstanceUid("1.20260820172138.936.9999");
        when(oracleRepository.findStudiesByInstanceUid("1.20260820172138.936.9999"))
                .thenReturn(Collections.singletonList(driftedStudy));
        Image onEntity = oracleImage("data/xxx2/2026", "a.dcm");
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(onEntity));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(onEntity));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed(), "系列挂接父 ID 无人承接不得容忍放行: "
                + result.getFailures());
        assertTrue(containedStartsWith(result, "Series归属不符"));
        assertTrue(containedStartsWith(result, "Series锚定检查行ID不符"));
        assertTrue(result.getFailures().toString().contains("studyId库内=1424999"));
        assertTrue(result.getFailures().toString().contains("studyId系列挂接=1424488"));
        assertFalse(result.getNotes().toString()
                .contains("Series归属=锚定检查（形态不等价容忍）"));
    }

    @Test
    void sopAnchoredToleratedAnchorStudyIdMismatchFailsLoudly() throws Exception {
        // v3.74 R2（SOP 锚定命中分支，父版本同款残留）：系列经第四级解析命中
        // Y 实体、Y 行 UID 唯一但 ID 已换号——与直查命中同判响亮，不因命中
        // 层级放行
        Study driftedStudy = new Study();
        driftedStudy.setCommonStudyId(1424999);
        driftedStudy.setStudyInstanceUid("1.20260820172138.936.9999");
        stubToleratedClaimOnForeignStudy(driftedStudy);

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed(), "SOP 锚定命中的 ID 不符同判响亮: "
                + result.getFailures());
        assertTrue(containedStartsWith(result, "Series归属不符"));
        assertTrue(containedStartsWith(result, "Series锚定检查行ID不符"));
        assertFalse(result.getNotes().toString()
                .contains("Series归属=锚定检查（形态不等价容忍）"));
    }

    @Test
    void allClaimedSeriesSkipAttributionAndAnchorResolutionVerifies() throws Exception {
        // v3.74 R3：全量认领（两系列全部准入期望 SOP 均在台账）、自有
        // Study/Series 零行、资产分别在异检查 Y/Z——系列不进锚定选择与
        // 归属统一裁决，结论由认领在场核验＋对手文件核验承载（修复前从 A
        // 反查 Y 当验证对象、B/Z 撞「Series归属不符」，周期复核不自愈）
        finalImageFile("xxx2/2026", "a.dcm");
        finalImageFile("xxx2/2026", "b.dcm");
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.emptyList());
        String series2 = SERIES_UID + ".2";
        String sop2 = SOP_UID + ".2";
        Series ySeries = new Series();
        ySeries.setCommonStudyId(1424488);
        ySeries.setCommonSeriesId(8001);
        ySeries.setStudyInstanceUid("1.20260820172138.936.9999");
        ySeries.setSeriesInstanceUid(SERIES_UID);
        Series zSeries = new Series();
        zSeries.setCommonStudyId(1424489);
        zSeries.setCommonSeriesId(8002);
        zSeries.setStudyInstanceUid("1.20260820172138.936.8888");
        zSeries.setSeriesInstanceUid(series2);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(ySeries));
        when(oracleRepository.findSeriesByInstanceUid(series2))
                .thenReturn(Collections.singletonList(zSeries));
        Image yImage = oracleImage("xxx2/2026", "a.dcm");
        Image zImage = oracleImage("xxx2/2026", "b.dcm");
        zImage.setSopInstanceUid(sop2);
        zImage.setCommonSeriesId(8002);
        zImage.setSeriesInstanceUid(series2);
        when(oracleRepository.findImagesBySopInstanceUids(anyList())).thenAnswer(invocation -> {
            List<String> sops = invocation.getArgument(0);
            List<Image> rows = new java.util.ArrayList<Image>();
            for (String sop : sops) {
                if (SOP_UID.equals(sop)) {
                    rows.add(yImage);
                }
                if (sop2.equals(sop)) {
                    rows.add(zImage);
                }
            }
            return rows;
        });
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(yImage));
        when(oracleRepository.findImagesBySeriesInstanceUid(series2))
                .thenReturn(Collections.singletonList(zImage));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", series2))
                .thenReturn(Collections.singletonList(Image360Record.builder()
                        .domainId("dom").seriesInstanceUid(series2)
                        .sopInstanceUid(sop2)
                        .documentPath("data/xxx2/2026").documentName("b.dcm")
                        .storageId(141).transportStatus(1).parseStatus(1).fileType("dcm")
                        .sourceDocumentPath("/incoming/pacs/st-a/b.dcm").build()));
        when(ukClaimLedger.findByJob(100L)).thenReturn(Arrays.asList(
                new UkClaimRecord(100L, "xxx2/2026/a.dcm", SOP_UID, null),
                new UkClaimRecord(100L, "xxx2/2026/b.dcm", sop2, null)));

        VerificationResult result = service.verifyExpectation(job, profile,
                Arrays.asList(SERIES_UID, series2), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "全量认领零自有结构按认领资产核验通过: "
                + result.getFailures());
        assertTrue(result.getNotes().toString().contains("uk认领全量形态"));
        assertTrue(result.getNotes().toString().contains("uk认领在场核验通过 2 影像"));
        assertFalse(containedStartsWith(result, "Series归属不符"),
                "纯认领系列不进本检查归属裁决");
        assertFalse(result.getNotes().toString()
                .contains("Series归属=锚定检查（形态不等价容忍）"));
    }

    @Test
    void mixedOwnSeriesAndFullyClaimedForeignSeriesVerifies() throws Exception {
        // v3.74 R3 对照：混合形态——A 全量认领挂异检查 Y（台账承载）、B 本
        // 检查系列挂 X——A 不进归属裁决后 own 判定不被认领系列干扰整体通过，
        // B 的未认领期望照常全量核对（排除不得吞掉本检查核验面）
        finalImageFile("data/xxx2/2026", "a.dcm");
        finalImageFile("xxx2/2026", "a.dcm");
        finalImageFile("data/xxx2/2026", "b.dcm");
        job.setStudyInstanceUid(DEVICE_STUDY_UID);
        Study jobStudy = new Study();
        jobStudy.setCommonStudyId(7001);
        jobStudy.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.singletonList(jobStudy));
        String series2 = SERIES_UID + ".2";
        String sop2 = SOP_UID + ".2";
        Series ySeries = new Series();
        ySeries.setCommonStudyId(1424488);
        ySeries.setCommonSeriesId(8001);
        ySeries.setStudyInstanceUid("1.20260820172138.936.9999");
        ySeries.setSeriesInstanceUid(SERIES_UID);
        Series ownSeries = new Series();
        ownSeries.setCommonStudyId(7001);
        ownSeries.setCommonSeriesId(8002);
        ownSeries.setStudyInstanceUid(DEVICE_STUDY_UID);
        ownSeries.setSeriesInstanceUid(series2);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(ySeries));
        when(oracleRepository.findSeriesByInstanceUid(series2))
                .thenReturn(Collections.singletonList(ownSeries));
        Image yImage = oracleImage("xxx2/2026", "a.dcm");
        Image ownImage = oracleImage("data/xxx2/2026", "b.dcm");
        ownImage.setSopInstanceUid(sop2);
        ownImage.setCommonSeriesId(8002);
        ownImage.setSeriesInstanceUid(series2);
        when(oracleRepository.findImagesBySopInstanceUids(anyList())).thenAnswer(invocation -> {
            List<String> sops = invocation.getArgument(0);
            List<Image> rows = new java.util.ArrayList<Image>();
            for (String sop : sops) {
                if (SOP_UID.equals(sop)) {
                    rows.add(yImage);
                }
                if (sop2.equals(sop)) {
                    rows.add(ownImage);
                }
            }
            return rows;
        });
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(yImage));
        when(oracleRepository.findImagesBySeriesInstanceUid(series2))
                .thenReturn(Collections.singletonList(ownImage));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", series2))
                .thenReturn(Collections.singletonList(Image360Record.builder()
                        .domainId("dom").seriesInstanceUid(series2)
                        .sopInstanceUid(sop2)
                        .documentPath("data/xxx2/2026").documentName("b.dcm")
                        .storageId(141).transportStatus(1).parseStatus(1).fileType("dcm")
                        .sourceDocumentPath("/incoming/pacs/st-a/b.dcm").build()));
        when(ukClaimLedger.findByJob(100L)).thenReturn(Collections.singletonList(
                new UkClaimRecord(100L, "xxx2/2026/a.dcm", SOP_UID, null)));

        VerificationResult result = service.verifyExpectation(job, profile,
                Arrays.asList(SERIES_UID, series2), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "混合形态按各自口径核验通过: " + result.getFailures());
        assertTrue(result.getNotes().toString().contains("uk认领在场核验通过 1 影像"));
        assertFalse(containedStartsWith(result, "Series归属不符"));
        assertEquals(1, result.getCheckedImages());
    }

    // ==================== 变换孪生合并档（2026-09-30 外审修复批）====================

    @Test
    void twinLiteralSeriesResolvesViaPairedTruthKey() throws Exception {
        // 孪生合并注册后期望集两键并存（sync_series 真值+字面同在，立即验证
        // 与周期复核同源），而 Oracle 锚定真值空间（仅真值实体 8001）：字面
        // 期望键直查 0 行、变换再查=字面自映射恒等也 0 行——按成对真值键补查
        //（与注册事务同一归属裁定），不误报 Series行数=0；L 桶影像行挂真值
        // 实体 8001，PATH/FILE 逐行核对照常全量执行
        finalImageFile("data/xxx2/2026", "t.dcm");
        finalImageFile("data/xxx2/2026", "l.dcm");
        profile = transformProfile();
        // L 桶影像 SOP（与真值桶 SOP_UID 区分）
        String sopLit = "1.2.840.113619.2.55.3.2831183777.781.1692954357.996";
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series(7001, 8001)));
        // 真值实体名下两桶影像行全挂 8001（孪生合并注册的落库形态）
        Image truthImage = oracleImage("data/xxx2/2026", "t.dcm");
        Image litImage = oracleImage("data/xxx2/2026", "l.dcm");
        litImage.setSopInstanceUid(sopLit);
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Arrays.asList(truthImage, litImage));
        // 期望源恒按台账键：真值桶行查 SERIES_UID、L 桶行查 TRANSFORMED_SERIES_UID
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "t.dcm")));
        Image360Record litRow = Image360Record.builder().domainId("dom")
                .seriesInstanceUid(TRANSFORMED_SERIES_UID)
                .sopInstanceUid(sopLit)
                .documentPath("data/xxx2/2026").documentName("l.dcm")
                .storageId(141)
                .transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath("/incoming/pacs/st-a/l.dcm").build();
        when(image360Repository.findByDomainAndSeries("dom", TRANSFORMED_SERIES_UID))
                .thenReturn(Collections.singletonList(litRow));

        VerificationResult result = service.verifyExpectation(job, profile,
                Arrays.asList(SERIES_UID, TRANSFORMED_SERIES_UID),
                VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "孪生字面期望键应经成对真值键解析通过: "
                + result.getFailures());
        assertTrue(result.getNotes().toString().contains("孪生真值Series命中"));
        assertEquals(2, result.getCheckedSeries());
        assertEquals(2, result.getCheckedImages());
    }

    @Test
    void twinLiteralFirstOrderAnchorsStudyViaSharedResolution() throws Exception {
        // B7-2（2026-09-30 0015 复核）：孪生合并注册锚定真值空间（仅真值实体
        // 8001）且实体挂 936 形 Study——job 绑真值直查 Study 0 行时，锚定不得
        // 只吃期望首项（字面键直查与变换再查〔自映射恒等〕都恒 0 行）：遍历
        // 期望键共用逐 Series 同一身份解析（含孪生成对回退）反查锚定检查行。
        // 两种期望序同判通过——验证结论不依赖 sync_series 字符串排序
        //（修复前字面在前序误报 Study行数=0，真值在前序才通过）
        finalImageFile("data/xxx2/2026", "t.dcm");
        finalImageFile("data/xxx2/2026", "l.dcm");
        profile = transformProfile();
        // L 桶影像 SOP（与真值桶 SOP_UID 区分）
        String sopLit = "1.2.840.113619.2.55.3.2831183777.781.1692954357.996";
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.emptyList());
        Study literalFormStudy = new Study();
        literalFormStudy.setCommonStudyId(7001);
        literalFormStudy.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(TRANSFORMED_STUDY_UID))
                .thenReturn(Collections.singletonList(literalFormStudy));
        // 仅真值实体：Series 键=真值，挂 936 形 Study（注册锚定复用后的形态）
        Series rawSeries = new Series();
        rawSeries.setCommonStudyId(7001);
        rawSeries.setCommonSeriesId(8001);
        rawSeries.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        rawSeries.setSeriesInstanceUid(SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(rawSeries));
        Image truthImage = oracleImage("data/xxx2/2026", "t.dcm");
        Image litImage = oracleImage("data/xxx2/2026", "l.dcm");
        litImage.setSopInstanceUid(sopLit);
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Arrays.asList(truthImage, litImage));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "t.dcm")));
        Image360Record litRow = Image360Record.builder().domainId("dom")
                .seriesInstanceUid(TRANSFORMED_SERIES_UID)
                .sopInstanceUid(sopLit)
                .documentPath("data/xxx2/2026").documentName("l.dcm")
                .storageId(141)
                .transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath("/incoming/pacs/st-a/l.dcm").build();
        when(image360Repository.findByDomainAndSeries("dom", TRANSFORMED_SERIES_UID))
                .thenReturn(Collections.singletonList(litRow));

        VerificationResult literalFirst = service.verifyExpectation(job, profile,
                Arrays.asList(TRANSFORMED_SERIES_UID, SERIES_UID),
                VerificationLevel.FILE, "trace-1");
        assertTrue(literalFirst.isPassed(), "字面在前序应经共用解析锚定通过: "
                + literalFirst.getFailures());
        assertTrue(literalFirst.getNotes().toString().contains("锚定检查验证"));
        assertTrue(literalFirst.getNotes().toString().contains("孪生真值Series命中"));
        assertEquals(2, literalFirst.getCheckedSeries());
        assertEquals(2, literalFirst.getCheckedImages());

        VerificationResult truthFirst = service.verifyExpectation(job, profile,
                Arrays.asList(SERIES_UID, TRANSFORMED_SERIES_UID),
                VerificationLevel.FILE, "trace-2");
        assertTrue(truthFirst.isPassed(), "真值在前序应同判通过: "
                + truthFirst.getFailures());
        assertTrue(truthFirst.getNotes().toString().contains("锚定检查验证"));
    }

    @Test
    void seriesWrongParentFails() throws Exception {
        Path imageFile = finalImageFile("data/xxx2/2026", "a.dcm");
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        Series series = series(9999, 8001); // 归属他院 Study
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(oracleImage(
                        "data/xxx2/2026", "a.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(containedStartsWith(result, "Series归属不符"));
        assertTrue(Files.exists(imageFile));
    }

    @Test
    void pathMismatchBetweenImage360AndOracleFails() {
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series(7001, 8001)));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(oracleImage(
                        "data/xxx2/OTHER", "a.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(containedStartsWith(result, "影像路径不一致"));
    }

    @Test
    void missingFinalFileFailsAtFileLevel() {
        stubConsistentOracle(null); // 不落文件

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(containedStartsWith(result, "最终文件缺失或不可读"));
    }

    @Test
    void layoutAFinalRootContainingAnchorVerifiesFile() throws Exception {
        // 回归（2026-08-26 本地全链路实测）：finalRoot 自含锚段（xxx3）时，
        // 裸拼 finalRoot+documentPath 会翻倍前缀，FILE 级验证永远报
        // "最终文件缺失"。必须与注册门禁同走 RegisteredFileLocator（互逆钉子）
        Path file = tempDir.resolve("xxx3/ImageData/xxx3-test/series-001/a.dcm");
        Files.createDirectories(file.getParent());
        Files.write(file, "dicom-bytes".getBytes(StandardCharsets.UTF_8));
        profile = HospitalProfile.builder().hospitalCode("xxx3").domainId("dom")
                .finalRoot(tempDir.resolve("xxx3/ImageData").toString())
                .verificationLevel(VerificationLevel.FILE).build();
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series(7001, 8001)));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(oracleImage(
                        "xxx3/ImageData/xxx3-test/series-001", "a.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "xxx3/ImageData/xxx3-test/series-001", "a.dcm")));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "布局 A 文件重建不得翻倍前缀: " + result.getFailures());
    }

    @Test
    void viewerDegradesToFileWithNote() throws Exception {
        Path imageFile = finalImageFile("data/xxx2/2026", "a.dcm");
        stubConsistentOracle(imageFile);

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.VIEWER, "trace-1");

        assertTrue(result.isPassed());
        assertEquals(VerificationLevel.FILE, result.getExecutedLevel());
        assertEquals(VerificationLevel.VIEWER, result.getDeclaredLevel());
        assertTrue(result.getNotes().toString().contains("VIEWER探针未接入"));
    }

    @Test
    void nonDcmAndUnsuccessfulRowsExcludedFromExpectation() {
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series(7001, 8001)));
        Image360Record jpg = Image360Record.builder().domainId("dom")
                .seriesInstanceUid(SERIES_UID).sopInstanceUid("jpg-1")
                .documentPath("p").documentName("n.jpg")
                .transportStatus(1).parseStatus(1).fileType("jpg")
                .sourceDocumentPath("/incoming/pacs/st-a/n.jpg").build();
        Image360Record failedTransfer = Image360Record.builder().domainId("dom")
                .seriesInstanceUid(SERIES_UID).sopInstanceUid("bad-1")
                .documentPath("p").documentName("n.dcm")
                .transportStatus(-1).parseStatus(0).fileType("dcm")
                .sourceDocumentPath("/incoming/pacs/st-a/n.dcm").build();
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.<Image>emptyList());
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Arrays.asList(jpg, failedTransfer));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "非 dcm/未成功行不构成 Oracle 期望");
        assertEquals(0, result.getCheckedImages());
    }

    @Test
    void uppercaseFileTypeDcmCountsAsOracleExpectation() {
        // A04 形态：大写 DCM 文件名落库 fileType="DCM"，与注册口径一致计入期望
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series(7001, 8001)));
        Image360Record upper = Image360Record.builder().domainId("dom")
                .seriesInstanceUid(SERIES_UID).sopInstanceUid("up-1")
                .documentPath("p").documentName("n.DCM")
                .transportStatus(1).parseStatus(1).fileType("DCM")
                .sourceDocumentPath("/incoming/pacs/st-a/n.DCM").build();
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.<Image>emptyList());
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(upper));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed(), "大写 DCM 行必须构成 Oracle 期望（此处缺行应失败）");
        assertTrue(containedStartsWith(result, "Oracle缺影像行"));
        assertEquals(1, result.getCheckedImages());
    }

    @Test
    void foreignExamRowInTruthBucketNotCountedAsExpectation() throws Exception {
        // R1（2026-10-09 collision-4 外审判实修复）：真值桶期望源来自域级查询
        // （无检查条件），固定 UID 设备/共享字面键下同域他检查行混入——
        // 行准入加检查根前缀证明，他检查行不入期望面（不核对即不误报
        // 「Oracle缺影像行」持续假失败），归其属主检查的验证管辖
        finalImageFile("data/xxx2/2026", "a.dcm");
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series(7001, 8001)));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(oracleImage(
                        "data/xxx2/2026", "a.dcm")));
        Image360Record foreign = Image360Record.builder().domainId("dom")
                .seriesInstanceUid(SERIES_UID).sopInstanceUid("sop-foreign")
                .documentPath("data/xxx2/2026").documentName("f.dcm")
                .storageId(141).transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath("/other/study/f.dcm").build();
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Arrays.asList(image360Row("data/xxx2/2026", "a.dcm"),
                        foreign));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed(), "他检查行不入期望面，本检查行照常核对: "
                + result.getFailures());
        assertEquals(1, result.getCheckedImages());
    }

    @Test
    void oracleQueryExceptionFailsAlertsWritesEventAndRemark() {
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenThrow(new RuntimeException("oracle 断连"));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        assertTrue(result.getFailures().get(0).contains("验证查询异常"));
        verify(alertPublisher).availabilityVerificationFailed(
                eq(job), eq(VerificationLevel.FILE), anyString(), any(), anyList());
        verify(eventRepository).record(eq(100L), eq("xxx2"),
                eq(SyncEventTypes.AVAILABILITY_VERIFY_FAILED), contains("reportId="));
        verify(jobRepository).updateVerifyRemarkIfChanged(eq(100L),
                eq(SyncJobState.REGISTERED), eq((String) null),
                eq(StatusMessageFormatter.VERIFICATION_NOTE_PREFIX), anyString());
        assertEquals(Long.valueOf(1L), metrics.snapshot().get(
                "sync_availability_failure_total{hospital=xxx2, level=FILE}"));
    }

    // ==================== 验证备注（12 章：失败写备注/通过自愈）====================

    @Test
    void failureWritesVerifyRemarkWithPrefixFactsAndTraceId() {
        stubConsistentOracle(null); // 不落文件 → FILE 级失败
        when(jobRepository.updateVerifyRemarkIfChanged(eq(100L),
                eq(SyncJobState.REGISTERED), any(), anyString(), anyString()))
                .thenReturn(MessageUpdateResult.UPDATED);

        service.verifyAsync(job, profile, plan(), "trace-9");
        awaitQuiescence();

        ArgumentCaptor<String> note = ArgumentCaptor.forClass(String.class);
        verify(jobRepository).updateVerifyRemarkIfChanged(
                eq(100L), eq(SyncJobState.REGISTERED), eq((String) null),
                eq(StatusMessageFormatter.VERIFICATION_NOTE_PREFIX), note.capture());
        String message = note.getValue();
        assertTrue(message.startsWith("可见性验证未通过："), message);
        assertTrue(message.contains("最终文件缺失或不可读"), message);
        assertTrue(message.contains("reportId="), message);
        assertTrue(message.contains("traceId=trace-9"), message);
        // MAX_LENGTH 包私有，跨包用同值字面量断言（与 StatusMessageFormatter 硬上限一致）
        assertTrue(message.length() <= 120, message);
    }

    @Test
    void remarkUpdateNotAppliedToleratedWithoutBreakingOutcome() {
        stubConsistentOracle(null);
        when(jobRepository.updateVerifyRemarkIfChanged(eq(100L),
                eq(SyncJobState.REGISTERED), any(), anyString(), anyString()))
                .thenReturn(MessageUpdateResult.UPDATE_NOT_APPLIED); // 任务已人工流转

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed(), "备注写不进不影响验证结论");
        verify(alertPublisher).availabilityVerificationFailed(
                eq(job), eq(VerificationLevel.FILE), anyString(), any(), anyList());
    }

    @Test
    void passClearsExistingVerifyRemark() throws Exception {
        job.setVerifyRemark("可见性验证未通过：最终文件缺失或不可读 sop=…1234abcd（共1项，reportId=ab12cd34）");
        when(jobRepository.clearVerifyRemarkIfPrefixed(eq(100L), anyString()))
                .thenReturn(true);
        stubConsistentOracle(finalImageFile("data/xxx2/2026", "a.dcm"));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed());
        verify(jobRepository).clearVerifyRemarkIfPrefixed(eq(100L),
                eq("可见性验证未通过"));
    }

    @Test
    void passWithoutRemarkSkipsClearUpdate() throws Exception {
        stubConsistentOracle(finalImageFile("data/xxx2/2026", "a.dcm"));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed());
        verify(jobRepository, never()).clearVerifyRemarkIfPrefixed(anyLong(), anyString());
    }

    @Test
    void foreignRemarkIsNeverCleared() throws Exception {
        job.setVerifyRemark("人工核查中：已联系 PACS 厂商"); // 无自家前缀
        stubConsistentOracle(finalImageFile("data/xxx2/2026", "a.dcm"));

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertTrue(result.isPassed());
        verify(jobRepository, never()).clearVerifyRemarkIfPrefixed(anyLong(), anyString());
    }

    @Test
    void foreignRemarkSnapshotStillIssuesGuardedUpdate() {
        // A10-0006 复盘加固：快照携带外来备注（如运维手写）时失败照发 UPDATE——
        // 礼让与否是 SQL 前缀守卫的职责（快照可能陈旧，Java 侧不许做伪短路，
        // 否则守卫语义分裂成两处）。0 行后 impl 回查消歧回 NOT_APPLIED，
        // service 侧 warn + 事件/告警已发，人工信息两侧都不丢。
        job.setVerifyRemark("人工核查中：已联系 PACS 厂商");
        stubConsistentOracle(null);
        when(jobRepository.updateVerifyRemarkIfChanged(eq(100L),
                eq(SyncJobState.REGISTERED), eq("人工核查中：已联系 PACS 厂商"),
                eq(StatusMessageFormatter.VERIFICATION_NOTE_PREFIX), anyString()))
                .thenReturn(MessageUpdateResult.UPDATE_NOT_APPLIED); // SQL 守卫礼让

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed(), "备注写不进不影响验证结论");
        verify(jobRepository).updateVerifyRemarkIfChanged(eq(100L),
                eq(SyncJobState.REGISTERED), eq("人工核查中：已联系 PACS 厂商"),
                eq(StatusMessageFormatter.VERIFICATION_NOTE_PREFIX), anyString());
        verify(eventRepository).record(eq(100L), eq("xxx2"),
                eq(SyncEventTypes.AVAILABILITY_VERIFY_FAILED), contains("reportId="));
    }

    @Test
    void remarkWriteFailureNeverBreaksVerificationOutcome() {
        stubConsistentOracle(null);
        doThrow(new RuntimeException("mysql 断连"))
                .when(jobRepository).updateVerifyRemarkIfChanged(anyLong(),
                        any(SyncJobState.class), any(), anyString(), anyString());

        VerificationResult result = service.verifyExpectation(job, profile,
                seriesUids(), VerificationLevel.FILE, "trace-1");

        assertFalse(result.isPassed());
        verify(alertPublisher).availabilityVerificationFailed(
                eq(job), eq(VerificationLevel.FILE), anyString(), any(), anyList());
        verify(eventRepository).record(anyLong(), anyString(),
                eq(SyncEventTypes.AVAILABILITY_VERIFY_FAILED), anyString());
    }

    // ==================== 定期复核 verifyRegistered（12 章，PR-V5）====================

    @Test
    void recheckUsesLedgerSeriesRowsAsExpectation() throws Exception {
        // 期望 Series 取 sync_series 台账行集（与注册计划同血缘），不再读计划
        stubConsistentOracle(finalImageFile("data/xxx2/2026", "a.dcm"));
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(parsedSeries()));

        VerificationResult result = service.verifyRegistered(job, profile, "recheck-100");

        assertTrue(result.isPassed(), "台账行集驱动的复核应通过: " + result.getFailures());
        verify(oracleRepository).findSeriesByInstanceUid(SERIES_UID);
    }

    @Test
    void emptyLedgerSeriesRowsFailDefensively() {
        // 完成注册的 job 必有行集；空 = 数据异常，按未通过处理并走三件套
        when(seriesRepository.findByJob(100L)).thenReturn(Collections.emptyList());

        VerificationResult result = service.verifyRegistered(job, profile, "recheck-100");

        assertFalse(result.isPassed());
        assertTrue(result.getFailures().get(0).contains("复核Series行集为空"));
        verify(alertPublisher).availabilityVerificationFailed(
                eq(job), eq(VerificationLevel.FILE), anyString(), any(), anyList());
        verify(eventRepository).record(eq(100L), eq("xxx2"),
                eq(SyncEventTypes.AVAILABILITY_VERIFY_FAILED), contains("reportId="));
        verify(jobRepository).updateVerifyRemarkIfChanged(eq(100L),
                eq(SyncJobState.REGISTERED), eq((String) null),
                eq(StatusMessageFormatter.VERIFICATION_NOTE_PREFIX), anyString());
        verify(oracleRepository, never()).findStudiesByInstanceUid(anyString());
    }

    @Test
    void ledgerQueryExceptionFailsWithoutTouchingOracle() {
        when(seriesRepository.findByJob(100L)).thenThrow(new RuntimeException("mysql 断连"));

        VerificationResult result = service.verifyRegistered(job, profile, "recheck-100");

        assertFalse(result.isPassed());
        assertTrue(result.getFailures().get(0).contains("复核台账查询异常"));
        verify(alertPublisher).availabilityVerificationFailed(
                eq(job), eq(VerificationLevel.FILE), anyString(), any(), anyList());
        verify(oracleRepository, never()).findStudiesByInstanceUid(anyString());
    }

    @Test
    void recheckPassHealsStaleVerifyRemark() throws Exception {
        // D03 场景：注册后立即验证失败留了备注，复核通过后自愈清除
        job.setVerifyRemark("可见性验证未通过：最终文件缺失或不可读 sop=…1234abcd（共1项，reportId=ab12cd34）");
        when(jobRepository.clearVerifyRemarkIfPrefixed(eq(100L), anyString()))
                .thenReturn(true);
        stubConsistentOracle(finalImageFile("data/xxx2/2026", "a.dcm"));
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(parsedSeries()));

        VerificationResult result = service.verifyRegistered(job, profile, "recheck-100");

        assertTrue(result.isPassed());
        verify(jobRepository).clearVerifyRemarkIfPrefixed(eq(100L),
                eq("可见性验证未通过"));
    }

    // ==================== 夹具 ====================

    private static RegisteredFileLocator testLocator() {
        PathSafetyPolicy policy = new PathSafetyPolicy();
        return new RegisteredFileLocator(new HospitalAdapterRegistry(
                policy,
                new Xxx2HospitalAdapter(policy),
                new Xxx11HospitalAdapter(policy)));
    }

    private SyncJob registeredJob() {
        SyncJob job = new SyncJob();
        job.setId(100L);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot("incoming/pacs/st-a");
        job.setState("REGISTERED");
        job.setStudyInstanceUid(STUDY_UID);
        return job;
    }

    /** 全认领、本检查 Study/Series 合法零行；对手实体仅由 Oracle SOP 批查提供。 */
    private void stubFullyClaimedOracle(Image... claimedImages) {
        for (Image image : claimedImages) {
            image.setSeriesInstanceUid(NEIGHBOR_SERIES_UID);
        }
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.emptyList());
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.emptyList());
        when(oracleRepository.findImagesBySopInstanceUids(anyList()))
                .thenReturn(Arrays.asList(claimedImages));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.emptyList());
        when(ukClaimLedger.findByJob(100L)).thenReturn(Collections.singletonList(
                new UkClaimRecord(100L, "xxx2/2026/a.dcm", SOP_UID, null)));
    }

    /** Oracle / image360 / 文件三方一致的完整链路（imageFile null = 不落文件） */
    private void stubConsistentOracle(Path imageFile) {
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(study(7001)));
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(series(7001, 8001)));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(oracleImage(
                        "data/xxx2/2026", "a.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));
    }

    /** 锚定接管形态（外审 U2）：job 绑文件真值 692 形，Oracle 侧 Study/
     *  Series 行挂旧链 936 形 UID（Series 行 UID 与期望一致、归属 1424488） */
    private void stubAnchoredLegacyOracle() {
        when(oracleRepository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.emptyList());
        Study legacyStudy = new Study();
        legacyStudy.setCommonStudyId(1424488);
        legacyStudy.setStudyInstanceUid(LEGACY_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(LEGACY_STUDY_UID))
                .thenReturn(Collections.singletonList(legacyStudy));
        Series legacySeries = new Series();
        legacySeries.setCommonStudyId(1424488);
        legacySeries.setCommonSeriesId(8001);
        legacySeries.setStudyInstanceUid(LEGACY_STUDY_UID);
        legacySeries.setSeriesInstanceUid(SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(legacySeries));
        when(oracleRepository.findImagesBySeriesInstanceUid(SERIES_UID))
                .thenReturn(Collections.singletonList(oracleImage(
                        "data/xxx2/2026", "a.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));
    }

    /** xxx5 形变换档 profile（医院5 C/936/933）；真值行集样本沿用 xxx2 夹具 UID */
    private HospitalProfile transformProfile() {
        return HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .finalRoot(tempDir.toString()).verificationLevel(VerificationLevel.FILE)
                .transform(HospitalProfile.TransformSettings.builder()
                        .patientIdPrefix("C").accessionPrefix("C")
                        .studyUidSegment3("936").seriesUidSegment3("933").build())
                .build();
    }

    /** 变换档落库形态：Oracle 侧全字面值（Series 933 形/Study 936 形，归属
     *  7001/8001 一致），job/image360 恒绑真值 */
    private void stubTransformedLiteralOracle() {
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.emptyList());
        Study literalStudy = new Study();
        literalStudy.setCommonStudyId(7001);
        literalStudy.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(oracleRepository.findStudiesByInstanceUid(TRANSFORMED_STUDY_UID))
                .thenReturn(Collections.singletonList(literalStudy));
        Series literalSeries = new Series();
        literalSeries.setCommonStudyId(7001);
        literalSeries.setCommonSeriesId(8001);
        literalSeries.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        literalSeries.setSeriesInstanceUid(TRANSFORMED_SERIES_UID);
        when(oracleRepository.findSeriesByInstanceUid(TRANSFORMED_SERIES_UID))
                .thenReturn(Collections.singletonList(literalSeries));
        when(oracleRepository.findImagesBySeriesInstanceUid(TRANSFORMED_SERIES_UID))
                .thenReturn(Collections.singletonList(oracleImage(
                        "data/xxx2/2026", "a.dcm")));
        when(image360Repository.findByDomainAndSeries("dom", SERIES_UID))
                .thenReturn(Collections.singletonList(image360Row(
                        "data/xxx2/2026", "a.dcm")));
    }

    /** 变换档计划（transform 盖章版 plan()） */
    private RegistrationPlan planWithTransform() {
        Study planStudy = study(7001);
        Series planSeries = series(7001, 8001);
        Image planImage = oracleImage("data/xxx2/2026", "a.dcm");
        return new RegistrationPlan(planStudy,
                Collections.singletonList(planSeries),
                Collections.singletonList(planImage),
                1, 1, new StudyJobKey("xxx2", "incoming/pacs/st-a", 100L),
                OracleWriteTransform.from(transformProfile()));
    }

    private Path finalImageFile(String documentPath, String documentName) throws Exception {
        Path file = tempDir.resolve(documentPath).resolve(documentName);
        Files.createDirectories(file.getParent());
        Files.write(file, "dicom-bytes".getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static Study study(int commonStudyId) {
        Study study = new Study();
        study.setCommonStudyId(commonStudyId);
        study.setStudyInstanceUid(STUDY_UID);
        return study;
    }

    private static Series series(int commonStudyId, int commonSeriesId) {
        Series series = new Series();
        series.setCommonStudyId(commonStudyId);
        series.setCommonSeriesId(commonSeriesId);
        series.setStudyInstanceUid(STUDY_UID);
        series.setSeriesInstanceUid(SERIES_UID);
        return series;
    }

    private static Image oracleImage(String documentPath, String documentName) {
        Image image = new Image();
        image.setCommonSeriesId(8001);
        image.setSeriesInstanceUid(SERIES_UID);
        image.setSopInstanceUid(SOP_UID);
        image.setDocumentPath(documentPath);
        image.setDocumentName(documentName);
        image.setStorageId(141);
        return image;
    }

    /** 真值桶期望行夹具：来源路径落本检查根前缀（R1 行准入；job 无发现根=
     *  裸检查根口径，remoteStudyRoot=incoming/pacs/st-a） */
    private static Image360Record image360Row(String documentPath, String documentName) {
        return Image360Record.builder().domainId("dom").seriesInstanceUid(SERIES_UID)
                .sopInstanceUid(SOP_UID).documentPath(documentPath)
                .documentName(documentName).storageId(141)
                .transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath("/incoming/pacs/st-a/" + documentName).build();
    }

    private RegistrationPlan plan() {
        Study planStudy = study(7001);
        Series planSeries = series(7001, 8001);
        Image planImage = oracleImage("data/xxx2/2026", "a.dcm");
        return new RegistrationPlan(planStudy,
                Collections.singletonList(planSeries),
                Collections.singletonList(planImage),
                1, 1, new StudyJobKey("xxx2", "incoming/pacs/st-a", 100L));
    }

    private static List<String> seriesUids() {
        return Collections.singletonList(SERIES_UID);
    }

    /** 台账 sync_series 行集夹具（复核期望源） */
    private static ParsedSeriesMetadata parsedSeries() {
        return new ParsedSeriesMetadata(SERIES_UID, "xxx2");
    }

    private static boolean containedStartsWith(VerificationResult result, String prefix) {
        for (String failure : result.getFailures()) {
            if (failure.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private void awaitQuiescence() {
        executor.getThreadPoolExecutor().shutdown();
        try {
            executor.getThreadPoolExecutor().awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
