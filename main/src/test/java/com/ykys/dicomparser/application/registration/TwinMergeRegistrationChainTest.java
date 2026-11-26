package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.adapter.dicom.DicomDecoder;
import com.ykys.dicomparser.adapter.dicom.DicomHeaderSeriesUidReader;
import com.ykys.dicomparser.application.support.StatusMessageFormatter;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.application.verification.AvailabilityVerificationService;
import com.ykys.dicomparser.config.SyncDicomProperties;
import com.ykys.dicomparser.config.SyncVerificationProperties;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.PlanBuildResult;
import com.ykys.dicomparser.domain.model.RegistrationPlan;
import com.ykys.dicomparser.domain.model.RegistrationResult;
import com.ykys.dicomparser.domain.model.SyncJob;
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
import com.ykys.dicomparser.testsupport.SampleDicomFiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * 变换孪生合并串联链（2026-09-30 外审修复批，外审边界4；2026-10-09
 * collision-4=孪生退出口由同检查字面并桶承接）：真工厂（真 DICOM 头段
 * 证据核验）× 真注册事务 × 内存 Oracle——覆盖真实不同系列、合法别名、
 * 原始/字面/双空间已有数据、追加重试（第二轮重建计划再注册零写入幂等）、
 * 证据缺失与冲突。单元面钉在各分测（工厂/事务/验证），本类只钉三段串联
 * 后的裁决一致性：工厂的孪生键裁定=事务的归属裁定；证据不符/不完整的
 * 孪生退出口不再交事务碰撞整批回滚，由同检查字面并桶收口（写字面键、
 * 检查照常 REGISTERED、重试零新写）。
 */
class TwinMergeRegistrationChainTest {

    private static final String STUDY_UID = "1.2.840.113619.2.55.3.100";
    /** 变换后检查字面值（段 3 换 936，xxx5 实配同形） */
    private static final String LITERAL_STUDY_UID = "1.2.936.113619.2.55.3.100";
    private static final String DOMAIN = "1.3.6.1.4.1.10000.001.001.1.2";
    /** xxx5 collision-102 实形孪生对：transform(真值)=字面（段 3 换 933） */
    private static final String TWIN_TRUTH = "1.2.840.113704.1.111.10660.1789028756.4";
    private static final String TWIN_LITERAL = "1.2.933.113704.1.111.10660.1789028756.4";
    private static final String SOP_L = TWIN_TRUTH + ".91";
    private static final String SOP_T = TWIN_TRUTH + ".92";
    /** B7-1 异值形态：T 桶行集键下的文件头=第三系列 U（遗留归属混入） */
    private static final String FOREIGN_SERIES = "1.2.777.113704.1.111.10660.1789028756.9";
    private static final String SOP_U = TWIN_TRUTH + ".93";
    private static final String DOC_DIR = "xxx2/2026/09/30/x";

    @TempDir
    Path tempDir;

    private SyncSeriesRepository seriesRepository;
    private Image360Repository image360Repository;
    private PublishedImageResolver publishedImages;
    private RegistrationPlanFactory factory;
    private SyncJob job;
    private HospitalProfile profile;
    private InMemoryOracle oracle;
    private OracleRegistrationTransaction transaction;
    private AvailabilityVerificationService verificationService;

    @BeforeEach
    void setUp() {
        seriesRepository = Mockito.mock(SyncSeriesRepository.class);
        image360Repository = Mockito.mock(Image360Repository.class);
        // 工厂与验证共用同一身份解析 stub（v3.66 mapped 豁免链测）：一次 stub
        // 两侧同判——注册挂面与验证期望面同一归属裁定
        publishedImages = Mockito.mock(PublishedImageResolver.class);
        factory = new RegistrationPlanFactory(seriesRepository, image360Repository,
                testLocator(), new SeriesTwinEvidenceVerifier(testLocator(),
                        new DicomHeaderSeriesUidReader(
                                new DicomDecoder(new SyncDicomProperties()))),
                publishedImages,
                Mockito.mock(com.ykys.dicomparser.port.SyncArtifactRepository.class), Mockito.mock(ClaimedImagePlanResolver.class));
        job = registeringJob();
        profile = twinProfile();
        oracle = new InMemoryOracle();
        transaction = new OracleRegistrationTransaction(oracle);
        // 验证服务（B7-2 串联面）：真服务 × 同一内存 Oracle——注册落库形态
        // 直接成为验证对象，零手工镜像
        SyncVerificationProperties verificationProperties = new SyncVerificationProperties();
        verificationProperties.setEnabled(true);
        ThreadPoolTaskExecutor verificationExecutor = new ThreadPoolTaskExecutor();
        verificationExecutor.setCorePoolSize(1);
        verificationExecutor.setMaxPoolSize(1);
        verificationExecutor.setQueueCapacity(10);
        verificationExecutor.setThreadNamePrefix("twin-verify-");
        verificationExecutor.initialize();
        verificationService = new AvailabilityVerificationService(verificationProperties,
                oracle, image360Repository, seriesRepository,
                Mockito.mock(SyncJobRepository.class),
                Mockito.mock(SyncEventRepository.class),
                Mockito.mock(RegistrationAlertPublisher.class),
                new StatusMessageFormatter(), new SyncMetrics(),
                verificationExecutor, testLocator(),
                publishedImages,
                Mockito.mock(com.ykys.dicomparser.port.UkClaimLedgerRepository.class));
    }

