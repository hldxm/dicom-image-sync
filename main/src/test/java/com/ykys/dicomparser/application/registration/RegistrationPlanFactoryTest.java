package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.PlanBuildResult;
import com.ykys.dicomparser.domain.model.RegistrationPlan;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 注册计划工厂（代码设计 7.2，v6）：全自有血缘（sync_job 检查级列 +
 * sync_series + image360），无负码——一切不满足都是保持 REGISTERING
 * 等待；v6 行集口径（只写有合格影像的 Series）与旧契约复刻默认值。
 */
class RegistrationPlanFactoryTest {

    private static final String STUDY_UID = "1.2.840.113619.2.55.3.100";
    private static final String SERIES_A = "1.2.840.113619.2.55.3.100.1";
    private static final String SERIES_B = "1.2.840.113619.2.55.3.100.2";
    private static final String DOMAIN = "1.3.6.1.4.1.10000.001.001.1.2";

    /** 变换孪生对（xxx5 collision-102 实形）：字面=老链接管重建、真值=本链
     *  重下载发布，transform(真值)=字面（段 3 换 933） */
    private static final String TWIN_TRUTH = "1.2.840.113704.1.111.10660.1789028756.4";
    private static final String TWIN_LITERAL = "1.2.933.113704.1.111.10660.1789028756.4";

    @TempDir
    Path tempDir;

    private SyncSeriesRepository seriesRepository;
    private Image360Repository image360Repository;
    private PublishedImageResolver publishedImages;
    private com.ykys.dicomparser.port.SyncArtifactRepository artifactRepository;
    private RegistrationPlanFactory factory;
    private SyncJob job;
    private HospitalProfile profile;

    @BeforeEach
    void setUp() {
        seriesRepository = Mockito.mock(SyncSeriesRepository.class);
        image360Repository = Mockito.mock(Image360Repository.class);
        publishedImages = Mockito.mock(PublishedImageResolver.class);
        artifactRepository = Mockito.mock(com.ykys.dicomparser.port.SyncArtifactRepository.class);
        factory = new RegistrationPlanFactory(seriesRepository, image360Repository,
                testLocator(), new SeriesTwinEvidenceVerifier(testLocator(),
                        new com.ykys.dicomparser.adapter.dicom.DicomHeaderSeriesUidReader(
                                new com.ykys.dicomparser.adapter.dicom.DicomDecoder(
                                        new com.ykys.dicomparser.config.SyncDicomProperties()))),
                publishedImages,
                artifactRepository, Mockito.mock(ClaimedImagePlanResolver.class));
        job = registeringJob();
        profile = profile(5);
    }

    // ==================== fencing 与防御行 ====================

    @Test
    void jobWithoutRegisteringStateWaits() {
        job.setState("PARSED");
        job.setClaimToken("tok");
        PlanBuildResult result = factory.build(job, profile);
        assertFalse(result.isReady());
        assertEquals("任务不在注册段领取态，交还调度", result.getShortMessage());
    }

    @Test
    void jobWithoutClaimTokenWaits() {
        job.setClaimToken(null);
        PlanBuildResult result = factory.build(job, profile);
        assertFalse(result.isReady());
        assertEquals("任务不在注册段领取态，交还调度", result.getShortMessage());
    }

    @Test
    void missingStudyUidWaits() {
        job.setStudyInstanceUid(null);
        PlanBuildResult result = factory.build(job, profile);
        assertFalse(result.isReady());
        assertEquals("台账未绑定Study UID待核查", result.getShortMessage());
    }