    @Test
    void nativeDistinctSeriesFallsThroughToLiteralMergeAndRegisters() {
        // 真实不同系列（外审边界4 首项，C29-1 串联面）：L 桶文件头=字面自身
        // ＝L 是设备原生系列——孪生证据门禁不并（不写真值键）；collision-4
        // 后两键不再交事务碰撞整批回滚，同检查字面并桶写字面键、两桶影像
        // 全挂该行、检查照常 REGISTERED（原生 L 形：字面键在台账内用其
        // 自身元数据）
        stubTwinBuckets(
                dicomRow(TWIN_LITERAL, TWIN_LITERAL, SOP_L, "l.dcm"),
                dicomRow(TWIN_TRUTH, TWIN_TRUTH, SOP_T, "t.dcm"));

        RegistrationPlan plan = buildPlan();
        assertEquals(1, plan.getSeries().size(), "孪生退出后同落字面并成一桶");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty());
        assertEquals(2, plan.getImages().size());

        RegistrationResult first = transaction.register(plan);

        assertTrue(first.isComplete());
        assertEquals(1, oracle.studies.size());
        assertEquals(1, oracle.series.size());
        assertEquals(TWIN_LITERAL, oracle.series.get(0).getSeriesInstanceUid(),
                "GENERALSERIES 单行写字面键（与旧链落库形状一致）");
        assertEquals(2, oracle.images.size(), "两桶影像全挂字面行");
        for (Image row : oracle.images) {
            assertEquals(TWIN_LITERAL, row.getSeriesInstanceUid());
        }

        // 重试（重建同一计划再注册）：上轮落库行全命中，零新写幂等
        RegistrationResult retry = transaction.register(buildPlan());
        assertTrue(retry.isComplete());
        assertEquals(1, oracle.studies.size());
        assertEquals(1, oracle.series.size());
        assertEquals(2, oracle.images.size(), "重放零新写");
    }

    @Test
    void verifiedTwinAnchorsLiteralSpaceWhenOnlyLiteralEntityExists() {
        // 合法别名＋仅字面空间有实体（collision-102 主体形态）：旧链已把字面
        // 系列注册进 Oracle——锚定复用字面检查/系列，L 桶与 T 桶影像归属同源
        // 挂字面行，不造第二个 360 系列（外审边界2：只有字面系列→复用字面归属）
        stubTwinBuckets(
                dicomRow(TWIN_LITERAL, TWIN_TRUTH, SOP_L, "l.dcm"),
                dicomRow(TWIN_TRUTH, TWIN_TRUTH, SOP_T, "t.dcm"));
        oracle.studies.add(seededStudy(7002, LITERAL_STUDY_UID));
        oracle.series.add(seededSeries(8002, 7002, TWIN_LITERAL, LITERAL_STUDY_UID));
        oracle.images.add(seededImage(SOP_L, 8002, TWIN_LITERAL, "l.dcm"));

        RegistrationResult first = transaction.register(buildPlan());

        assertTrue(first.isComplete());
        assertEquals(1, oracle.studies.size(), "锚定复用，不插检查");
        assertEquals(1, oracle.series.size(), "复用旧链字面系列，不插第二个系列");
        assertEquals(2, oracle.images.size());
        Image inserted = oracle.imageBySop(SOP_T);
        assertNotNull(inserted, "T 桶影像新插入");
        assertEquals(TWIN_LITERAL, inserted.getSeriesInstanceUid(),
                "影像挂字面实体（与被复用旧行同源，不造第二个系列）");
        assertEquals(Integer.valueOf(8002), inserted.getCommonSeriesId());

        // 追加/重试（外审边界4）：重建同一计划再注册——上轮落库行全命中，
        // 零新写幂等（孪生键裁定与首轮一致）
        RegistrationResult retry = transaction.register(buildPlan());
        assertTrue(retry.isComplete());
        assertEquals(1, oracle.studies.size());
        assertEquals(1, oracle.series.size());
        assertEquals(2, oracle.images.size(), "追加重放零新写");
    }

    @Test
    void verifiedTwinReusesRawSpaceWhenOnlyRawEntityExists() {
        // 合法别名＋仅真值空间有实体（C29-2 串联面）：真值键仍是计划键与查键
        // ——复用真值检查/系列，L 桶影像重挂真值键后归属同源挂真值行，不因
        // 孪生合并丢真值空间历史（外审边界2：只有原始系列→复用原始归属）
        stubTwinBuckets(
                dicomRow(TWIN_LITERAL, TWIN_TRUTH, SOP_L, "l.dcm"),
                dicomRow(TWIN_TRUTH, TWIN_TRUTH, SOP_T, "t.dcm"));
        oracle.studies.add(seededStudy(7001, STUDY_UID));
        oracle.series.add(seededSeries(8001, 7001, TWIN_TRUTH, STUDY_UID));
        oracle.images.add(seededImage(SOP_T, 8001, TWIN_TRUTH, "t.dcm"));

        RegistrationResult result = transaction.register(buildPlan());

        assertTrue(result.isComplete());
        assertEquals(1, oracle.studies.size(), "复用真值检查");
        assertEquals(1, oracle.series.size(), "复用真值系列");
        Image inserted = oracle.imageBySop(SOP_L);
        assertNotNull(inserted, "L 桶影像新插入");
        assertEquals(TWIN_TRUTH, inserted.getSeriesInstanceUid(),
                "L 桶影像挂真值实体（计划键=真值，真值空间历史不丢）");
        assertEquals(Integer.valueOf(8001), inserted.getCommonSeriesId());
    }

    @Test
    void verifiedTwinWithBothEntitiesFailsLoudlyExplicitConflict() {
        // 双空间已有数据（外审边界2 末项）：真值/字面两侧各是已注册资产——
        // 显式冲突转人工，先于任何写入，两侧资产计数原封不动
        stubTwinBuckets(
                dicomRow(TWIN_LITERAL, TWIN_TRUTH, SOP_L, "l.dcm"),
                dicomRow(TWIN_TRUTH, TWIN_TRUTH, SOP_T, "t.dcm"));
        oracle.studies.add(seededStudy(7001, STUDY_UID));
        oracle.series.add(seededSeries(8001, 7001, TWIN_TRUTH, STUDY_UID));
        oracle.images.add(seededImage(SOP_T, 8001, TWIN_TRUTH, "t.dcm"));
        oracle.studies.add(seededStudy(7002, LITERAL_STUDY_UID));
        oracle.series.add(seededSeries(8002, 7002, TWIN_LITERAL, LITERAL_STUDY_UID));
        oracle.images.add(seededImage(SOP_L, 8002, TWIN_LITERAL, "l.dcm"));

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(buildPlan()));
        assertTrue(e.getMessage().contains("双实体冲突"), e.getMessage());
        assertEquals(2, oracle.studies.size(), "两侧资产原封不动");
        assertEquals(2, oracle.series.size());
        assertEquals(2, oracle.images.size());
    }

    @Test
    void unparseableEvidenceFallsThroughToLiteralMergeChain() {
        // 证据缺失（外审边界1）：L 桶文件可读但非 DICOM——证据不完整孪生通道
        // 退出（不写真值键）；collision-4 后剩余两键同落字面并桶收口，检查
        // REGISTERED、Oracle 落字面单行（响亮诉求由并桶 WARN 指纹承接）
        stubTwinBuckets(
                fakeBytesRow(TWIN_LITERAL, SOP_L, "l.dcm"),
                dicomRow(TWIN_TRUTH, TWIN_TRUTH, SOP_T, "t.dcm"));

        RegistrationPlan plan = buildPlan();
        assertEquals(1, plan.getSeries().size(), "证据不完整＝孪生退出，交字面并桶");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty());

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        assertEquals(1, oracle.studies.size());
        assertEquals(1, oracle.series.size());
        assertEquals(2, oracle.images.size(), "两桶影像全挂字面行（含证据不可解析文件）");
        for (Image row : oracle.images) {
            assertEquals(TWIN_LITERAL, row.getSeriesInstanceUid());
        }
    }

    @Test
    void truthBucketForeignHeaderValueFallsThroughToLiteralMerge() {
        // B7-1 串联面（2026-09-30 0015 复核）：T 桶混入头值异质文件——行集键=
        // 真值形而文件头=第三系列 U（接管行 UID 权威重建可达形态）。L 桶证据
        // 全过也不能反推 T 桶文件必为真值：双桶证据门禁拒并；collision-4 后
        // 两键同落字面并桶统一收口（混行只在同检查内、WARN 指纹留痕），
        // 三张影像全挂字面行、检查 REGISTERED
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_LITERAL), series(TWIN_TRUTH)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TWIN_LITERAL))
                .thenReturn(Collections.singletonList(
                        dicomRow(TWIN_LITERAL, TWIN_TRUTH, SOP_L, "l.dcm")));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TWIN_TRUTH))
                .thenReturn(Arrays.asList(
                        dicomRow(TWIN_TRUTH, TWIN_TRUTH, SOP_T, "t.dcm"),
                        dicomRow(TWIN_TRUTH, FOREIGN_SERIES, SOP_U, "u.dcm")));

        RegistrationPlan plan = buildPlan();
        assertEquals(1, plan.getSeries().size(), "T 桶混入异值＝孪生不并，交字面并桶");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty());

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        assertEquals(1, oracle.studies.size());
        assertEquals(1, oracle.series.size());
        assertEquals(3, oracle.images.size(), "含异值头文件在内三张全挂字面行");
        for (Image row : oracle.images) {
            assertEquals(TWIN_LITERAL, row.getSeriesInstanceUid());
        }
    }

    @Test
    void appendedForeignTruthRowMergesIntoLiteralBucketOnRebuild() {
        // B7-1 追加边界（外审回归清单「后续追加出现异值」）：证据随每次计划
        // 构建重验——首轮双桶证据成立合并注册完成后，T 桶追加头值异质行，
        // 下一轮计划构建证据即不再成立：孪生退出转同检查字面并桶（collision-4），
        // 重建计划单行字面键、追加影像增量补插同一字面实体名下——首轮资产
        // 原封、不再整批碰撞连坐
        stubTwinBuckets(
                dicomRow(TWIN_LITERAL, TWIN_TRUTH, SOP_L, "l.dcm"),
                dicomRow(TWIN_TRUTH, TWIN_TRUTH, SOP_T, "t.dcm"));

        RegistrationResult first = transaction.register(buildPlan());
        assertTrue(first.isComplete());
        assertEquals(1, oracle.studies.size());
        assertEquals(1, oracle.series.size());
        assertEquals(TWIN_LITERAL, oracle.series.get(0).getSeriesInstanceUid(),
                "孪生合并注册写侧落变换字面（与并桶同形）");
        assertEquals(2, oracle.images.size());

        when(image360Repository.findByDomainAndSeries(DOMAIN, TWIN_TRUTH))
                .thenReturn(Arrays.asList(
                        dicomRow(TWIN_TRUTH, TWIN_TRUTH, SOP_T, "t.dcm"),
                        dicomRow(TWIN_TRUTH, FOREIGN_SERIES, SOP_U, "u.dcm")));

        RegistrationPlan rebuilt = buildPlan();
        assertEquals(1, rebuilt.getSeries().size(), "追加异值后孪生不再成立，转字面并桶");
        assertEquals(TWIN_LITERAL, rebuilt.getSeries().get(0).getSeriesInstanceUid());
        assertTrue(rebuilt.getTwinLiteralBySeriesUid().isEmpty());
        assertEquals(3, rebuilt.getImages().size());

        RegistrationResult appended = transaction.register(rebuilt);

        assertTrue(appended.isComplete());
        assertEquals(1, oracle.studies.size(), "首轮资产原封");
        assertEquals(1, oracle.series.size(), "追加影像挂同一字面系列行，不造第二个系列");
        Image inserted = oracle.imageBySop(SOP_U);
        assertNotNull(inserted, "追加影像增量补插");
        assertEquals(TWIN_LITERAL, inserted.getSeriesInstanceUid());
        assertEquals(3, oracle.images.size());
    }

    @Test
    void mergedTwinUnderRawEntityWithLegacyStudyVerifiesInBothLedgerOrders() {
        // B7-2 串联面（2026-09-30 0015 复核）：孪生合并注册锚定真值空间
        //（C29-2 形态）且实体挂旧链 936 形 Study——台账字符串序字面键可排在
        // 真值键前（真值段 3>933 的厂商根如 949/958/777）。验证的 Study 锚定
        // 与逐 Series 共用同一身份解析并遍历全部期望键：两种台账序都必须
        // 通过，结论不依赖 sync_series 排序（修复前字面在前序误报 Study行数=0）
        stubTwinBuckets(
                dicomRow(TWIN_LITERAL, TWIN_TRUTH, SOP_L, "l.dcm"),
                dicomRow(TWIN_TRUTH, TWIN_TRUTH, SOP_T, "t.dcm"));
        oracle.studies.add(seededStudy(7001, LITERAL_STUDY_UID));
        oracle.series.add(seededSeries(8001, 7001, TWIN_TRUTH, LITERAL_STUDY_UID));
        oracle.images.add(seededImage(SOP_T, 8001, TWIN_TRUTH, "t.dcm"));

        RegistrationResult registered = transaction.register(buildPlan());
        assertTrue(registered.isComplete());
        assertEquals(1, oracle.studies.size(), "锚定复用真值侧检查");
        assertEquals(1, oracle.series.size());

        // 字面在前（stubTwinBuckets 原序，修复前误报序）
        VerificationResult literalFirst = verificationService.verifyRegistered(
                job, profile, "b7-2-literal-first");
        assertTrue(literalFirst.isPassed(), "字面在前序应通过: "
                + literalFirst.getFailures());
        assertTrue(literalFirst.getNotes().toString().contains("锚定检查验证"));
        assertTrue(literalFirst.getNotes().toString().contains("孪生真值Series命中"));
        assertEquals(2, literalFirst.getCheckedSeries());
        assertEquals(2, literalFirst.getCheckedImages());

        // 真值在前（对照序，两序同判）
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_TRUTH), series(TWIN_LITERAL)));
        VerificationResult truthFirst = verificationService.verifyRegistered(
                job, profile, "b7-2-truth-first");
        assertTrue(truthFirst.isPassed(), "真值在前序应通过: "
                + truthFirst.getFailures());
        assertTrue(truthFirst.getNotes().toString().contains("锚定检查验证"));
        assertEquals(2, truthFirst.getCheckedSeries());
    }

    @Test
    void identityMappedArchiveRowsMergeRegisterAndVerify() {
        // v3.66 mapped 豁免链测（2026-10-10 外审判实 R1）：collision-4 主形态两
        // 真值同落字面，其一走多源身份复用（行 sdp 落归档来源根、归属=持久
        // 身份六面证明）——并桶豁免路径筛，两张影像全挂字面行、注册 COMPLETE、
        // 验证（期望面同走身份解析通道）双绿；修复前 mapped 行被当「他检查
        // 行」排除：2 张变 1 张报完成、验证每轮报缺行不自愈
        String truth276 = "1.2.276.113704.1.111.10660.1789028756.4";
        Image360Record own = dicomRow(TWIN_TRUTH, TWIN_TRUTH, SOP_T, "t.dcm");
        Image360Record archived = archivedIdentityRow(
                truth276, truth276 + ".1", "g.dcm");
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_TRUTH), series(truth276)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TWIN_TRUTH))
                .thenReturn(Collections.singletonList(own));
        when(publishedImages.appliesTo(Mockito.any())).thenReturn(true);
        // 未 stub 的 List mock 返回空表而非 null（＝身份权威零行）——域级键
        // 必须显式 stub null 走域级查询
        when(publishedImages.resolve(Mockito.eq(job), Mockito.any(),
                Mockito.eq(TWIN_TRUTH))).thenReturn(null);
        when(publishedImages.resolve(Mockito.eq(job), Mockito.any(),
                Mockito.eq(truth276))).thenReturn(Collections.singletonList(archived));

        RegistrationPlan plan = buildPlan();
        assertEquals(1, plan.getSeries().size(), "两真值同落一字面并成一桶");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(2, plan.getImages().size(), "身份行照常并桶（sdp 归档根不误排）");

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        assertEquals(1, oracle.studies.size());
        assertEquals(1, oracle.series.size());
        assertEquals(TWIN_LITERAL, oracle.series.get(0).getSeriesInstanceUid());
        assertEquals(2, oracle.images.size(), "两张影像全挂字面行（修复前漏挂身份行）");
        assertNotNull(oracle.imageBySop(archived.getSopInstanceUid()),
                "身份复用行不丢（修复前被路径筛排除、注册报完成漏一张）");

        VerificationResult verified = verificationService.verifyRegistered(
                job, profile, "mapped-merge");
        assertTrue(verified.isPassed(), "验证双绿（期望面同走身份解析通道）: "
                + verified.getFailures());
        assertEquals(2, verified.getCheckedImages());
    }

    // ==================== 夹具 ====================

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

    /** 孪生两桶行集：sync_series 两键＋逐键 image360 合格行 */
    private void stubTwinBuckets(Image360Record literalRow, Image360Record truthRow) {
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_LITERAL), series(TWIN_TRUTH)));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TWIN_LITERAL))
                .thenReturn(Collections.singletonList(literalRow));
        when(image360Repository.findByDomainAndSeries(DOMAIN, TWIN_TRUTH))
                .thenReturn(Collections.singletonList(truthRow));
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
            job.setStudyDate(new java.text.SimpleDateFormat("yyyyMMdd").parse("20240601"));
        } catch (java.text.ParseException e) {
            throw new IllegalStateException(e);
        }
        return job;
    }

    /** 配了 Series 段 3 变换（933）的院档（xxx5 实配同形），finalRoot=临时目录 */
    private HospitalProfile twinProfile() {
        return HospitalProfile.builder()
                .hospitalCode("xxx2")
                .domainId(DOMAIN)
                .finalRoot(tempDir.toString())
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

    /** 合格 image360 行（行集键=rowKeyUid）＋finalRoot 下真实 DICOM 文件
     *  （头段携带 headerSeriesUid）——证据核验走真实 dcm4che 头段读取 */
    private Image360Record dicomRow(String rowKeyUid, String headerSeriesUid,
                                    String sop, String name) {
        Path file = tempDir.resolve(DOC_DIR).resolve(name);
        try {
            Files.createDirectories(file.getParent());
            SampleDicomFiles.writeStandardDicom(file, STUDY_UID, headerSeriesUid, sop);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return qualifying(rowKeyUid, sop, name);
    }

    /** 合格行＋可读但非 DICOM 的假字节文件（证据门禁可达失败面之一） */
    private Image360Record fakeBytesRow(String rowKeyUid, String sop, String name) {
        Path file = tempDir.resolve(DOC_DIR).resolve(name);
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, "dicom-bytes".getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return qualifying(rowKeyUid, sop, name);
    }

    /** 合格行；来源路径落本检查根前缀（remoteStudyRoot=incoming/pacs/st-a、
     *  无发现根，R1 行准入默认自有行——字面桶/并桶两面的逐行前缀证明） */
    private Image360Record qualifying(String seriesUid, String sop, String name) {
        return Image360Record.builder()
                .domainId(DOMAIN)
                .seriesInstanceUid(seriesUid)
                .sopInstanceUid(sop)
                .documentPath(DOC_DIR)
                .documentName(name)
                .transportStatus(1)
                .parseStatus(1)
                .fileType("dcm")
                .sourceDocumentPath("/incoming/pacs/st-a/" + name)
                .storageId(141)
                .modality("CT")
                .build();
    }

    /** 多源身份复用行（v3.66 mapped 豁免）：合格 dcm 行＋finalRoot 下真实可
     *  读文件，来源路径落归档来源根——归属由持久身份六面证明（resolver 解
     *  析通道），路径前缀证明对其恒假 */
    private Image360Record archivedIdentityRow(String seriesUid, String sop, String name) {
        Path file = tempDir.resolve(DOC_DIR).resolve(name);
        try {
            Files.createDirectories(file.getParent());
            SampleDicomFiles.writeStandardDicom(file, STUDY_UID, seriesUid, sop);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return Image360Record.builder()
                .domainId(DOMAIN)
                .seriesInstanceUid(seriesUid)
                .sopInstanceUid(sop)
                .documentPath(DOC_DIR)
                .documentName(name)
                .transportStatus(1)
                .parseStatus(1)
                .fileType("dcm")
                .sourceDocumentPath("/archive/old-study/" + name)
                .storageId(141)
                .modality("CT")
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
            images.addAll(batch);
            return batch.size();
        }
    }
}