    @Test
    void missingStudyUidWithSeriesRowsIsTerminalQuarantine() {
        // 防御终局（2026-09-21 复核加固）：行集在而身份缺＝不可自愈形态——
        // 注册链只读台账不重解析、下载侧不领 REGISTERING，无组件会再补绑，
        // waiting 只会无限重领空转（C04 形态）；孤儿降级行由此收口人工裁决
        job.setStudyInstanceUid(null);
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(SERIES_A)));
        PlanBuildResult result = factory.build(job, profile);
        assertFalse(result.isReady());
        assertTrue(result.isTerminal());
        assertTrue(result.getShortMessage().contains("防御终局"));
    }

    @Test
    void missingOracleHospitalIdWaits() {
        PlanBuildResult result = factory.build(job, profile(null));
        assertFalse(result.isReady());
        assertEquals("医院Oracle院内码未配置已告警", result.getShortMessage());
    }

    @Test
    void explicitBlankOracleHospitalIdBuildsReadyPlanWithNullHospitalId() {
        stubSeries(SERIES_A);
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));
        PlanBuildResult result = factory.build(job, profile(null, true));
        assertTrue(result.isReady());
        assertNull(result.getPlan().getStudy().getHospitalId());
    }

    @Test
    void emptySyncSeriesWaits() {
        when(seriesRepository.findByJob(100L)).thenReturn(Collections.emptyList());
        PlanBuildResult result = factory.build(job, profile);
        assertFalse(result.isReady());
        assertEquals("台账无Series元数据待核查", result.getShortMessage());
    }

    @Test
    void shortSeriesUidIsTerminalQuarantine() {
        // 防御终局（PR-V6c，测试集 C04）：解析门禁修长度校验后此处理论不可达，
        // 被打穿说明已发布行集确定性非法——终局人工裁决，不再无限 waiting 重领
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series("1.2.3")));
        PlanBuildResult result = factory.build(job, profile);
        assertFalse(result.isReady());
        assertTrue(result.isTerminal());
        assertTrue(result.getShortMessage().contains("防御终局"));
    }

    @Test
    void blankSopWaitsDefensively() {
        stubSeries(SERIES_A);
        stubImage360(SERIES_A, qualifying(SERIES_A, " ", "xxx2/a", "a.dcm"));
        PlanBuildResult result = factory.build(job, profile);
        assertFalse(result.isReady());
        assertEquals("影像sopInstanceUid为空（防御）待核查", result.getShortMessage());
    }

    @Test
    void unreadableFileWaits() {
        stubSeries(SERIES_A);
        stubImage360(SERIES_A, Image360Record.builder()
                .domainId(DOMAIN).seriesInstanceUid(SERIES_A).sopInstanceUid("1.2.840.1.1")
                .documentPath("xxx2/2024/missing").documentName("x.dcm")
                .transportStatus(1).parseStatus(1).fileType("dcm").build());
        PlanBuildResult result = factory.build(job, profile);
        assertFalse(result.isReady());
        assertEquals("影像文件待核查", result.getShortMessage());
    }

    @Test
    void nonQualifyingRowsLeaveNoImagesAndWait() {
        stubSeries(SERIES_A);
        // 传输失败行 + 解析失败行 + 非 dcm 附件行：全部不合格
        Image360Record transportFailed = Image360Record.builder()
                .domainId(DOMAIN).seriesInstanceUid(SERIES_A).sopInstanceUid("1.2.840.1.2")
                .documentPath("xxx2/a").documentName("a.dcm")
                .transportStatus(-1).fileType("dcm").build();
        Image360Record parseFailed = Image360Record.builder()
                .domainId(DOMAIN).seriesInstanceUid(SERIES_A).sopInstanceUid("1.2.840.1.3")
                .documentPath("xxx2/b").documentName("b.dcm")
                .transportStatus(1).parseStatus(-1).fileType("dcm").build();
        Image360Record attachment = Image360Record.builder()
                .domainId(DOMAIN).seriesInstanceUid(SERIES_A).sopInstanceUid(null)
                .documentPath("xxx2/c").documentName("c.jpg")
                .transportStatus(1).parseStatus(1).fileType("jpg").build();
        stubImage360(SERIES_A, transportFailed, parseFailed, attachment);
        PlanBuildResult result = factory.build(job, profile);
        assertFalse(result.isReady());
        assertEquals("无可注册影像（防御）已告警", result.getShortMessage());
    }

    @Test
    void attributionMismatchWaits() {
        stubSeries(SERIES_A);
        stubImage360(SERIES_A, qualifying("1.999.9", "1.2.840.1.9", "xxx2/x", "x.dcm"));
        PlanBuildResult result = factory.build(job, profile);
        assertFalse(result.isReady());
        assertEquals("影像归属数据异常待核查已告警", result.getShortMessage());
    }

    @Test
    void image360QueryFailurePropagates() {
        stubSeries(SERIES_A);
        when(image360Repository.findByDomainAndSeries(DOMAIN, SERIES_A))
                .thenThrow(new RuntimeException("timeout"));
        assertThrows(RuntimeException.class, () -> factory.build(job, profile));
    }

    // ==================== 完整计划与 v6 行集口径 ====================

    @Test
    void fullPlanIsReadyWithLegacyContractRows() {
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(SERIES_A), series(SERIES_B)));
        Image360Record imgA0 = imageFile(SERIES_A, 0);
        Image360Record imgA1 = imageFile(SERIES_A, 1);
        Image360Record imgB0 = imageFile(SERIES_B, 0);
        stubImage360(SERIES_A, imgA0, imgA1);
        stubImage360(SERIES_B, imgB0);

        PlanBuildResult result = factory.build(job, profile);
        assertTrue(result.isReady());

        RegistrationPlan plan = result.getPlan();
        assertEquals(2, plan.getSeries().size());
        assertEquals(3, plan.getImages().size());
        assertEquals(2, plan.getExpectedSeriesCount());
        assertEquals(3, plan.getExpectedImageCount());

        // Study 行取 sync_job 检查级列（V4a 血缘），hospitalId 取逐院冻结院内码
        com.ykys.dicomparser.entity.Study studyRow = plan.getStudy();
        assertEquals(Integer.valueOf(5), studyRow.getHospitalId());
        assertEquals("pat-A", studyRow.getPatientId());
        assertEquals(STUDY_UID, studyRow.getStudyInstanceUid());
        assertEquals(job.getStudyDate(), studyRow.getStudyDate());
        assertEquals("00:00:00", studyRow.getStudyTime(), "空检查时间默认 00:00:00（旧契约）");
        assertEquals("", studyRow.getComments());
        assertNotNull(studyRow.getPatientName());
        assertEquals("xxx2", plan.getJobKey().getHospitalCode());
        assertEquals(Long.valueOf(100L), plan.getJobKey().getJobId());

        com.ykys.dicomparser.entity.Series seriesRow = plan.getSeries().get(0);
        assertEquals(SERIES_A, seriesRow.getSeriesInstanceUid());
        assertEquals("CT", seriesRow.getModality());
        assertNull(seriesRow.getStorageId(), "插入时 storageId 置空（旧 177 行契约复刻）");
        assertEquals("CALLINGAETITLE", seriesRow.getCallingAeTitle(),
                "CALLINGAETITLE 列 NOT NULL，复刻旧链 DWD 固化字面量");
        com.ykys.dicomparser.entity.Image imageRow = plan.getImages().get(0);
        assertEquals(imgA0.getSopInstanceUid(), imageRow.getSopInstanceUid());
        assertEquals(imgA0.getDocumentPath(), imageRow.getDocumentPath());
        assertEquals(imgA0.getDocumentName(), imageRow.getDocumentName());
    }

    @Test
    void seriesWithoutQualifiedImagesIsExcludedFromOracleRowset() {
        // v6 行集口径：B 无合格影像 → GENERALSERIES 不写 B 行（旧包写 DWD 全部行是已确认缺陷）
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(SERIES_A), series(SERIES_B)));
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));
        stubImage360(SERIES_B); // B 无影像

        PlanBuildResult result = factory.build(job, profile);
        assertTrue(result.isReady());
        assertEquals(1, result.getPlan().getSeries().size());
        assertEquals(SERIES_A, result.getPlan().getSeries().get(0).getSeriesInstanceUid());
        assertEquals(1, result.getPlan().getImages().size());
    }

    @Test
    void nullPatientNameFallsBackToTimestampPlaceholder() {
        job.setPatientName(null);
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(SERIES_A)));
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));
        PlanBuildResult result = factory.build(job, profile);
        assertTrue(result.isReady());
        assertNotNull(result.getPlan().getStudy().getPatientName(),
                "患者名缺失以时间戳占位（旧 146-150 行契约复刻）");
    }

    @Test
    void uppercaseFileTypeDcmStillQualifies() throws IOException {
        // A04 形态：文件名大写 DCM 时 fileType 按扩展名原样落库为 "DCM"，
        // 大小写宽容，不得据此判无可注册影像
        stubSeries(SERIES_A);
        Path file = tempDir.resolve("xxx2/a").resolve("a.DCM");
        Files.createDirectories(file.getParent());
        Files.write(file, "dicom-bytes".getBytes(StandardCharsets.UTF_8));
        Image360Record upper = Image360Record.builder()
                .domainId(DOMAIN).seriesInstanceUid(SERIES_A).sopInstanceUid("1.2.840.1.1")
                .documentPath("xxx2/a").documentName("a.DCM")
                .transportStatus(1).parseStatus(1).fileType("DCM")
                .storageId(141).modality("CT").build();
        stubImage360(SERIES_A, upper);
        PlanBuildResult result = factory.build(job, profile);
        assertTrue(result.isReady(), "大写 DCM 行必须计入可注册影像");
        assertEquals(1, result.getPlan().getImages().size());
    }

    @Test
    void dicomTmRawStudyTimeIsNormalizedToColonFormat() {
        stubSeries(SERIES_A);
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));
        job.setStudyTime("141554");
        PlanBuildResult result = factory.build(job, profile);
        assertTrue(result.isReady());
        assertEquals("14:15:54", result.getPlan().getStudy().getStudyTime());
    }

    @Test
    void dicomTmFractionalSuffixIsTruncatedOnNormalization() {
        // DICOM TM 合法带小数尾缀（HHMMSS.ffffff）：截断后归一，
        // 旧链冒号形态无小数位
        stubSeries(SERIES_A);
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));
        job.setStudyTime("080000.123456");
        PlanBuildResult result = factory.build(job, profile);
        assertTrue(result.isReady());
        assertEquals("08:00:00", result.getPlan().getStudy().getStudyTime());
    }

    @Test
    void nonSixDigitStudyTimeFormsPassThroughUnchanged() {
        stubSeries(SERIES_A);
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));
        job.setStudyTime("12:52:00");
        assertEquals("12:52:00",
                factory.build(job, profile).getPlan().getStudy().getStudyTime());
        job.setStudyTime("1252");
        assertEquals("1252",
                factory.build(job, profile).getPlan().getStudy().getStudyTime());
    }

    // ==================== 变换孪生 Series 合并（2026-09-29 collision-102 救济批；
    //                      2026-09-30 外审修复批=证据门禁＋字面桶并入真值桶；
    //                      2026-10-09 collision-4=孪生退出口由同检查字面并桶承接） ====================

    @Test
    void verifiedTwinMergesLiteralBucketIntoTruthBucket() {
        // xxx5 混装接管合法别名形态：L 桶全体文件头=真值 T（行集键=旧链接管
        // 重建的字面、文件头是设备真值——别名证据），transform(T)=L——字面桶
        // 并入真值桶（计划键=真值），孪生键随计划传递（事务/验证同判）
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_LITERAL), series(TWIN_TRUTH)));
        stubImage360(TWIN_LITERAL, twinDicomFile(TWIN_LITERAL, TWIN_TRUTH, 0));
        stubImage360(TWIN_TRUTH, twinDicomFile(TWIN_TRUTH, TWIN_TRUTH, 0));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size(), "证据核验通过后孪生合并只剩真值键一个系列");
        assertEquals(TWIN_TRUTH, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(1, plan.getExpectedSeriesCount());
        assertEquals(2, plan.getImages().size(), "两桶影像并入同一系列");
        assertEquals(2, plan.getExpectedImageCount());
        for (com.ykys.dicomparser.entity.Image image : plan.getImages()) {
            assertEquals(TWIN_TRUTH, image.getSeriesInstanceUid(),
                    "字面桶影像重挂真值键（ensureImages 按计划键挂系列，归属同源）");
        }
        assertEquals(Collections.singletonMap(TWIN_TRUTH, TWIN_LITERAL),
                plan.getTwinLiteralBySeriesUid(),
                "孪生键随计划传递（事务侧双实体冲突判定/验证面孪生键解析）");
        assertNotNull(plan.getTransform(), "变换档随计划传递");
    }

    @Test
    void nativeDistinctTwinKeysFallThroughToLiteralCollisionMerge() {
        // C29-1 反例（外审 2026-09-29-2216）：L 桶文件头=字面自身＝L 是设备
        // 原生系列而非旧链字面别名——孪生证据门禁拦下不写真值键；collision-4
        // 拍板（2026-10-09）后两键不再交事务响亮碰撞整批回滚，改并桶写字面
        // 键（与旧链落库形状一致）、两桶影像全挂该行、WARN 指纹留痕
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_LITERAL), series(TWIN_TRUTH)));
        stubImage360(TWIN_LITERAL, twinDicomFile(TWIN_LITERAL, TWIN_LITERAL, 0));
        stubImage360(TWIN_TRUTH, twinDicomFile(TWIN_TRUTH, TWIN_TRUTH, 0));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size(),
                "证据不符（头=字面自身）＝孪生通道退出，交同检查字面并桶：单行写字面键");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid(),
                "并桶键=变换字面（transform(L)=L 恒等；字面自身是计划键用其台账元数据）");
        assertEquals(1, plan.getExpectedSeriesCount());
        assertEquals(2, plan.getImages().size(), "两桶影像全挂字面行");
        for (com.ykys.dicomparser.entity.Image image : plan.getImages()) {
            assertEquals(TWIN_LITERAL, image.getSeriesInstanceUid(),
                    "真值桶影像重挂字面键（ensureImages 按计划键挂系列）");
        }
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty(),
                "无孪生键传递（并桶不动孪生键——双实体守卫的领地）");
        assertEquals(Collections.singletonMap(TWIN_LITERAL,
                        Arrays.asList(TWIN_LITERAL, TWIN_TRUTH)),
                plan.getMergedSourceUidsByLiteralUid(),
                "并桶源键集随计划传递（含字面键自身成键形态，事务侧查键集依据）");
    }

    @Test
    void twinEvidenceFailsOnUnparseableFileFallsThroughToLiteralMerge() {
        // 证据缺失形态之一（外审边界1）：L 桶文件介质门禁过（可读）但非
        // DICOM——解析失败＝孪生证据不完整、孪生通道退出（不写真值键）；
        // 剩余两键同落字面＝collision-4 并桶写字面键、检查照常 REGISTERED
        // （外审边界1 的响亮诉求由并桶 WARN 指纹承接）；缺文件形态由前置
        // 介质门禁先拦（waiting），证据门禁的可达失败面=解析失败/头值不符
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_LITERAL), series(TWIN_TRUTH)));
        stubImage360(TWIN_LITERAL, imageFile(TWIN_LITERAL, 0)); // 假字节文件
        stubImage360(TWIN_TRUTH, twinDicomFile(TWIN_TRUTH, TWIN_TRUTH, 0));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size(),
                "证据不完整（解析失败）＝孪生退出，交同检查字面并桶收口");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(2, plan.getImages().size());
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty());
    }

    @Test
    void twinTruthBucketHeaderMismatchFallsThroughToLiteralMerge() {
        // B7-1（2026-09-30 0015 复核）：T 桶行集键无来源标记——接管按行 UID
        // 权威重建、旧链归属键可落真值形，L 桶证据全过也不能反推 T 桶文件
        // 必为真值。T 桶文件头=第三系列 U（遗留异值）＝孪生证据不足退出；
        // 剩余两键同落字面＝collision-4 并桶写字面键（拆行/混行只在同检查
        // 内、WARN 指纹留痕；生产 102 现货 T 桶=本链解析〔头恒=T〕孪生面
        // 不受影响；本测钉的是守卫不再依赖该经验前提）
        String foreignHeader = "1.2.777.113704.1.111.10660.1789028756.9";
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_LITERAL), series(TWIN_TRUTH)));
        stubImage360(TWIN_LITERAL, twinDicomFile(TWIN_LITERAL, TWIN_TRUTH, 0));
        stubImage360(TWIN_TRUTH, twinDicomFile(TWIN_TRUTH, foreignHeader, 0));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size(),
                "T 桶头值异质（遗留异值）＝孪生不并，交同检查字面并桶统一收口");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(2, plan.getImages().size(), "两桶影像全挂字面行");
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty(),
                "无孪生键传递（不触发事务侧双实体判定）");
    }

    @Test
    void twinTruthBucketUnparseableFileFallsThroughToLiteralMerge() {
        // B7-1 对称失败面：T 桶混入不可解析文件＝孪生证据不完整退出（与 L 桶
        // 同判据——任一桶任一行缺失/解析失败/头值不符都拒并）；剩余两键同落
        // 字面交 collision-4 并桶收口
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_LITERAL), series(TWIN_TRUTH)));
        stubImage360(TWIN_LITERAL, twinDicomFile(TWIN_LITERAL, TWIN_TRUTH, 0));
        stubImage360(TWIN_TRUTH, imageFile(TWIN_TRUTH, 0)); // 假字节文件

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size(),
                "T 桶证据不完整（解析失败）＝孪生退出，交同检查字面并桶收口");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(2, plan.getImages().size());
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty());
    }

    @Test
    void transformWithoutTwinKeysKeepsSeriesSeparate() {
        // 字面键不在计划内（无接管重建行）＝普通多系列，不合并不重挂
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(SERIES_A), series(SERIES_B)));
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));
        stubImage360(SERIES_B, imageFile(SERIES_B, 0));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        assertEquals(2, result.getPlan().getSeries().size());
        assertEquals(2, result.getPlan().getImages().size());
        assertEquals(SERIES_A, result.getPlan().getImages().get(0).getSeriesInstanceUid());
        assertEquals(SERIES_B, result.getPlan().getImages().get(1).getSeriesInstanceUid());
    }

    @Test
    void ambiguousTwinMappingFallsThroughToLiteralMerge() {
        // 歧义守卫：两个真值同落一个字面（段 3 抹差）＝孪生通道整体退出
        // （不预设选边）；collision-4 后不再交 captureSeriesLiterals 响亮抛，
        // 三键同落字面并桶写单行、影像全挂、WARN 指纹留痕（R2 防静默合并
        // 误挂的诉求由指纹承接——并桶不静默）
        String truth2 = "1.2.276.113704.1.111.10660.1789028756.4";
        when(seriesRepository.findByJob(100L)).thenReturn(Arrays.asList(
                series(TWIN_LITERAL), series(TWIN_TRUTH), series(truth2)));
        stubImage360(TWIN_LITERAL, imageFile(TWIN_LITERAL, 0));
        stubImage360(TWIN_TRUTH, imageFile(TWIN_TRUTH, 0));
        stubImage360(truth2, imageFile(truth2, 0));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady(), "并桶后计划照常组装（不再交事务碰撞回滚）");
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size(), "三键同落一字面并成一桶");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(3, plan.getImages().size(), "三桶影像全挂字面行");
        for (com.ykys.dicomparser.entity.Image image : plan.getImages()) {
            assertEquals(TWIN_LITERAL, image.getSeriesInstanceUid());
        }
    }

    @Test
    void nonInjectiveTruthKeysMergeIntoSynthesizedLiteralSeries() {
        // collision-4 主形态（段替换非单射）：两个真值仅段 3 不同（840/276
        // 厂商根差）、字面键不是计划键——并桶写变换字面 L（与旧链落库形状
        // 一致）、两桶影像全挂该行；L 不在台账内＝Series 行元数据从并桶后
        // 首行所属源真值合成（UID 改写字面键——不补则该桶影像被静默丢弃）
        String truth2 = "1.2.276.113704.1.111.10660.1789028756.4";
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_TRUTH), series(truth2)));
        stubImage360(TWIN_TRUTH, imageFile(TWIN_TRUTH, 0));
        stubImage360(truth2, imageFile(truth2, 0));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size(), "两真值同落一字面并成一桶");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid(),
                "桶键=变换字面（非台账键，该行来自元数据合成）");
        assertEquals("CT", plan.getSeries().get(0).getModality(),
                "合成元数据其余解析字段原样保留");
        assertEquals(1, plan.getExpectedSeriesCount());
        assertEquals(2, plan.getImages().size());
        for (com.ykys.dicomparser.entity.Image image : plan.getImages()) {
            assertEquals(TWIN_LITERAL, image.getSeriesInstanceUid(),
                    "两真值桶影像全重挂字面键");
        }
        // 并桶后按路径+文件名定序（重试/追加重放同形）
        assertTrue(plan.getImages().get(0).getDocumentPath()
                        .compareTo(plan.getImages().get(1).getDocumentPath()) <= 0,
                "并桶影像按路径定序");
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty());
        assertEquals(Collections.singletonMap(TWIN_LITERAL,
                        Arrays.asList(TWIN_TRUTH, truth2)),
                plan.getMergedSourceUidsByLiteralUid(),
                "并桶源键集随计划传递（真值旧行承接复用/多实体冲突的事务侧依据，R2）");
    }

    @Test
    void literalKeyBucketExcludesForeignExamRowsInRegularLoad() {
        // R1（2026-10-09 collision-4 外审判实修复）常规装载面：自映射字面键
        // （transform(L)=L 恒等、段 3 已是 933）是同域他检查真值的变换汇聚点
        // ——域级桶查询（无检查条件）拉进他检查行（sdp 落他检查根）时逐行
        // 前缀证明排除、WARN 留痕归其属主检查，本检查行照常入计划
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(TWIN_LITERAL)));
        Image360Record own = imageFile(TWIN_LITERAL, 0);
        stubImage360(TWIN_LITERAL, own,
                foreignExamRow(TWIN_LITERAL, "1.2.840.1.7", "f.dcm"));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady(), result.getShortMessage());
        assertEquals(1, result.getPlan().getImages().size(), "他检查行不入计划");
        assertEquals(own.getSopInstanceUid(),
                result.getPlan().getImages().get(0).getSopInstanceUid());
    }

    @Test
    void mergeBucketExcludesForeignRowsAndRecordsAllSourceUids() {
        // R1 并桶面：collision-4 主形态两真值同落字面，其中一桶全是他检查行
        // （域级桶混入）——并桶逐行前缀证明排除、本检查行照常并桶；源键集
        // 全量记录（含全排除桶：排除发生在行级，源键是否本检查自有由行集
        // 决定，事务侧查键集仍需该源真值键）
        String truth2 = "1.2.276.113704.1.111.10660.1789028756.4";
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_TRUTH), series(truth2)));
        Image360Record own = imageFile(TWIN_TRUTH, 0);
        stubImage360(TWIN_TRUTH, own);
        stubImage360(truth2, foreignExamRow(truth2, truth2 + ".1", "g.dcm"));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady(), result.getShortMessage());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size());
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(1, plan.getImages().size(), "并桶只挂本检查行");
        assertEquals(own.getSopInstanceUid(), plan.getImages().get(0).getSopInstanceUid());
        assertEquals(Collections.singletonMap(TWIN_LITERAL,
                        Arrays.asList(TWIN_TRUTH, truth2)),
                plan.getMergedSourceUidsByLiteralUid(),
                "源键集全量记录（他检查行排除不改变源键记账）");
    }

    @Test
    void mergeSkippedWhenAllSourceRowsForeignKeepsOriginalKeys() {
        // R1 全排除形态：某字面组下本检查无任何自有影像＝该组并桶中止，
        // 源桶保持原键原样（计划仍持两个同字面键）——不静默吞检查也不把他
        // 检查行挂进计划，交事务 captureSeriesLiterals 兜底响亮回退（先于
        // 任何写、整检查 QUAR 不连坐他检查）
        String truth2 = "1.2.276.113704.1.111.10660.1789028756.4";
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_TRUTH), series(truth2)));
        stubImage360(TWIN_TRUTH, foreignExamRow(TWIN_TRUTH, TWIN_TRUTH + ".1", "f.dcm"));
        stubImage360(truth2, foreignExamRow(truth2, truth2 + ".1", "g.dcm"));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady(), "工厂层不吞检查：计划照常组装交事务碰撞判定");
        RegistrationPlan plan = result.getPlan();
        assertEquals(2, plan.getSeries().size(), "并桶跳过，两键保持原样");
        assertEquals(2, plan.getImages().size());
        assertTrue(plan.getMergedSourceUidsByLiteralUid().isEmpty(), "无并桶记账");
    }

    @Test
    void mergedBucketKeepsIdentityMappedRowsOnForeignLookingPaths() {
        // R1（2026-10-10 外审判实修复）mapped 豁免：多源身份复用行的来源路径
        // 落归档来源根（非当前 job 检查根），归属由持久身份六面证明——装载与
        // 字面桶采集都不走路径筛，并桶同构豁免；否则跨来源影像被误当「他检
        // 查行」排除：并桶 2 张变 1 张、注册报完成漏挂（修复前形态）
        String truth2 = "1.2.276.113704.1.111.10660.1789028756.4";
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_TRUTH), series(truth2)));
        Image360Record own = imageFile(TWIN_TRUTH, 0);
        stubImage360(TWIN_TRUTH, own);
        Image360Record archived = archivedIdentityRow(truth2, truth2 + ".1", "g.dcm");
        when(publishedImages.appliesTo(Mockito.any(HospitalProfile.class))).thenReturn(true);
        // 未 stub 的 List mock 返回空表而非 null（＝身份权威零行）——域级键
        // 必须显式 stub null 走域级查询
        when(publishedImages.resolve(Mockito.eq(job), Mockito.any(HospitalProfile.class),
                Mockito.eq(TWIN_TRUTH))).thenReturn(null);
        when(publishedImages.resolve(Mockito.eq(job), Mockito.any(HospitalProfile.class),
                Mockito.eq(truth2))).thenReturn(Collections.singletonList(archived));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady(), result.getShortMessage());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size());
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(2, plan.getImages().size(), "身份行照常并桶（sdp 归档根不误排）");
        assertEquals(own.getSopInstanceUid(), plan.getImages().get(0).getSopInstanceUid());
        assertEquals(archived.getSopInstanceUid(), plan.getImages().get(1).getSopInstanceUid());
        assertEquals(Collections.singletonMap(TWIN_LITERAL,
                        Arrays.asList(TWIN_TRUTH, truth2)),
                plan.getMergedSourceUidsByLiteralUid());
    }

    @Test
    void allMappedBucketsStillMergeWithoutExamRootRows() {
        // R1 全 mapped 形态：两桶行全部来自身份复用（sdp 全落归档根）——修复
        // 前全体被路径条件排除、并桶中止保持原键、事务碰撞整检查 QUAR；豁免
        // 后并桶照常写单行字面键、两张全挂，检查照常 REGISTERED
        String truth2 = "1.2.276.113704.1.111.10660.1789028756.4";
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_TRUTH), series(truth2)));
        Image360Record first = archivedIdentityRow(TWIN_TRUTH, TWIN_TRUTH + ".1", "f.dcm");
        Image360Record second = archivedIdentityRow(truth2, truth2 + ".1", "g.dcm");
        when(publishedImages.appliesTo(Mockito.any(HospitalProfile.class))).thenReturn(true);
        when(publishedImages.resolve(Mockito.eq(job), Mockito.any(HospitalProfile.class),
                Mockito.eq(TWIN_TRUTH))).thenReturn(Collections.singletonList(first));
        when(publishedImages.resolve(Mockito.eq(job), Mockito.any(HospitalProfile.class),
                Mockito.eq(truth2))).thenReturn(Collections.singletonList(second));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady(), result.getShortMessage());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size(), "全 mapped 并桶照常（不中止）");
        assertEquals(TWIN_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(2, plan.getImages().size());
        for (com.ykys.dicomparser.entity.Image image : plan.getImages()) {
            assertEquals(TWIN_LITERAL, image.getSeriesInstanceUid());
        }
    }

    @Test
    void noTransformProfileNeverMerges() {
        // 未配变换的院（transform=null）：即使真值键与字面键并存也不合并
        // （合并判据=变换函数本身）；两系列按原样进计划，事务侧行为同前
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(TWIN_LITERAL), series(TWIN_TRUTH)));
        stubImage360(TWIN_LITERAL, imageFile(TWIN_LITERAL, 0));
        stubImage360(TWIN_TRUTH, imageFile(TWIN_TRUTH, 0));

        PlanBuildResult result = factory.build(job, profile(5));

        assertTrue(result.isReady());
        assertEquals(2, result.getPlan().getSeries().size(), "无变换不合并，两系列并存");
        assertEquals(2, result.getPlan().getImages().size());
    }

    // ==================== 字面桶采集（2026-10 keep-old dcm 扩展批，v3.62） ====================

    /** SERIES_A 的写侧变换字面键（段 3→933）——keep-old 保留的旧链成功行挂此键 */
    private static final String SERIES_A_LITERAL = "1.2.933.113619.2.55.3.100.1";

    /** keep-old 保留的旧链字面桶成功行：series=字面键 L、1/1、sop 非空、
     *  sourceDocumentPath 落本检查根前缀（无发现根=裸检查根口径），并在
     *  finalRoot 下落真实可读文件（并入行与真值行过同一文件门禁） */
    private Image360Record keptLiteralRow(String sop, String name, String sourcePath) {
        String dir = "xxx2/2024/06/01/kept";
        try {
            Path file = tempDir.resolve(dir).resolve(name);
            Files.createDirectories(file.getParent());
            Files.write(file, "dicom-bytes".getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return Image360Record.builder()
                .domainId(DOMAIN)
                .seriesInstanceUid(SERIES_A_LITERAL)
                .sopInstanceUid(sop)
                .documentPath(dir)
                .documentName(name)
                .transportStatus(1)
                .parseStatus(1)
                .fileType("dcm")
                .sourceDocumentPath(sourcePath)
                .storageId(141)
                .modality("CT")
                .build();
    }

    @Test
    void keptLiteralBucketHarvestedIntoTruthPlan() {
        // ② 字面桶采集：keep-old 保住的旧链成功行挂 L=transform(T)，真值桶查询
        // 对它们是空集——采集并入真值桶 T，影像行重挂计划键（assemblePlan 桶键
        // 权威）；采集行 series≠T 不触发 build 的归属防御（该分支只对真值桶
        // 作用域查询负责）
        stubSeries(SERIES_A);
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));
        when(image360Repository.findByDomainAndSeries(DOMAIN, SERIES_A_LITERAL))
                .thenReturn(new ArrayList<Image360Record>(Arrays.asList(
                        keptLiteralRow("sop-l1", "k1.dcm", "/incoming/pacs/st-a/k1.dcm"),
                        keptLiteralRow("sop-l2", "k2.dcm", "/incoming/pacs/st-a/k2.dcm"))));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size());
        assertEquals(3, plan.getImages().size(), "真值 1＋采集 2");
        for (com.ykys.dicomparser.entity.Image image : plan.getImages()) {
            assertEquals(SERIES_A, image.getSeriesInstanceUid(),
                    "采集行重挂计划真值键（SOP 守卫/文件门禁全程过检）");
        }
    }

    @Test
    void harvestSkipsRowsOutsideExamRootOrWithoutSopOrNotSuccess() {
        // 准入三条件反例：来源路径落他检查根（共享字面键跨检查混入）、sop 空
        //（jpg 附件结构性无 sop）、非成功行（旧失败残骸）都不采集
        stubSeries(SERIES_A);
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));
        Image360Record jpgRow = Image360Record.builder().domainId(DOMAIN)
                .seriesInstanceUid(SERIES_A_LITERAL).sopInstanceUid(null)
                .documentPath("xxx2/2024/06/01/kept").documentName("w.jpg")
                .transportStatus(1).parseStatus(1).fileType("jpg")
                .sourceDocumentPath("/incoming/pacs/st-a/w.jpg").build();
        Image360Record failedRow = Image360Record.builder().domainId(DOMAIN)
                .seriesInstanceUid(SERIES_A_LITERAL).sopInstanceUid("sop-f")
                .documentPath("xxx2/2024/06/01/kept").documentName("f.dcm")
                .transportStatus(1).parseStatus(-1).fileType("dcm")
                .sourceDocumentPath("/incoming/pacs/st-a/f.dcm").build();
        when(image360Repository.findByDomainAndSeries(DOMAIN, SERIES_A_LITERAL))
                .thenReturn(new ArrayList<Image360Record>(Arrays.asList(
                        keptLiteralRow("sop-x", "x.dcm", "/other/study/x.dcm"),
                        jpgRow, failedRow)));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        assertEquals(1, result.getPlan().getImages().size(), "三反例全不入计划");
    }

    @Test
    void allKeptEmptyTruthBucketBuildsReadyPlan() {
        stubSeries(SERIES_A);
        when(image360Repository.findByDomainAndSeries(DOMAIN, SERIES_A))
                .thenReturn(Collections.emptyList());
        when(image360Repository.findByDomainAndSeries(DOMAIN, SERIES_A_LITERAL))
                .thenReturn(new ArrayList<Image360Record>(Arrays.asList(
                        keptLiteralRow("sop-l1", "k1.dcm", "/incoming/pacs/st-a/k1.dcm"))));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady(), result.getShortMessage());
        assertEquals(1, result.getPlan().getImages().size());
        assertEquals(SERIES_A, result.getPlan().getImages().get(0).getSeriesInstanceUid());
        assertTrue(result.getPlan().getTwinLiteralBySeriesUid().isEmpty(),
                "采集不动孪生键");
    }

    @Test
    void harvestDedupSopsAlreadyInTruthBucket() {
        // 部分保留形态（两拦笔 kept-N＋新-1 同族）：真值桶已有同 sop（本链新
        // 发布行）不重复采集——并桶在 sop 级收口
        stubSeries(SERIES_A);
        Image360Record truthRow = imageFile(SERIES_A, 0);
        stubImage360(SERIES_A, truthRow);
        when(image360Repository.findByDomainAndSeries(DOMAIN, SERIES_A_LITERAL))
                .thenReturn(new ArrayList<Image360Record>(Arrays.asList(
                        keptLiteralRow(truthRow.getSopInstanceUid(), "k1.dcm",
                                "/incoming/pacs/st-a/k1.dcm"),
                        keptLiteralRow("sop-l2", "k2.dcm", "/incoming/pacs/st-a/k2.dcm"))));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        assertEquals(2, result.getPlan().getImages().size(), "同 sop 去重只采 1");
    }

    @Test
    void literalKeyAlsoPlanKeySkipsHarvest() {
        // 互斥不叠加：字面键自身也是计划键（孪生成对形态）＝孪生合并的领地，
        // 采集不触发——两桶经自身键的常规路径入计划后，假字节文件证据不成立
        // ＝孪生退出，两键同落字面交 collision-4 并桶（原生 L 形：字面键在
        // 台账内用其自身元数据）。并桶影像=2 钉死采集零叠加（叠加会成 3：
        // 字面桶行被采集重复并入）
        when(seriesRepository.findByJob(100L))
                .thenReturn(Arrays.asList(series(SERIES_A), series(SERIES_A_LITERAL)));
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));
        stubImage360(SERIES_A_LITERAL, imageFile(SERIES_A_LITERAL, 0));

        PlanBuildResult result = factory.build(job, profileWithSeriesTransform());

        assertTrue(result.isReady());
        RegistrationPlan plan = result.getPlan();
        assertEquals(1, plan.getSeries().size(), "两键同落字面并成一桶");
        assertEquals(SERIES_A_LITERAL, plan.getSeries().get(0).getSeriesInstanceUid());
        assertEquals(2, plan.getImages().size(), "并桶影像=2（字面键是计划键时采集恒不触发）");
        assertTrue(plan.getTwinLiteralBySeriesUid().isEmpty(),
                "假字节证据不成立＝孪生退出，但采集面恒不叠加");
    }

    @Test
    void noTransformNeverHarvests() {
        // transform 未配恒无操作（非变换院无字面键可推导）：字面桶查询不发生
        stubSeries(SERIES_A);
        stubImage360(SERIES_A, imageFile(SERIES_A, 0));

        PlanBuildResult result = factory.build(job, profile(5));

        assertTrue(result.isReady());
        assertEquals(1, result.getPlan().getImages().size());
        verify(image360Repository, never()).findByDomainAndSeries(DOMAIN, SERIES_A_LITERAL);
    }

    // ==================== uk 认领 no-op 完成（2026-10 v3.67 uk 批） ====================

    @Test
    void ukClaimedArtifactsWithNoPendingCompleteAsNoOp() {
        // 全认领 job（发布事务 uk 认领跳过）本检查根下 image360 零行——工件
        // FAILED+UK_CLAIMED 指纹在场且无 PENDING 悬行＝no-op 完成（plan==null
        // 交编排直转 REGISTERED）；修复前「无可注册影像（防御）」无限重领
        stubSeries(SERIES_A);
        stubImage360(SERIES_A);
        when(artifactRepository.findByJobIds(any()))
                .thenReturn(Collections.singletonMap(100L,
                        Collections.singletonList(ukClaimedArtifact())));
        when(artifactRepository.countPending(100L, "incoming/pacs/st-a")).thenReturn(0);

        PlanBuildResult result = factory.build(job, profile);

        assertTrue(result.isReady());
        assertNull(result.getPlan(), "no-op 完成：计划恒空");
        assertTrue(result.getShortMessage().contains("uk 认领"));
    }

    @Test
    void ukClaimedNoOpRequiresZeroPendingArtifacts() {
        // 反例：认领指纹在场但仍有 PENDING 悬行（涓流新到/认领文件未终局）＝
        // 不能 no-op 收口（否则悬行永不被追加轮处理），维持 waiting 防御
        stubSeries(SERIES_A);
        stubImage360(SERIES_A);
        when(artifactRepository.findByJobIds(any()))
                .thenReturn(Collections.singletonMap(100L,
                        Collections.singletonList(ukClaimedArtifact())));
        when(artifactRepository.countPending(100L, "incoming/pacs/st-a")).thenReturn(2);

        PlanBuildResult result = factory.build(job, profile);

        assertFalse(result.isReady());
        assertEquals("无可注册影像（防御）已告警", result.getShortMessage());
    }

    @Test
    void failedArtifactWithoutUkClaimedClassKeepsWaiting() {
        // 反例：工件 FAILED 但 errorClass 非 UK_CLAIMED（PARSE_FAILED 等真失败
        // 投影）——指纹判据不满足，维持 waiting，不把真失败批误收成 no-op 完成
        stubSeries(SERIES_A);
        stubImage360(SERIES_A);
        SyncArtifact parseFailed = new SyncArtifact();
        parseFailed.setJobId(100L);
        parseFailed.setRemotePath("1.dcm");
        parseFailed.setState("FAILED");
        parseFailed.setErrorClass("PARSE_FAILED");
        when(artifactRepository.findByJobIds(any()))
                .thenReturn(Collections.singletonMap(100L,
                        Collections.singletonList(parseFailed)));
        when(artifactRepository.countPending(100L, "incoming/pacs/st-a")).thenReturn(0);

        PlanBuildResult result = factory.build(job, profile);

        assertFalse(result.isReady());
        assertEquals("无可注册影像（防御）已告警", result.getShortMessage());
    }

    /** uk 认领指纹工件：发布事务 markUkClaimedArtifacts 的终局形态 */
    private SyncArtifact ukClaimedArtifact() {
        SyncArtifact artifact = new SyncArtifact();
        artifact.setJobId(100L);
        artifact.setRemotePath("1.dcm");
        artifact.setState("FAILED");
        artifact.setErrorClass(com.ykys.dicomparser.application.Image360PublishService
                .UK_CLAIMED_ERROR_CLASS);
        return artifact;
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
        // studyTime 留空：断言 00:00:00 默认值（旧契约）
        return job;
    }

    private HospitalProfile profile(Integer oracleHospitalId) {
        // 非空值=已配置；null=未配置（与 yml 装配语义一致——显式配空走双参重载）
        return profile(oracleHospitalId, oracleHospitalId != null);
    }

    private HospitalProfile profile(Integer oracleHospitalId, boolean configured) {
        return HospitalProfile.builder()
                .hospitalCode("xxx2")
                .domainId(DOMAIN)
                .finalRoot(tempDir.toString())
                .oracleHospitalId(oracleHospitalId)
                .oracleHospitalIdConfigured(configured)
                .build();
    }

    /** 配了 Series 段 3 变换（933）的院档（孪生合并测试用，xxx5 实配同形） */
    private HospitalProfile profileWithSeriesTransform() {
        return HospitalProfile.builder()
                .hospitalCode("xxx2")
                .domainId(DOMAIN)
                .finalRoot(tempDir.toString())
                .oracleHospitalId(5)
                .oracleHospitalIdConfigured(true)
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

    private void stubSeries(String seriesUid) {
        when(seriesRepository.findByJob(100L))
                .thenReturn(Collections.singletonList(series(seriesUid)));
    }

    /** 生成一条合格 image360 行并在 finalRoot 下落一个真实可读文件 */
    private Image360Record imageFile(String seriesUid, int index) {
        String sop = seriesUid + "." + (index + 1);
        String dir = "xxx2/2024/06/01/" + seriesUid.hashCode();
        String name = "img" + index + ".dcm";
        try {
            Path file = tempDir.resolve(dir).resolve(name);
            Files.createDirectories(file.getParent());
            Files.write(file, "dicom-bytes".getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return qualifying(seriesUid, sop, dir, name);
    }

    /** 生成一条合格 image360 行（行集键=rowKeyUid）并在 finalRoot 下落一个真
     *  DICOM 文件（头段携带 headerSeriesUid）——孪生证据核验走真实 dcm4che
     *  头段读取，行集键与文件头可分离构造（别名/原生两形态） */
    private Image360Record twinDicomFile(String rowKeyUid, String headerSeriesUid, int index) {
        String sop = rowKeyUid + "." + (index + 1);
        String dir = "xxx2/2024/06/01/" + rowKeyUid.hashCode();
        String name = "img" + index + ".dcm";
        try {
            Path file = tempDir.resolve(dir).resolve(name);
            Files.createDirectories(file.getParent());
            com.ykys.dicomparser.testsupport.SampleDicomFiles.writeStandardDicom(
                    file, STUDY_UID, headerSeriesUid, sop);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return qualifying(rowKeyUid, sop, dir, name);
    }

    /** 合格行（dcm + transport1 + parse1），不落盘——用于不需要文件存在的分支；
     *  来源路径落本检查根前缀（remoteStudyRoot=incoming/pacs/st-a、无发现根，
     *  R1 行准入默认自有行） */
    private Image360Record qualifying(String seriesUid, String sop, String dir, String name) {
        return Image360Record.builder()
                .domainId(DOMAIN)
                .seriesInstanceUid(seriesUid)
                .sopInstanceUid(sop)
                .documentPath(dir)
                .documentName(name)
                .transportStatus(1)
                .parseStatus(1)
                .fileType("dcm")
                .sourceDocumentPath("/incoming/pacs/st-a/" + name)
                .storageId(141)
                .modality("CT")
                .build();
    }

    /** 他检查行（域级桶混入形态，R1）：合格 dcm 行但来源路径落他检查根——
     *  需真实可读文件（常规装载进 allQualified 过文件门禁） */
    private Image360Record foreignExamRow(String seriesUid, String sop, String name) {
        String dir = "xxx2/foreign";
        try {
            Path file = tempDir.resolve(dir).resolve(name);
            Files.createDirectories(file.getParent());
            Files.write(file, "dicom-bytes".getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return Image360Record.builder()
                .domainId(DOMAIN)
                .seriesInstanceUid(seriesUid)
                .sopInstanceUid(sop)
                .documentPath(dir)
                .documentName(name)
                .transportStatus(1)
                .parseStatus(1)
                .fileType("dcm")
                .sourceDocumentPath("/other/study/" + name)
                .storageId(141)
                .modality("CT")
                .build();
    }

    /** 多源身份复用行（v3.66 mapped 豁免反例）：合格 dcm 行＋真实可读文件，
     *  来源路径落归档来源根——归属由持久身份六面证明（resolver 解析通道），
     *  非当前 job 检查根，路径前缀证明对其恒假 */
    private Image360Record archivedIdentityRow(String seriesUid, String sop, String name) {
        String dir = "xxx2/archived/" + seriesUid.hashCode();
        try {
            Path file = tempDir.resolve(dir).resolve(name);
            Files.createDirectories(file.getParent());
            Files.write(file, "dicom-bytes".getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return Image360Record.builder()
                .domainId(DOMAIN)
                .seriesInstanceUid(seriesUid)
                .sopInstanceUid(sop)
                .documentPath(dir)
                .documentName(name)
                .transportStatus(1)
                .parseStatus(1)
                .fileType("dcm")
                .sourceDocumentPath("/archive/old-study/" + name)
                .storageId(141)
                .modality("CT")
                .build();
    }

    private void stubImage360(String seriesUid, Image360Record... rows) {
        List<Image360Record> list = new ArrayList<Image360Record>(Arrays.asList(rows));
        when(image360Repository.findByDomainAndSeries(DOMAIN, seriesUid)).thenReturn(list);
    }
}
