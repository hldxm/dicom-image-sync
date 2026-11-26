package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.domain.model.RegistrationPlan;
import com.ykys.dicomparser.domain.model.RegistrationResult;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;
import com.ykys.dicomparser.port.OracleRegistrationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Oracle 单事务注册（代码设计 7.4 / 7.5）：全新插入、幂等命中
 * （提交后崩溃恢复）、各归属/路径冲突回滚、插入行数核对、计数完整性。
 */
class OracleRegistrationTransactionTest {

    private static final String STUDY_UID = "1.2.840.113619.2.55.3.100";
    private static final String SERIES_A = "1.2.840.113619.2.55.3.100.1";
    private static final String SERIES_B = "1.2.840.113619.2.55.3.100.2";
    private static final String SOP_A1 = "1.2.840.113619.2.55.3.100.1.1";
    private static final String SOP_B1 = "1.2.840.113619.2.55.3.100.2.1";
    // 旧链 DWD 归属空间形态（xxx5 实勘样本）：行集 Series 第 3 段 933、
    // 旧行 Study 第 3 段 936，设备真值第 3 段 692
    private static final String LEGACY_SERIES = "1.20260820172139.933.3315";
    private static final String LEGACY_STUDY_UID = "1.20260820172138.936.3312";
    private static final String DEVICE_STUDY_UID = "1.20260820172138.692.3312";
    // dr 设备纯数字短真值（2026-09-23 深夜 QUAR 主体形态：计划无点分，旧链 936 点分）
    private static final String NUMERIC_STUDY_UID = "1147650";
    // xxx5 变换档落库字面值（2026-09-24 写侧转化批：医院5 C/936/933）——
    // 真值第 3 段 840 换字面量后的形态
    private static final String TRANSFORMED_STUDY_UID = "1.2.936.113619.2.55.3.100";
    private static final String TRANSFORMED_SERIES_A = "1.2.933.113619.2.55.3.100.1";
    private static final String TRANSFORMED_SERIES_B = "1.2.933.113619.2.55.3.100.2";
    private static final String TRANSFORMED_NUMERIC_STUDY = "1.2.936.1147650";

    private OracleRegistrationRepository repository;
    private OracleRegistrationTransaction transaction;

    @BeforeEach
    void setUp() {
        repository = Mockito.mock(OracleRegistrationRepository.class);
        transaction = new OracleRegistrationTransaction(repository);
        // 默认：三表全空（全新插入路径），selectKey 均回填 id
        when(repository.findStudiesByInstanceUid(anyString())).thenReturn(Collections.emptyList());
        when(repository.findSeriesByInstanceUid(anyString())).thenReturn(Collections.emptyList());
        when(repository.findImagesBySopInstanceUid(anyString())).thenReturn(Collections.emptyList());
        when(repository.insertStudy(any(Study.class))).thenAnswer(withStudyId(7001));
        when(repository.insertSeries(any(Series.class))).thenAnswer(withSeriesId(8001));
        when(repository.insertImage(any(Image.class))).thenAnswer(withImageId(9001));
        // L2 批量化桥接桩：批量方法转发到上面已 stub 的单行方法——既有 601 行
        // 用例的 stub/verify/捕获断言零改造（insertImage 调用计数经转发保留）；
        // 真实批语义（预取/影响行数核对、计划内去重、单往返）由 L2 新增用例
        // 用独立桩验证
        doAnswer(invocation -> {
            List<String> uids = invocation.getArgument(0);
            List<Series> rows = new ArrayList<Series>(uids.size());
            for (String uid : uids) {
                rows.addAll(repository.findSeriesByInstanceUid(uid));
            }
            return rows;
        }).when(repository).findSeriesByInstanceUids(anyList());
        doAnswer(invocation -> {
            List<String> sops = invocation.getArgument(0);
            List<Image> rows = new ArrayList<Image>(sops.size());
            for (String sop : sops) {
                rows.addAll(repository.findImagesBySopInstanceUid(sop));
            }
            return rows;
        }).when(repository).findImagesBySopInstanceUids(anyList());
        doAnswer(invocation -> {
            List<Image> images = invocation.getArgument(0);
            int affected = 0;
            for (Image image : images) {
                affected += repository.insertImage(image);
            }
            return affected;
        }).when(repository).insertImages(anyList());
        doAnswer(invocation -> {
            int count = invocation.getArgument(0);
            List<Integer> ids = new ArrayList<Integer>(count);
            for (int i = 0; i < count; i++) {
                ids.add(9001 + i);
            }
            return ids;
        }).when(repository).nextImageIds(anyInt());
    }

    // ==================== 全新 ====================

    @Test
    void freshPlanInsertsAllRowsAndCompletes() {
        RegistrationPlan plan = plan();
        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        assertEquals(2, result.getExpectedSeriesCount());
        assertEquals(2, result.getExpectedImageCount());
        assertEquals(2, result.getConfirmedSeriesCount());
        assertEquals(2, result.getConfirmedImageCount());
        verify(repository, times(1)).insertStudy(any(Study.class));
        verify(repository, times(2)).insertSeries(any(Series.class));
        verify(repository, times(2)).insertImage(any(Image.class));
        assertEquals(Integer.valueOf(7001), plan.getStudy().getCommonStudyId());
        assertEquals(Integer.valueOf(8001), plan.getSeries().get(0).getCommonSeriesId());
        assertEquals(plan.getStudy().getCommonStudyId(),
                plan.getSeries().get(1).getCommonStudyId(), "Series 必须挂接同一检查");
        assertEquals(plan.getSeries().get(0).getCommonSeriesId(),
                plan.getImages().get(0).getCommonSeriesId());
    }

    // ==================== 幂等 / 崩溃恢复（7.5） ====================

    @Test
    void committedOracleButMysqlStillTwoRebuildsIdempotently() {
        // Oracle 已提交（上一轮 7.5 场景），MySQL 仍 2 → 下轮重建同一计划
        Study existingStudy = studyRow();
        existingStudy.setCommonStudyId(7001);
        when(repository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(existingStudy));
        Series existingA = seriesRow(SERIES_A);
        existingA.setCommonSeriesId(8001);
        existingA.setCommonStudyId(7001);
        Series existingB = seriesRow(SERIES_B);
        existingB.setCommonSeriesId(8002);
        existingB.setCommonStudyId(7001);
        when(repository.findSeriesByInstanceUid(SERIES_A))
                .thenReturn(Collections.singletonList(existingA));
        when(repository.findSeriesByInstanceUid(SERIES_B))
                .thenReturn(Collections.singletonList(existingB));
        Image existingA1 = imageRow(SERIES_A, SOP_A1);
        existingA1.setCommonSeriesId(8001);
        Image existingB1 = imageRow(SERIES_B, SOP_B1);
        existingB1.setCommonSeriesId(8002);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(existingA1));
        when(repository.findImagesBySopInstanceUid(SOP_B1))
                .thenReturn(Collections.singletonList(existingB1));

        RegistrationPlan plan = plan();
        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImage(any(Image.class));
        assertEquals(2, result.getConfirmedSeriesCount());
        assertEquals(2, result.getConfirmedImageCount());
    }

    // ==================== Study 冲突 ====================

    @Test
    void multipleStudyRowsRollBack() {
        Study first = studyRow();
        first.setCommonStudyId(7001);
        Study second = studyRow();
        second.setCommonStudyId(7002);
        when(repository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Arrays.asList(first, second));
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void studyHospitalConflictRollsBack() {
        Study existing = studyRow();
        existing.setCommonStudyId(7001);
        existing.setHospitalId(99);
        when(repository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(existing));
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
    }

    @Test
    void studyHospitalNullDbAndNullPlanReuseWithoutInsert() {
        RegistrationPlan plan = plan();
        plan.getStudy().setHospitalId(null);
        Study legacyNull = studyRow();
        legacyNull.setCommonStudyId(7001);
        legacyNull.setHospitalId(null);
        when(repository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(legacyNull));

        assertTrue(transaction.register(plan).isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void studyHospitalZeroDbMatchesNullPlan() {
        // 库内 0（旧链 xxx5 2025-05~08 实测形态）+ 计划 NULL = 等价复用
        RegistrationPlan plan = plan();
        plan.getStudy().setHospitalId(null);
        Study legacyZero = studyRow();
        legacyZero.setCommonStudyId(7001);
        legacyZero.setHospitalId(0);
        when(repository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(legacyZero));

        assertTrue(transaction.register(plan).isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void studyHospitalNullDbMatchesZeroPlan() {
        // 库内 NULL + 计划 0 = 等价复用（对称面：真数字仍严格比对）
        RegistrationPlan plan = plan();
        plan.getStudy().setHospitalId(0);
        Study legacyNull = studyRow();
        legacyNull.setCommonStudyId(7001);
        legacyNull.setHospitalId(null);
        when(repository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(legacyNull));

        assertTrue(transaction.register(plan).isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void studyInsertNotOneRowRollsBack() {
        when(repository.insertStudy(any(Study.class))).thenReturn(0);
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
    }

    // ==================== Series 冲突 ====================

    @Test
    void seriesUnderDifferentStudyRollsBack() {
        Series existing = seriesRow(SERIES_A);
        existing.setCommonSeriesId(8001);
        existing.setCommonStudyId(9999);
        when(repository.findSeriesByInstanceUid(SERIES_A))
                .thenReturn(Collections.singletonList(existing));
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
    }

    @Test
    void multipleSeriesRowsRollBack() {
        Series first = seriesRow(SERIES_A);
        first.setCommonSeriesId(8001);
        Series second = seriesRow(SERIES_A);
        second.setCommonSeriesId(8002);
        when(repository.findSeriesByInstanceUid(SERIES_A))
                .thenReturn(Arrays.asList(first, second));
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
    }

    @Test
    void seriesInsertWithoutGeneratedIdRollsBack() {
        when(repository.insertSeries(any(Series.class))).thenAnswer(invocation -> {
            Series series = invocation.getArgument(0);
            series.setCommonSeriesId(null); // 序列未回填 → 违约
            return 1;
        });
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
    }

    // ==================== 锚定前置（2026-09-22 行 UID 权威批） ====================

    @Test
    void anchorsFormEquivalentLegacyStudyZeroWrite() {
        // 存量主体形态：计划 Series UID（行集 933 形）在 Oracle 已有旧行，其
        // Study UID 是 936 形——与计划 Study UID（文件真值 692 形）仅第 3 段
        // 不同=同一检查两套编号，锚定复用零写入（不重复插检查、不撞归属校验）
        Series legacy = seriesRow(LEGACY_SERIES);
        legacy.setCommonSeriesId(8001);
        legacy.setCommonStudyId(1424488);
        legacy.setStudyInstanceUid(LEGACY_STUDY_UID);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(legacy));
        Study legacyStudy = studyRow();
        legacyStudy.setCommonStudyId(1424488);
        legacyStudy.setStudyInstanceUid(LEGACY_STUDY_UID);
        legacyStudy.setHospitalId(0);
        when(repository.findStudiesByInstanceUid(LEGACY_STUDY_UID))
                .thenReturn(Collections.singletonList(legacyStudy));
        Image legacyImage = imageRow(LEGACY_SERIES, SOP_A1);
        legacyImage.setCommonSeriesId(8001);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(legacyImage));

        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        study.setHospitalId(0);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(LEGACY_SERIES))),
                new ArrayList<Image>(Arrays.asList(imageRow(LEGACY_SERIES, SOP_A1))),
                1, 1, new StudyJobKey("xxx2", "/incoming/pacs/study-a", 100L));

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImage(any(Image.class));
    }

    @Test
    void anchorInsertsMissingSeriesUnderLegacyStudy() {
        // 部分缺失形态：933 形 Series 已在（锚定 936 study），余 Series/影像
        // 补插在锚下——commonStudyId 用锚的 1424488（计划 study 无库内 id）
        Series legacy = seriesRow(LEGACY_SERIES);
        legacy.setCommonSeriesId(8001);
        legacy.setCommonStudyId(1424488);
        legacy.setStudyInstanceUid(LEGACY_STUDY_UID);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(legacy));
        Study legacyStudy = studyRow();
        legacyStudy.setCommonStudyId(1424488);
        legacyStudy.setStudyInstanceUid(LEGACY_STUDY_UID);
        legacyStudy.setHospitalId(0);
        when(repository.findStudiesByInstanceUid(LEGACY_STUDY_UID))
                .thenReturn(Collections.singletonList(legacyStudy));
        Image legacyImage = imageRow(LEGACY_SERIES, SOP_A1);
        legacyImage.setCommonSeriesId(8001);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(legacyImage));

        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        study.setHospitalId(0);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(
                        seriesRow(LEGACY_SERIES), seriesRow(SERIES_B))),
                new ArrayList<Image>(Arrays.asList(
                        imageRow(LEGACY_SERIES, SOP_A1), imageRow(SERIES_B, SOP_B1))),
                2, 2, new StudyJobKey("xxx2", "/incoming/pacs/study-a", 100L));

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, times(1)).insertSeries(any(Series.class));
        verify(repository, times(1)).insertImage(any(Image.class));
        // 缺的 Series 挂在锚定检查名下（1424488），非计划 study 的空 id
        assertEquals(Integer.valueOf(1424488),
                plan.getSeries().get(1).getCommonStudyId());
        // STUDYINSTANCEUID 必须同继承锚定值（身份两字段一致，外审 U1）：
        // 只挂数字 id 的混身份行会让下轮锚定环判"既有行跨多个检查"回滚
        assertEquals(LEGACY_STUDY_UID, plan.getSeries().get(1).getStudyInstanceUid());
    }

    @Test
    void anchoredInsertCommitThenReRegisterIdempotent() {
        // 外审 U1 回归（探针 reviewAnchoredInsertCommitsMixedStudyUidsAndBreaksRetry
        // 的修复钉）：锚定补插 Series 若带计划 Study UID（混身份）落库，下轮
        // 重建同一计划（7.5 崩溃恢复/MySQL 交接失败重试同型）锚定环会判
        // "既有行跨多个检查"回滚→QUARANTINED。补插继承锚定完整身份后，
        // 第二轮全命中零写入幂等
        Series legacy = seriesRow(LEGACY_SERIES);
        legacy.setCommonSeriesId(8001);
        legacy.setCommonStudyId(1424488);
        legacy.setStudyInstanceUid(LEGACY_STUDY_UID);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(legacy));
        Study legacyStudy = studyRow();
        legacyStudy.setCommonStudyId(1424488);
        legacyStudy.setStudyInstanceUid(LEGACY_STUDY_UID);
        legacyStudy.setHospitalId(0);
        when(repository.findStudiesByInstanceUid(LEGACY_STUDY_UID))
                .thenReturn(Collections.singletonList(legacyStudy));
        Image legacyImage = imageRow(LEGACY_SERIES, SOP_A1);
        legacyImage.setCommonSeriesId(8001);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(legacyImage));

        // 第一轮：SERIES_B 缺失补插（selectKey 回填），捕获落库对象
        assertTrue(transaction.register(legacyAnchorPlanWithMissingB()).isComplete());
        ArgumentCaptor<Series> insertedSeries = ArgumentCaptor.forClass(Series.class);
        ArgumentCaptor<Image> insertedImage = ArgumentCaptor.forClass(Image.class);
        verify(repository, times(1)).insertSeries(insertedSeries.capture());
        verify(repository, times(1)).insertImage(insertedImage.capture());

        // 模拟 Oracle 已提交：第二轮重建同一计划（全新对象，Series 行 UID
        // 同源），上一轮补插的行已在库内——全命中零写入
        when(repository.findSeriesByInstanceUid(SERIES_B))
                .thenReturn(Collections.singletonList(insertedSeries.getValue()));
        when(repository.findImagesBySopInstanceUid(SOP_B1))
                .thenReturn(Collections.singletonList(insertedImage.getValue()));

        RegistrationResult retry = transaction.register(legacyAnchorPlanWithMissingB());

        assertTrue(retry.isComplete(), "第二轮应幂等复用而非判跨检查回滚");
        assertEquals(2, retry.getConfirmedSeriesCount());
        assertEquals(2, retry.getConfirmedImageCount());
        verify(repository, times(1)).insertSeries(any(Series.class));
        verify(repository, times(1)).insertImage(any(Image.class));
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void nonEquivalentAnchorStudyRejects() {
        // 真不同检查：命中行 Study UID 与计划 Study UID 非形态等价（尾段也
        // 不同）→ 与既有归属校验同语义抛错回滚，不锚不错挂
        Series foreign = seriesRow(LEGACY_SERIES);
        foreign.setCommonSeriesId(8001);
        foreign.setCommonStudyId(9999);
        foreign.setStudyInstanceUid("1.20260820172138.936.9999");
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(foreign));

        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(LEGACY_SERIES))),
                new ArrayList<Image>(Arrays.asList(imageRow(LEGACY_SERIES, SOP_A1))),
                1, 1, new StudyJobKey("xxx2", "/incoming/pacs/study-a", 100L));

        assertThrows(ContractViolationException.class, () -> transaction.register(plan));
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void anchorRowsAcrossTwoStudiesRejects() {
        // 命中行跨两个检查（两个 Series 各挂不同 study）→ 不确定归属回滚
        Series first = seriesRow(LEGACY_SERIES);
        first.setCommonSeriesId(8001);
        first.setCommonStudyId(1424488);
        first.setStudyInstanceUid(LEGACY_STUDY_UID);
        Series second = seriesRow(SERIES_B);
        second.setCommonSeriesId(8002);
        second.setCommonStudyId(7002);
        second.setStudyInstanceUid(STUDY_UID);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(first));
        when(repository.findSeriesByInstanceUid(SERIES_B))
                .thenReturn(Collections.singletonList(second));

        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(
                        seriesRow(LEGACY_SERIES), seriesRow(SERIES_B))),
                new ArrayList<Image>(Arrays.asList(
                        imageRow(LEGACY_SERIES, SOP_A1), imageRow(SERIES_B, SOP_B1))),
                2, 2, new StudyJobKey("xxx2", "/incoming/pacs/study-a", 100L));

        assertThrows(ContractViolationException.class, () -> transaction.register(plan));
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void anchorStudyRowMissingRejects() {
        // 行集命中但锚定的 GENERALSTUDY 行缺失（孤儿 Series 数据异常）：响亮
        // 回滚，不回退重复插检查（否则 ensureSeries 撞归属校验回滚循环）
        Series legacy = seriesRow(LEGACY_SERIES);
        legacy.setCommonSeriesId(8001);
        legacy.setCommonStudyId(1424488);
        legacy.setStudyInstanceUid(LEGACY_STUDY_UID);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(legacy));
        // findStudiesByInstanceUid 缺省桩=空 → 锚定行缺失

        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(LEGACY_SERIES))),
                new ArrayList<Image>(Arrays.asList(imageRow(LEGACY_SERIES, SOP_A1))),
                1, 1, new StudyJobKey("xxx2", "/incoming/pacs/study-a", 100L));

        assertThrows(ContractViolationException.class, () -> transaction.register(plan));
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void studyUidFormEquivalenceMatrix() {
        // 形态等价规则矩阵：相等；点分≥4 段仅第 3 段不同（933/936 归属空间，
        // 含 ct 长链 936↔840 样本）；纯数字短 UID 按字面；段数不足、尾段
        // 不同、数字↔点分互不登对、null 族 = 不等价（null==null 除外）
        assertTrue(OracleRegistrationTransaction.formEquivalentStudyUid(
                LEGACY_STUDY_UID, DEVICE_STUDY_UID));
        assertTrue(OracleRegistrationTransaction.formEquivalentStudyUid(
                "1.2.936.113704.1.111.9044.1735960118.1",
                "1.2.840.113704.1.111.9044.1735960118.1"));
        assertTrue(OracleRegistrationTransaction.formEquivalentStudyUid(
                "7740468", "7740468"));
        assertTrue(OracleRegistrationTransaction.formEquivalentStudyUid(null, null));
        assertFalse(OracleRegistrationTransaction.formEquivalentStudyUid(
                LEGACY_STUDY_UID, "1.20260820172138.936.9999"));
        assertFalse(OracleRegistrationTransaction.formEquivalentStudyUid(
                "7740468", "7740469"));
        assertFalse(OracleRegistrationTransaction.formEquivalentStudyUid(
                "1.2.3.4", "1.2.3"));
        assertFalse(OracleRegistrationTransaction.formEquivalentStudyUid(
                "7740468", LEGACY_STUDY_UID));
        assertFalse(OracleRegistrationTransaction.formEquivalentStudyUid(
                null, LEGACY_STUDY_UID));
    }

    // ==================== 窄通道（2026-09-24 dr 纯数字批） ====================

    @Test
    void numericPlanAnchorsDottedLegacyStudyViaNarrowChannel() {
        // dr 459 笔形态：计划 Study=设备纯数字短真值（无点分），计划 Series
        //（933 形）命中旧链行、归属 936 点分 Study——形态等价无从建立，窄通道
        // 信任行集归属锚定复用，不再逐笔 QUAR；检查行唯一+HOSPITALID 空值族
        // 等价照旧把门
        Series legacy = seriesRow(LEGACY_SERIES);
        legacy.setCommonSeriesId(8001);
        legacy.setCommonStudyId(1424488);
        legacy.setStudyInstanceUid(LEGACY_STUDY_UID);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(legacy));
        Study legacyStudy = studyRow();
        legacyStudy.setCommonStudyId(1424488);
        legacyStudy.setStudyInstanceUid(LEGACY_STUDY_UID);
        legacyStudy.setHospitalId(0);
        when(repository.findStudiesByInstanceUid(LEGACY_STUDY_UID))
                .thenReturn(Collections.singletonList(legacyStudy));
        Image legacyImage = imageRow(LEGACY_SERIES, SOP_A1);
        legacyImage.setCommonSeriesId(8001);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(legacyImage));

        Study study = studyRow();
        study.setStudyInstanceUid(NUMERIC_STUDY_UID);
        study.setHospitalId(null);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(LEGACY_SERIES))),
                new ArrayList<Image>(Arrays.asList(imageRow(LEGACY_SERIES, SOP_A1))),
                1, 1, new StudyJobKey("xxx5_dr", "dr/20260101/1147650", 100L));

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImage(any(Image.class));
    }

    @Test
    void numericPlanAnchorsDifferentNumericStudyTrustingRowSet() {
        // 窄通道不区分锚行形态（数字≠数字同样放行）：归属证据全权由行集归属
        // 承担——Series 行集命中谁，检查就是谁，Study UID 串不再背书
        Series legacy = seriesRow(LEGACY_SERIES);
        legacy.setCommonSeriesId(8001);
        legacy.setCommonStudyId(1424488);
        legacy.setStudyInstanceUid("7740469");
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(legacy));
        Study otherNumeric = studyRow();
        otherNumeric.setCommonStudyId(1424488);
        otherNumeric.setStudyInstanceUid("7740469");
        otherNumeric.setHospitalId(null);
        when(repository.findStudiesByInstanceUid("7740469"))
                .thenReturn(Collections.singletonList(otherNumeric));
        Image legacyImage = imageRow(LEGACY_SERIES, SOP_A1);
        legacyImage.setCommonSeriesId(8001);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(legacyImage));

        Study study = studyRow();
        study.setStudyInstanceUid(NUMERIC_STUDY_UID);
        study.setHospitalId(null);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(LEGACY_SERIES))),
                new ArrayList<Image>(Arrays.asList(imageRow(LEGACY_SERIES, SOP_A1))),
                1, 1, new StudyJobKey("xxx5_dr", "dr/20260101/1147650", 100L));

        assertTrue(transaction.register(plan).isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void dottedPlanAgainstNumericAnchorStillRejects() {
        // 窄通道单向门：只认"计划无点分"。点分计划真值撞数字锚行=形态不等价
        // 照旧回滚——点分形态若宽放行，同院同码 UID 只差时间戳/序号段，
        // 区分度塌陷会把两笔检查错并成一笔
        Series numericStudyRow = seriesRow(LEGACY_SERIES);
        numericStudyRow.setCommonSeriesId(8001);
        numericStudyRow.setCommonStudyId(1424488);
        numericStudyRow.setStudyInstanceUid(NUMERIC_STUDY_UID);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(numericStudyRow));

        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(LEGACY_SERIES))),
                new ArrayList<Image>(Arrays.asList(imageRow(LEGACY_SERIES, SOP_A1))),
                1, 1, new StudyJobKey("xxx5_dr", "dr/20260101/1147650", 100L));

        assertThrows(ContractViolationException.class, () -> transaction.register(plan));
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void narrowChannelApplicabilityMatrix() {
        // 适用面：无点分即纯数字短 UID（DICOM UI 字符集）；点分/null 不进
        assertTrue(OracleRegistrationTransaction.narrowChannelApplicable(NUMERIC_STUDY_UID));
        assertFalse(OracleRegistrationTransaction.narrowChannelApplicable(LEGACY_STUDY_UID));
        assertFalse(OracleRegistrationTransaction.narrowChannelApplicable(STUDY_UID));
        assertFalse(OracleRegistrationTransaction.narrowChannelApplicable(null));
    }

    // ==================== 写侧变换（2026-09-24 写侧转化批） ====================

    @Test
    void transformInsertWritesLiteralValuesAndDualKeyLookups() {
        // 新检查插入路径：计划恒存真值（840 形/pat-A/12345/56Y），落库全部
        // 变换值——Study 936 形+C 前缀患者号、Series 933 形、影像行携带所属
        // Series 的字面 UID（GENERALIMAGE 引用 GENERALSERIES 字面 UID，
        // 按真值插入会成孤儿行）；既有行反查一次 IN 覆盖真值 ∪ 字面双键
        RegistrationPlan plan = transformPlan();
        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        ArgumentCaptor<Study> insertedStudy = ArgumentCaptor.forClass(Study.class);
        verify(repository, times(1)).insertStudy(insertedStudy.capture());
        assertEquals(TRANSFORMED_STUDY_UID, insertedStudy.getValue().getStudyInstanceUid());
        assertEquals("Cpat-A", insertedStudy.getValue().getPatientId());
        assertEquals("C12345", insertedStudy.getValue().getAccessionNumber());
        assertEquals("56", insertedStudy.getValue().getPatientAge());

        ArgumentCaptor<Series> insertedSeries = ArgumentCaptor.forClass(Series.class);
        verify(repository, times(2)).insertSeries(insertedSeries.capture());
        assertEquals(TRANSFORMED_SERIES_A, insertedSeries.getAllValues().get(0).getSeriesInstanceUid());
        assertEquals(TRANSFORMED_SERIES_B, insertedSeries.getAllValues().get(1).getSeriesInstanceUid());
        assertEquals(TRANSFORMED_STUDY_UID, insertedSeries.getAllValues().get(0).getStudyInstanceUid(),
                "补插行继承检查行字面 UID（身份两字段一致）");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Image>> batch =
                ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository, times(1)).insertImages(batch.capture());
        List<Image> insertedImages = batch.getValue();
        assertEquals(2, insertedImages.size());
        assertEquals(TRANSFORMED_SERIES_A, insertedImages.get(0).getSeriesInstanceUid(),
                "影像行按所属 Series 字面 UID 落库");
        assertEquals(TRANSFORMED_SERIES_B, insertedImages.get(1).getSeriesInstanceUid());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> seriesKeys =
                ArgumentCaptor.forClass((Class<List<String>>) (Class<?>) List.class);
        verify(repository, times(1)).findSeriesByInstanceUids(seriesKeys.capture());
        assertEquals(4, seriesKeys.getValue().size(), "真值 2 + 字面 2 双键一次往返");
    }

    @Test
    void transformReregisterViaLiteralKeysIdempotent() {
        // 变换档落库后重建同一计划（7.5 崩溃恢复同型）：真值键全 0 行，经字面
        // 键（933/936 形）全命中锚定复用——零写入幂等，不重复插检查
        Study written = studyRow();
        written.setCommonStudyId(7001);
        written.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        written.setPatientId("Cpat-A");
        when(repository.findStudiesByInstanceUid(TRANSFORMED_STUDY_UID))
                .thenReturn(Collections.singletonList(written));
        Series writtenA = seriesRow(TRANSFORMED_SERIES_A);
        writtenA.setCommonSeriesId(8001);
        writtenA.setCommonStudyId(7001);
        writtenA.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(repository.findSeriesByInstanceUid(TRANSFORMED_SERIES_A))
                .thenReturn(Collections.singletonList(writtenA));
        Series writtenB = seriesRow(TRANSFORMED_SERIES_B);
        writtenB.setCommonSeriesId(8002);
        writtenB.setCommonStudyId(7001);
        writtenB.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(repository.findSeriesByInstanceUid(TRANSFORMED_SERIES_B))
                .thenReturn(Collections.singletonList(writtenB));
        Image existingA1 = imageRow(SERIES_A, SOP_A1);
        existingA1.setCommonSeriesId(8001);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(existingA1));
        Image existingB1 = imageRow(SERIES_B, SOP_B1);
        existingB1.setCommonSeriesId(8002);
        when(repository.findImagesBySopInstanceUid(SOP_B1))
                .thenReturn(Collections.singletonList(existingB1));

        RegistrationResult result = transaction.register(transformPlan());

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImages(anyList());
        assertEquals(2, result.getConfirmedSeriesCount());
        assertEquals(2, result.getConfirmedImageCount());
    }

    @Test
    void transformNumericGuardPatientMismatchRollsBack() {
        // 患者号守卫：计划真值纯数字（窄通道形态）、真值键无行、变换键命中但
        // 患者号≠变换后期望值（疑真不同检查，变换值撞库）→ 响亮回滚不锚不错挂
        Study foreign = studyRow();
        foreign.setCommonStudyId(7001);
        foreign.setStudyInstanceUid(TRANSFORMED_NUMERIC_STUDY);
        foreign.setPatientId("Xpat-B");
        when(repository.findStudiesByInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(foreign));

        assertThrows(ContractViolationException.class,
                () -> transaction.register(transformNumericPlan()));
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void transformNumericGuardPatientMatchReusesLiteralRow() {
        // 守卫通过面：变换键命中且患者号=变换后期望（我方上一轮变换写入的行
        // 空间）→ 复用检查行，补插 Series 继承字面检查 UID、写字面 Series UID
        Study ours = studyRow();
        ours.setCommonStudyId(7001);
        ours.setStudyInstanceUid(TRANSFORMED_NUMERIC_STUDY);
        ours.setPatientId("Cpat-A");
        when(repository.findStudiesByInstanceUids(anyList()))
                .thenReturn(Collections.singletonList(ours));

        RegistrationResult result = transaction.register(transformNumericPlan());

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        ArgumentCaptor<Series> insertedSeries = ArgumentCaptor.forClass(Series.class);
        verify(repository, times(1)).insertSeries(insertedSeries.capture());
        assertEquals(TRANSFORMED_NUMERIC_STUDY, insertedSeries.getValue().getStudyInstanceUid());
        assertEquals(TRANSFORMED_SERIES_A, insertedSeries.getValue().getSeriesInstanceUid());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Image>> batch =
                ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository, times(1)).insertImages(batch.capture());
        assertEquals(TRANSFORMED_SERIES_A, batch.getValue().get(0).getSeriesInstanceUid());
    }

    @Test
    void transformDoubleWrittenExamPrefersRawStudyRow() {
        // 双写窗口（变换上线前后同一检查两空间都有行）：真值桶优先——复用
        // 变换前我方行（患者号无前缀），不误吃工具A行空间的 936 行；双键 IN
        // 一次查全两空间，裁决在事务内核
        Study rawRow = studyRow();
        rawRow.setCommonStudyId(7001);
        rawRow.setPatientId("pat-A");
        Study literalRow = studyRow();
        literalRow.setCommonStudyId(7002);
        literalRow.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        literalRow.setPatientId("Cpat-A");
        when(repository.findStudiesByInstanceUids(anyList()))
                .thenReturn(Arrays.asList(rawRow, literalRow));

        RegistrationResult result = transaction.register(transformPlan());

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        ArgumentCaptor<Series> insertedSeries = ArgumentCaptor.forClass(Series.class);
        verify(repository, times(2)).insertSeries(insertedSeries.capture());
        assertEquals(STUDY_UID, insertedSeries.getAllValues().get(0).getStudyInstanceUid(),
                "复用真值检查行：补插行继承真值检查 UID（非字面 936 形）");
        assertEquals(TRANSFORMED_SERIES_A, insertedSeries.getAllValues().get(0).getSeriesInstanceUid(),
                "Series UID 仍写字面值（查侧双键兜住后续轮次）");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> studyKeys =
                ArgumentCaptor.forClass((Class<List<String>>) (Class<?>) List.class);
        verify(repository, times(1)).findStudiesByInstanceUids(studyKeys.capture());
        assertEquals(2, studyKeys.getValue().size());
        assertTrue(studyKeys.getValue().contains(STUDY_UID));
        assertTrue(studyKeys.getValue().contains(TRANSFORMED_STUDY_UID));
    }

    @Test
    void transformRawSeriesReuseKeepsImageAttributionOnRawRow() {
        // 双键查侧原始键优先命中既有真值行（双写窗口认真值空间）：影像行归属
        // 两字段必须同源取自被复用的旧行——旧缺陷把 UID 改写成留底字面值，
        // 同一影像 ID 取自旧行、UID 却指向从未注册的字面 Series（混合归属，
        // 20260924 外审 R1）
        Study rawStudy = studyRow();
        rawStudy.setCommonStudyId(7001);
        when(repository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(rawStudy));
        Series rawExisting = seriesRow(SERIES_A);
        rawExisting.setCommonSeriesId(8001);
        rawExisting.setCommonStudyId(7001);
        when(repository.findSeriesByInstanceUid(SERIES_A))
                .thenReturn(Collections.singletonList(rawExisting));

        Study study = studyRow();
        study.setAccessionNumber("12345");
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A))),
                new ArrayList<Image>(Arrays.asList(imageRow(SERIES_A, SOP_A1))),
                1, 1, new StudyJobKey("xxx5", "xxx5/2026/09/24/c", 100L),
                xxx5Transform());

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Image>> batch =
                ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository, times(1)).insertImages(batch.capture());
        assertEquals(SERIES_A, batch.getValue().get(0).getSeriesInstanceUid(),
                "影像行 UID 同源取自被复用的真值旧行（不再改写字面值）");
        assertEquals(8001, batch.getValue().get(0).getCommonSeriesId().intValue());
    }

    @Test
    void transformLiteralCollisionFailsLoudlyBeforeAnyWrite() {
        // 两个计划真值 UID（仅第 3 段不同）变换后同落库字面值：计划期即抛——
        // 旧缺陷两行都插入、字面键后者覆盖前者，影像全数误挂最后注册的
        // Series 且注册返回完整（20260924 外审 R2）
        Series otherRoot = seriesRow("1.2.826.113619.2.55.3.100.1");
        Study study = studyRow();
        study.setAccessionNumber("12345");
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A), otherRoot)),
                new ArrayList<Image>(Arrays.asList(imageRow(SERIES_A, SOP_A1))),
                2, 1, new StudyJobKey("xxx5", "xxx5/2026/09/24/b", 100L),
                xxx5Transform());

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(plan));
        assertTrue(e.getMessage().contains("碰撞"), e.getMessage());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImages(anyList());
    }

    // ==================== 变换孪生合并计划（2026-09-30 外审修复批） ====================

    @Test
    void twinMergedPlanWithOnlyLiteralEntityAnchorsLiteralSpace() {
        // 孪生合并后 Oracle 仅字面空间有实体（旧链已注册字面行）＝锚定字面
        // Study 复用字面 Series，影像归属同源挂字面行——不造第二个 360 系列
        //（外审 C29-2 边界2：只有字面系列→复用字面归属）
        Study literalStudy = studyRow();
        literalStudy.setCommonStudyId(7002);
        literalStudy.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(repository.findStudiesByInstanceUid(TRANSFORMED_STUDY_UID))
                .thenReturn(Collections.singletonList(literalStudy));
        Series literalExisting = seriesRow(TRANSFORMED_SERIES_A);
        literalExisting.setCommonSeriesId(8002);
        literalExisting.setCommonStudyId(7002);
        literalExisting.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(repository.findSeriesByInstanceUid(TRANSFORMED_SERIES_A))
                .thenReturn(Collections.singletonList(literalExisting));

        RegistrationResult result = transaction.register(
                twinMergedPlan(imageRow(SERIES_A, SOP_A1)));

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Image>> batch =
                ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository, times(1)).insertImages(batch.capture());
        assertEquals(TRANSFORMED_SERIES_A, batch.getValue().get(0).getSeriesInstanceUid(),
                "影像挂字面实体（归属两字段同源取自复用的旧链字面行）");
        assertEquals(8002, batch.getValue().get(0).getCommonSeriesId().intValue());
    }

    @Test
    void twinMergedPlanWithOnlyRawEntityKeepsRawAttribution() {
        // C29-2 反例（外审 2026-09-29-2216）：孪生合并后计划键=真值 T，真值侧
        // 既有实体照旧可达——原始键优先复用，T 桶/L 桶影像归属同源挂真值行，
        // 不因孪生合并丢真值空间历史（transformRawSeriesReuseKeepsImage
        // AttributionOnRawRow 同款契约＋孪生键面）
        Study rawStudy = studyRow();
        rawStudy.setCommonStudyId(7001);
        when(repository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(rawStudy));
        Series rawExisting = seriesRow(SERIES_A);
        rawExisting.setCommonSeriesId(8001);
        rawExisting.setCommonStudyId(7001);
        when(repository.findSeriesByInstanceUid(SERIES_A))
                .thenReturn(Collections.singletonList(rawExisting));

        String sopLiteral = "1.2.840.113619.2.55.3.100.1.9"; // L 桶影像行 SOP
        RegistrationResult result = transaction.register(twinMergedPlan(
                imageRow(SERIES_A, SOP_A1), imageRow(SERIES_A, sopLiteral)));

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Image>> batch =
                ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository, times(1)).insertImages(batch.capture());
        assertEquals(2, batch.getValue().size());
        for (Image inserted : batch.getValue()) {
            assertEquals(SERIES_A, inserted.getSeriesInstanceUid(),
                    "L 桶影像重挂计划真值键后归属同源挂真值旧行");
            assertEquals(8001, inserted.getCommonSeriesId().intValue());
        }
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> seriesKeys =
                ArgumentCaptor.forClass((Class<List<String>>) (Class<?>) List.class);
        verify(repository, times(1)).findSeriesByInstanceUids(seriesKeys.capture());
        assertTrue(seriesKeys.getValue().contains(SERIES_A),
                "真值键在查键集内（孪生合并不得把 T 从查询面删除——C29-2 直接缺陷面）");
        assertTrue(seriesKeys.getValue().contains(TRANSFORMED_SERIES_A));
    }

    @Test
    void twinMergedPlanWithBothOracleEntitiesFailsExplicitConflict() {
        // 外审 C29-2 边界2：真值/字面两侧各有实体（各是已注册资产）——显式
        // 冲突转人工，不预设选边掩盖另一侧数据；先于任何写入
        Series rawExisting = seriesRow(SERIES_A);
        rawExisting.setCommonSeriesId(8001);
        rawExisting.setCommonStudyId(7001);
        when(repository.findSeriesByInstanceUid(SERIES_A))
                .thenReturn(Collections.singletonList(rawExisting));
        Series literalExisting = seriesRow(TRANSFORMED_SERIES_A);
        literalExisting.setCommonSeriesId(8002);
        literalExisting.setCommonStudyId(7002);
        literalExisting.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(repository.findSeriesByInstanceUid(TRANSFORMED_SERIES_A))
                .thenReturn(Collections.singletonList(literalExisting));

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(twinMergedPlan(imageRow(SERIES_A, SOP_A1))));
        assertTrue(e.getMessage().contains("双实体冲突"), e.getMessage());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImages(anyList());
    }

    // ==================== 同检查字面并桶计划（2026-10-09 collision-4 修复批 R2） ====================

    /** 并桶第二源真值键（仅第 3 段与 SERIES_A 不同，同落 TRANSFORMED_SERIES_A） */
    private static final String SERIES_A_276 = "1.2.276.113619.2.55.3.100.1";

    /** 并桶计划（工厂 mergeSameExamLiteralCollisions 后的形态）：计划键=字面
     *  TRANSFORMED_SERIES_A、源真值键集经 mergedSourceUidsByLiteralUid 传递、
     *  影像行挂计划字面键 */
    private RegistrationPlan mergedBucketPlan(Image... images) {
        Study study = studyRow();
        study.setAccessionNumber("12345");
        return new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(TRANSFORMED_SERIES_A))),
                new ArrayList<Image>(Arrays.asList(images)),
                1, images.length,
                new StudyJobKey("xxx5", "xxx5/2026/10/09/a", 100L), xxx5Transform(),
                Collections.<String, String>emptyMap(),
                Collections.singletonMap(TRANSFORMED_SERIES_A,
                        Arrays.asList(SERIES_A, SERIES_A_276)),
                Collections.<String>emptySet());
    }

    @Test
    void mergedBucketPlanAdoptsTruthSpaceEntityWithoutSecondSeriesRow() {
        // R2 承接面：工厂并桶把计划键收敛为字面后，源真值空间的既有实体经
        // 计划键不可达——事务把源键并入查键集，恰一侧有实体＝承接复用：
        // 锚定/ensure/影像归属全部同源挂该实体，不补插第二个系列行、既有
        // 真值行不成孤儿（修复前 ensureSeries 盲插字面行、真值行留孤儿且
        // 验证持续假失败不自愈）
        Study rawStudy = studyRow();
        rawStudy.setCommonStudyId(7001);
        when(repository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(rawStudy));
        Series rawExisting = seriesRow(SERIES_A);
        rawExisting.setCommonSeriesId(8001);
        rawExisting.setCommonStudyId(7001);
        when(repository.findSeriesByInstanceUid(SERIES_A))
                .thenReturn(Collections.singletonList(rawExisting));

        RegistrationResult result = transaction.register(
                mergedBucketPlan(imageRow(TRANSFORMED_SERIES_A, SOP_A1)));

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Image>> batch =
                ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository, times(1)).insertImages(batch.capture());
        assertEquals(SERIES_A, batch.getValue().get(0).getSeriesInstanceUid(),
                "影像归属同源挂承接的真值实体（UID=旧行真值，不改写并桶字面）");
        assertEquals(8001, batch.getValue().get(0).getCommonSeriesId().intValue());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> seriesKeys =
                ArgumentCaptor.forClass((Class<List<String>>) (Class<?>) List.class);
        verify(repository, times(1)).findSeriesByInstanceUids(seriesKeys.capture());
        assertTrue(seriesKeys.getValue().contains(SERIES_A),
                "源真值键并入查键集（R2 缺陷面：不并入则真值实体经计划键不可达）");
        assertTrue(seriesKeys.getValue().contains(TRANSFORMED_SERIES_A));
    }

    @Test
    void mergedBucketPlanWithLiteralAndSourceEntitiesFailsExplicitConflict() {
        // R2 ≥2 形态：字面/源真值两侧均有既有系列行（各是已注册资产）——
        // 任何承接都会掩盖另一侧，显式冲突转人工（与孪生双实体同一裁定），
        // 先于任何写入
        Series rawExisting = seriesRow(SERIES_A);
        rawExisting.setCommonSeriesId(8001);
        rawExisting.setCommonStudyId(7001);
        when(repository.findSeriesByInstanceUid(SERIES_A))
                .thenReturn(Collections.singletonList(rawExisting));
        Series literalExisting = seriesRow(TRANSFORMED_SERIES_A);
        literalExisting.setCommonSeriesId(8002);
        literalExisting.setCommonStudyId(7002);
        literalExisting.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(repository.findSeriesByInstanceUid(TRANSFORMED_SERIES_A))
                .thenReturn(Collections.singletonList(literalExisting));

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(
                        mergedBucketPlan(imageRow(TRANSFORMED_SERIES_A, SOP_A1))));
        assertTrue(e.getMessage().contains("并桶多实体冲突"), e.getMessage());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImages(anyList());
    }

    // ==================== SOP 级实体认领（2026-10 keep-old dcm 扩展批，v3.62） ====================

    private static final String SOP_A2 = "1.2.840.113619.2.55.3.100.1.2";

    /** 认领形态桩：计划真值 SERIES_A 双键皆空，Oracle 实体挂邻号段合成键
     *  LEGACY_SERIES（R3 键错位主形态），给定 SOP 集归属实体 8001、锚定
     *  936 形检查行在库（与计划设备真值形态等价） */
    private void stubClaimableEntity(String... sops) {
        Series entity = seriesRow(LEGACY_SERIES);
        entity.setCommonSeriesId(8001);
        entity.setCommonStudyId(1424488);
        entity.setStudyInstanceUid(LEGACY_STUDY_UID);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(entity));
        Study legacyStudy = studyRow();
        legacyStudy.setCommonStudyId(1424488);
        legacyStudy.setStudyInstanceUid(LEGACY_STUDY_UID);
        legacyStudy.setHospitalId(0);
        when(repository.findStudiesByInstanceUid(LEGACY_STUDY_UID))
                .thenReturn(Collections.singletonList(legacyStudy));
        for (String sop : sops) {
            Image existing = imageRow(LEGACY_SERIES, sop);
            existing.setCommonSeriesId(8001);
            when(repository.findImagesBySopInstanceUid(sop))
                    .thenReturn(Collections.singletonList(existing));
        }
    }

    /** 认领形态计划：study=设备真值（与锚行 936 形仅第 3 段不同）、真值系列
     *  SERIES_A 双键皆空待认领，影像 SOP 集可含缺行（部分缺系列形态） */
    private RegistrationPlan claimPlan(String... sops) {
        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        study.setHospitalId(0);
        List<Image> images = new ArrayList<Image>();
        for (String sop : sops) {
            images.add(imageRow(SERIES_A, sop));
        }
        return new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A))),
                images, 1, sops.length,
                new StudyJobKey("xxx5", "xxx5/2026/10/08/a", 100L), xxx5Transform());
    }

    @Test
    void claimedEntityAnchorsAndMissingImagesInsertUnderClaimedOwner() {
        // R3 键错位主形态：{真值,字面} 双键皆空——计划影像 SOP 集认领邻号段
        // 实体注入 existingSeriesByUid，锚定/ensure 门禁零改动复用（形态等价
        // 认 936 形锚行）；已注册影像幂等确认，缺的（部分缺系列）补插进认领
        // 实体名下——SOP 两侧不变换保证挂对系列，不造第二个 360 系列
        stubClaimableEntity(SOP_A1);

        RegistrationResult result = transaction.register(claimPlan(SOP_A1, SOP_A2));

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Image>> batch =
                ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository, times(1)).insertImages(batch.capture());
        assertEquals(1, batch.getValue().size(), "缺的影像补插，已有幂等确认");
        assertEquals(LEGACY_SERIES, batch.getValue().get(0).getSeriesInstanceUid(),
                "补插行挂认领实体（归属两字段同源）");
        assertEquals(Integer.valueOf(8001), batch.getValue().get(0).getCommonSeriesId());
        assertEquals(2, result.getConfirmedImageCount());

        // 7.5 崩溃恢复同型：重建同一计划再注册（补插行已可见）零写入幂等
        Image inserted = batch.getValue().get(0);
        when(repository.findImagesBySopInstanceUid(SOP_A2))
                .thenReturn(Collections.singletonList(inserted));
        RegistrationResult retry = transaction.register(claimPlan(SOP_A1, SOP_A2));
        assertTrue(retry.isComplete());
        verify(repository, times(1)).insertImages(anyList());
    }

    @Test
    void claimSopSplitAcrossEntitiesFailsLoud() {
        // 同系列 SOP 分属多个 Series 实体＝真分歧不选边，响亮转人工且先于写入
        Image first = imageRow(LEGACY_SERIES, SOP_A1);
        first.setCommonSeriesId(8001);
        Image second = imageRow("1.20260820172139.933.9999", SOP_A2);
        second.setCommonSeriesId(8002);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(first));
        when(repository.findImagesBySopInstanceUid(SOP_A2))
                .thenReturn(Collections.singletonList(second));

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(claimPlan(SOP_A1, SOP_A2)));
        assertTrue(e.getMessage().contains("认领跨实体"), e.getMessage());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertImages(anyList());
    }

    @Test
    void claimEntityReusedAcrossPlanSeriesFailsLoud() {
        // 两个计划键的 SOP 集同落一个 Series 实体（老链段替换非单射混合桶，
        // collision-185 同源形态）＝两真值静默并一实体的守卫面，响亮转人工
        stubClaimableEntity(SOP_A1, SOP_B1);

        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        study.setHospitalId(0);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A), seriesRow(SERIES_B))),
                new ArrayList<Image>(Arrays.asList(
                        imageRow(SERIES_A, SOP_A1), imageRow(SERIES_B, SOP_B1))),
                2, 2, new StudyJobKey("xxx5", "xxx5/2026/10/08/b", 100L), xxx5Transform());

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(plan));
        assertTrue(e.getMessage().contains("认领实体复用跨计划系列"), e.getMessage());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertImages(anyList());
    }

    @Test
    void claimImageRowWithoutSeriesRowFailsLoud() {
        // 影像行存在而系列行缺失（孤儿影像数据异常）：响亮转人工不盲插
        Image existing = imageRow(LEGACY_SERIES, SOP_A1);
        existing.setCommonSeriesId(8001);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(existing));
        // findSeriesByInstanceUid(LEGACY_SERIES) 缺省桩=空 → 认领系列行缺失

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(claimPlan(SOP_A1)));
        assertTrue(e.getMessage().contains("认领影像行存在而系列行缺失"), e.getMessage());
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void claimNonUniqueSeriesRowsFailsLoud() {
        // 同实体多行（防御面）：commonSeriesId 重复行不唯一＝不确定归属，
        // 不选边不盲插
        Image existing = imageRow(LEGACY_SERIES, SOP_A1);
        existing.setCommonSeriesId(8001);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(existing));
        Series first = seriesRow(LEGACY_SERIES);
        first.setCommonSeriesId(8001);
        first.setCommonStudyId(1424488);
        first.setStudyInstanceUid(LEGACY_STUDY_UID);
        Series dup = seriesRow("1.20260820172139.933.3316");
        dup.setCommonSeriesId(8001);
        dup.setCommonStudyId(1424488);
        dup.setStudyInstanceUid(LEGACY_STUDY_UID);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Arrays.asList(first, dup));

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(claimPlan(SOP_A1)));
        assertTrue(e.getMessage().contains("认领系列行不唯一"), e.getMessage());
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void keyReachableSeriesSkipsClaimAndAddsNoRoundTrip() {
        // fallback-only＋零额外往返：字面键可解析（承接语义不变）不触发认领
        // ——findSeriesByInstanceUids 全程仅双键批查一次；影像挂字面实体
        Study literalStudy = studyRow();
        literalStudy.setCommonStudyId(7002);
        literalStudy.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(repository.findStudiesByInstanceUid(TRANSFORMED_STUDY_UID))
                .thenReturn(Collections.singletonList(literalStudy));
        Series literalExisting = seriesRow(TRANSFORMED_SERIES_A);
        literalExisting.setCommonSeriesId(8002);
        literalExisting.setCommonStudyId(7002);
        literalExisting.setStudyInstanceUid(TRANSFORMED_STUDY_UID);
        when(repository.findSeriesByInstanceUid(TRANSFORMED_SERIES_A))
                .thenReturn(Collections.singletonList(literalExisting));
        Image existing = imageRow(TRANSFORMED_SERIES_A, SOP_A1);
        existing.setCommonSeriesId(8002);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(existing));

        Study study = studyRow();
        study.setAccessionNumber("12345");
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A))),
                new ArrayList<Image>(Arrays.asList(imageRow(SERIES_A, SOP_A1))),
                1, 1, new StudyJobKey("xxx5", "xxx5/2026/10/08/c", 100L), xxx5Transform());

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        // 认领对键可达系列零额外往返：findSeriesByInstanceUids 全程仅双键批查一次
        verify(repository, times(1)).findSeriesByInstanceUids(anyList());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImages(anyList());
        assertEquals(1, result.getConfirmedImageCount(), "影像幂等确认挂字面实体（不认领）");
    }

    @Test
    void claimNeverFiresWithoutTransform() {
        // 未配变换院无字面键可推导：认领恒无操作——SOP 撞既有影像行邻号差
        // 照旧响亮回滚（image 862 回烧族原语义不动，交裁决轨）
        Image existing = imageRow(LEGACY_SERIES, SOP_A1);
        existing.setCommonSeriesId(7777);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(existing));

        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        study.setHospitalId(0);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A))),
                new ArrayList<Image>(Arrays.asList(imageRow(SERIES_A, SOP_A1))),
                1, 1, new StudyJobKey("xxx2", "/incoming/pacs/st-a", 100L));

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(plan));
        assertTrue(e.getMessage().contains("不属于预期 Series"), e.getMessage());
        verify(repository, never()).insertImages(anyList());
    }

    // ==================== v3.70 modeB 影像证据认领（2026-10-12） ====================

    /** modeB 形态 Study：与计划设备真值形态不等价（尾段也不同）＝源头 UID
     *  不一致形态（设备/医院侧：ct-GE 邻近时间戳/纯数字双标识/日期形根），
     *  非同一检查两套编号 */
    private static final String FOREIGN_STUDY_UID = "1.20260820172138.936.9999";

    /** modeB 认领形态桩：实体挂邻号段合成键 LEGACY_SERIES、归属形态不等价
     *  Study（id 自定，错开插入序列计数器防同号），给定 SOP 集全挂该实体 */
    private void stubForeignStudyEntity(int studyId, int seriesId, String... sops) {
        Series entity = seriesRow(LEGACY_SERIES);
        entity.setCommonSeriesId(seriesId);
        entity.setCommonStudyId(studyId);
        entity.setStudyInstanceUid(FOREIGN_STUDY_UID);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES))
                .thenReturn(Collections.singletonList(entity));
        Study foreignStudy = studyRow();
        foreignStudy.setCommonStudyId(studyId);
        foreignStudy.setStudyInstanceUid(FOREIGN_STUDY_UID);
        foreignStudy.setHospitalId(0);
        when(repository.findStudiesByInstanceUid(FOREIGN_STUDY_UID))
                .thenReturn(Collections.singletonList(foreignStudy));
        for (String sop : sops) {
            Image existing = imageRow(LEGACY_SERIES, sop);
            existing.setCommonSeriesId(seriesId);
            when(repository.findImagesBySopInstanceUid(sop))
                    .thenReturn(Collections.singletonList(existing));
        }
    }

    @Test
    void anchorNonEquivalentStudyToleratedByFullImageEvidence() {
        // v3.70 第三通道正测：命中系列实体挂源头不一致形态 Study（形态不等价
        // 且非窄通道），计划影像 SOP 全集恰一行全挂该实体＝实体持有的就是本
        // 检查这批文件——容忍锚定零写入（modeB 44 主形态），只认既有行不搬影像
        stubForeignStudyEntity(8888, 8001, SOP_A1, SOP_A2);

        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        study.setHospitalId(0);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(LEGACY_SERIES))),
                new ArrayList<Image>(Arrays.asList(
                        imageRow(LEGACY_SERIES, SOP_A1), imageRow(LEGACY_SERIES, SOP_A2))),
                1, 2, new StudyJobKey("xxx5_ct", "ct/20260901/a", 100L));

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImages(anyList());
        assertEquals(2, result.getConfirmedImageCount());
    }

    @Test
    void anchorNonEquivalentStudyPartialImageEvidenceStillRejects() {
        // 部分证据（SOP_A1 在实体、SOP_A2 缺行）＝证据不全不认领：照旧响亮
        // 回滚（modeB 复活后证据不全残余回 QUAR→W4 兜底的边界钉），绝不
        // 放大信任
        stubForeignStudyEntity(8888, 8001, SOP_A1);

        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        study.setHospitalId(0);
        RegistrationPlan plan = new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(LEGACY_SERIES))),
                new ArrayList<Image>(Arrays.asList(
                        imageRow(LEGACY_SERIES, SOP_A1), imageRow(LEGACY_SERIES, SOP_A2))),
                1, 2, new StudyJobKey("xxx5_ct", "ct/20260901/a", 100L));

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(plan));
        assertTrue(e.getMessage().contains("形态不等价"), e.getMessage());
        verify(repository, never()).insertStudy(any(Study.class));
    }

    @Test
    void claimGateToleratesForeignStudyEntityOnFullImageEvidence() {
        // 认领门禁第三通道（v3.70）：候选实体挂真他检查形态 Study，但该系列
        // 计划影像 SOP 全集恰一行全挂该实体＝影像全集认领——注入认领＋锚定
        // 容忍，零写入 COMPLETE（修复前该形态被认领门禁拦下落回插入，影像
        // 撞 claimed-elsewhere 拆两半）
        stubForeignStudyEntity(8888, 8001, SOP_A1, SOP_A2);

        RegistrationResult result = transaction.register(claimPlan(SOP_A1, SOP_A2));

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImages(anyList());
        assertEquals(2, result.getConfirmedImageCount());
    }

    @Test
    void claimDeclinesForeignEntityOnPartialEvidenceFallsBackWithClaimedElsewhere() {
        // 认领门禁证据不全（SOP_A2 无行）＝不注入落回插入：新检查/新系列/
        // 缺行补插；既有影像挂真他检查＝claimed-elsewhere 计确认跳过并留痕
        //（v3.67 语义与 v3.70 门禁的接力面）
        stubForeignStudyEntity(6901, 6801, SOP_A1);

        RegistrationResult result = transaction.register(claimPlan(SOP_A1, SOP_A2));

        assertTrue(result.isComplete());
        verify(repository, times(1)).insertStudy(any(Study.class));
        verify(repository, times(1)).insertSeries(any(Series.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Image>> batch =
                ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository, times(1)).insertImages(batch.capture());
        assertEquals(1, batch.getValue().size(), "只补缺行，认领退回后既有影像不重插");
        assertEquals(SOP_A2, batch.getValue().get(0).getSopInstanceUid());
        assertTrue(result.getClaimedSopInstanceUids().contains(SOP_A1),
                "既有影像按 claimed-elsewhere 计确认留痕");
        assertEquals(2, result.getConfirmedImageCount());
    }

    // ==================== v3.72 认领升级前置（2026-10-12 外审 R1/R2 修复） ====================

    private static final String SOP_B2 = "1.2.840.113619.2.55.3.100.2.2";

    // ==================== v3.73 认领统筹裁决（2026-10-12 外审 R1/R1 残留修复） ====================

    /** 第二异检查 Study（与 Y/计划均不等价：尾段不同） */
    private static final String FOREIGN_STUDY_UID_2 = "1.20260820172138.936.8888";
    /** Z 实体挂的邻号段合成键（与 LEGACY_SERIES 区分） */
    private static final String LEGACY_SERIES_2 = "1.20260820172139.933.4444";
    /** B 的本检查实体挂的邻号段合成键（归属计划 Study X＝形态等价档） */
    private static final String NEIGHBOR_B = "1.20260820172139.933.3318";
    /** 全新系列 C（无任何既有行＝新影像归属的裁决对象） */
    private static final String SERIES_C = "1.2.840.113619.2.55.3.100.3";
    private static final String SOP_C1 = "1.2.840.113619.2.55.3.100.3.1";

    /** 场景 A 桩：A 全集挂 Y 实体（6901）、B 全集挂 Z 实体（6902，第二异
     *  检查）、C 全新——计划在库内无任何参照锚 */
    private void stubAmbiguousForeignOracle() {
        stubForeignStudyEntity(6901, 6801, SOP_A1);
        Series zEntity = seriesRow(LEGACY_SERIES_2);
        zEntity.setCommonSeriesId(6802);
        zEntity.setCommonStudyId(6902);
        zEntity.setStudyInstanceUid(FOREIGN_STUDY_UID_2);
        when(repository.findSeriesByInstanceUid(LEGACY_SERIES_2))
                .thenReturn(Collections.singletonList(zEntity));
        Study zStudy = studyRow();
        zStudy.setCommonStudyId(6902);
        zStudy.setStudyInstanceUid(FOREIGN_STUDY_UID_2);
        zStudy.setHospitalId(0);
        when(repository.findStudiesByInstanceUid(FOREIGN_STUDY_UID_2))
                .thenReturn(Collections.singletonList(zStudy));
        Image b1 = imageRow(LEGACY_SERIES_2, SOP_B1);
        b1.setCommonSeriesId(6802);
        when(repository.findImagesBySopInstanceUid(SOP_B1))
                .thenReturn(Collections.singletonList(b1));
    }

    /** 场景 A 计划：series=[A, B, C]（aFirst 时）或倒序，影像集 A1＋B1＋C1
     *  （C 无行待插） */
    private RegistrationPlan ambiguousClaimPlan(boolean aFirst) {
        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        study.setHospitalId(0);
        List<Series> series = new ArrayList<Series>(Arrays.asList(
                seriesRow(SERIES_A), seriesRow(SERIES_B), seriesRow(SERIES_C)));
        if (!aFirst) {
            Collections.reverse(series);
        }
        return new RegistrationPlan(study, series,
                new ArrayList<Image>(Arrays.asList(
                        imageRow(SERIES_A, SOP_A1), imageRow(SERIES_B, SOP_B1),
                        imageRow(SERIES_C, SOP_C1))),
                3, 3, new StudyJobKey("xxx5", "xxx5/2026/10/12/b", 100L), xxx5Transform());
    }

    @Test
    void claimAmbiguousForeignCandidatesSplitFailsLoudBeforeAnyWrite() {
        // v3.73 R1 场景 A（正序）：A、B 各自全集挂不同异检查实体（Y/Z 互不
        // 等价、与计划也不等价）、C 全新无既有行——本检查在库内无任何参照
        // 锚，候选分裂＝资产散在两个检查名下，新系列 C 的归属无从裁断：
        // 不得靠首候选选边（修复前首候选注入、C 新影像随计划序挂 Y/Z），
        // 响亮转人工且零写入（父版本锚定环「跨多个检查」同款拒绝语义）
        stubAmbiguousForeignOracle();

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(ambiguousClaimPlan(true)));
        assertTrue(e.getMessage().contains("认领候选跨多个检查"), e.getMessage());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImages(anyList());
    }

    @Test
    void claimAmbiguousForeignCandidatesReverseOrderAlsoFailsLoud() {
        // 同一计划 series 序倒排 [C, B, A]：两遍式裁决先收齐候选再统筹，
        // 分裂结论不依赖计划序（修复前倒序复现「新影像挂 Z」选边写入）
        stubAmbiguousForeignOracle();

        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> transaction.register(ambiguousClaimPlan(false)));
        assertTrue(e.getMessage().contains("认领候选跨多个检查"), e.getMessage());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, never()).insertSeries(any(Series.class));
        verify(repository, never()).insertImages(anyList());
    }

    /** 场景 B 桩：A 全集挂异检查 Y 实体、B 的本检查实体（归属计划 Study X，
     *  形态等价档）键不可达须经 SOP 发现、B2 待补插 */
    private void stubForeignAndEquivalentOracle() {
        stubForeignStudyEntity(6901, 6801, SOP_A1);
        Series xEntity = seriesRow(NEIGHBOR_B);
        xEntity.setCommonSeriesId(8102);
        xEntity.setCommonStudyId(7001);
        xEntity.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(repository.findSeriesByInstanceUid(NEIGHBOR_B))
                .thenReturn(Collections.singletonList(xEntity));
        Study jobStudy = studyRow();
        jobStudy.setCommonStudyId(7001);
        jobStudy.setStudyInstanceUid(DEVICE_STUDY_UID);
        jobStudy.setHospitalId(0);
        when(repository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.singletonList(jobStudy));
        Image b1 = imageRow(NEIGHBOR_B, SOP_B1);
        b1.setCommonSeriesId(8102);
        when(repository.findImagesBySopInstanceUid(SOP_B1))
                .thenReturn(Collections.singletonList(b1));
    }

    @Test
    void claimEquivalentCandidateDiscoveredLaterStillAllowsClaimFallback() {
        // v3.73 R1 残留：B 是真本检查系列（归属计划 Study X、形态等价）但键
        // 不可达须经 SOP 发现——异检查 Y 候选在前时 v3.72 首候选先注入、X
        // 候选走形态等价分支不受门禁约束，锚定环最终撞「跨多个检查」整批
        // QUAR（仅 X 在前的序修复过）。两遍式：X 候选无论发现序都进参照锚
        // 集，Y 候选统筹退回 claimed-elsewhere——锚定 X、B 幂等＋B2 补插、
        // A1 记认领留痕，注册完成
        stubForeignAndEquivalentOracle();

        RegistrationResult result = transaction.register(mixedClaimPlan(true));

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, times(1)).insertSeries(any(Series.class));
        verify(repository, times(1)).insertImages(anyList());
        assertTrue(result.getClaimedSopInstanceUids().contains(SOP_A1),
                "Y 实体既有影像按 claimed-elsewhere 计确认留痕");
        assertEquals(3, result.getConfirmedImageCount());
    }

    @Test
    void claimEquivalentCandidateDiscoveredFirstControlSameOutcome() {
        // 同一形态 X 候选在前（v3.72 已修复序）＝对照组：两种计划序同判，
        // 结论不再依赖 sync_series 排序
        stubForeignAndEquivalentOracle();

        RegistrationResult result = transaction.register(mixedClaimPlan(false));

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, times(1)).insertSeries(any(Series.class));
        verify(repository, times(1)).insertImages(anyList());
        assertTrue(result.getClaimedSopInstanceUids().contains(SOP_A1));
        assertEquals(3, result.getConfirmedImageCount());
    }

    /** 混合计划共用桩：A 全集挂异检查实体（认领候选）、B 是本检查既有系列
     *  （锚点=计划 Study，B1 在库 B2 待补插）、计划 Study 行在场 */
    private void stubMixedOwnAndForeignOracle() {
        stubForeignStudyEntity(6901, 6801, SOP_A1);
        Series ownB = seriesRow(SERIES_B);
        ownB.setCommonStudyId(7001);
        ownB.setCommonSeriesId(8002);
        ownB.setStudyInstanceUid(DEVICE_STUDY_UID);
        when(repository.findSeriesByInstanceUid(SERIES_B))
                .thenReturn(Collections.singletonList(ownB));
        Study jobStudy = studyRow();
        jobStudy.setCommonStudyId(7001);
        jobStudy.setStudyInstanceUid(DEVICE_STUDY_UID);
        jobStudy.setHospitalId(0);
        when(repository.findStudiesByInstanceUid(DEVICE_STUDY_UID))
                .thenReturn(Collections.singletonList(jobStudy));
        Image ownB1 = imageRow(SERIES_B, SOP_B1);
        ownB1.setCommonSeriesId(8002);
        when(repository.findImagesBySopInstanceUid(SOP_B1))
                .thenReturn(Collections.singletonList(ownB1));
    }

    /** 混合计划：series=[A, B]（foreignFirst 时）或 [B, A]，影像集固定
     *  A1＋B1＋B2（B2 无行待补插） */
    private RegistrationPlan mixedClaimPlan(boolean foreignFirst) {
        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        study.setHospitalId(0);
        List<Series> series = new ArrayList<Series>(
                Arrays.asList(seriesRow(SERIES_A), seriesRow(SERIES_B)));
        if (!foreignFirst) {
            Collections.reverse(series);
        }
        return new RegistrationPlan(study, series,
                new ArrayList<Image>(Arrays.asList(
                        imageRow(SERIES_A, SOP_A1),
                        imageRow(SERIES_B, SOP_B1), imageRow(SERIES_B, SOP_B2))),
                2, 3, new StudyJobKey("xxx5", "xxx5/2026/10/12/a", 100L), xxx5Transform());
    }

    @Test
    void claimGateMixedPlanDeclinesInjectionAndKeepsClaimFallback() {
        // v3.72 R1 症状1：A 的影像全集证据只证明实体持有 A 系列影像，不证明
        // 它能承载整个计划——计划另有本检查既有系列 B（锚点=计划 Study）时
        // 注入候选会让锚定环自己撞「跨多个检查」整批回滚 QUAR（修复前正序
        // 复现）。升级前置拦下：保持父版本 claimed-elsewhere 回退（A 记认领
        // 留痕、B 锚定计划 Study 照常补插缺行）
        stubMixedOwnAndForeignOracle();

        RegistrationResult result = transaction.register(mixedClaimPlan(true));

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, times(1)).insertSeries(any(Series.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Image>> batch =
                ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository, times(1)).insertImages(batch.capture());
        assertEquals(1, batch.getValue().size(), "只补 B 缺行，A 走认领不重插");
        assertEquals(SOP_B2, batch.getValue().get(0).getSopInstanceUid());
        assertTrue(result.getClaimedSopInstanceUids().contains(SOP_A1),
                "A 既有影像按 claimed-elsewhere 计确认留痕");
        assertEquals(3, result.getConfirmedImageCount());
    }

    @Test
    void claimGateMixedPlanReverseOrderAlsoKeepsClaimFallback() {
        // 同一混合计划 series 序倒排 [B, A]：键解析桶装载先于认领环，门禁
        // 在注入前看到全部既有锚——结论不依赖计划序（修复前倒序同样复现
        // 「跨多个检查」回滚）
        stubMixedOwnAndForeignOracle();

        RegistrationResult result = transaction.register(mixedClaimPlan(false));

        assertTrue(result.isComplete());
        verify(repository, never()).insertStudy(any(Study.class));
        verify(repository, times(1)).insertSeries(any(Series.class));
        verify(repository, times(1)).insertImages(anyList());
        assertTrue(result.getClaimedSopInstanceUids().contains(SOP_A1));
        assertEquals(3, result.getConfirmedImageCount());
    }

    @Test
    void claimGateForeignOtherPathDeclinesInjectionAndKeepsClaimFallback() {
        // v3.72 R1 症状2：全集证据成立但 Oracle 保留资产路径与本检查期望
        // 分叉（xxx2/legacy/retained vs xxx2/2024/06/01）——强制升级后
        // ensureImages 幂等路径守卫必撞「路径契约不一致」整批 QUAR。升级
        // 前置拦下：保持 claimed-elsewhere 回退（保留他检查资产＋记认领，
        // 不要求同路径＝父版本行为），新检查/新系列照常全新插入
        stubForeignStudyEntity(6901, 6801, SOP_A1);
        Image retained = imageRow(LEGACY_SERIES, SOP_A1);
        retained.setCommonSeriesId(6801);
        retained.setDocumentPath("xxx2/legacy/retained");
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(retained));

        RegistrationResult result = transaction.register(claimPlan(SOP_A1));

        assertTrue(result.isComplete());
        verify(repository, times(1)).insertStudy(any(Study.class));
        verify(repository, times(1)).insertSeries(any(Series.class));
        verify(repository, never()).insertImages(anyList());
        assertTrue(result.getClaimedSopInstanceUids().contains(SOP_A1),
                "保留资产按 claimed-elsewhere 计确认留痕");
        assertEquals(1, result.getConfirmedImageCount());
    }

    // ==================== Image 冲突 ====================

    @Test
    void imageUnderWrongSeriesRollsBack() {
        Image existing = imageRow(SERIES_A, SOP_A1);
        existing.setCommonSeriesId(7777);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(existing));
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
    }

    @Test
    void imagePathMismatchRollsBack() {
        Image existing = imageRow(SERIES_A, SOP_A1);
        existing.setCommonSeriesId(8001);
        existing.setDocumentName("other.dcm");
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Collections.singletonList(existing));
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
    }

    @Test
    void multipleImageRowsRollBack() {
        Image first = imageRow(SERIES_A, SOP_A1);
        Image second = imageRow(SERIES_A, SOP_A1);
        when(repository.findImagesBySopInstanceUid(SOP_A1))
                .thenReturn(Arrays.asList(first, second));
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
    }

    @Test
    void imageNotInAnyPlannedSeriesRollsBack() {
        RegistrationPlan plan = plan();
        plan.getImages().get(0).setSeriesInstanceUid("1.999.unknown");
        assertThrows(ContractViolationException.class, () -> transaction.register(plan));
    }

    @Test
    void imageInsertNotOneRowRollsBack() {
        when(repository.insertImage(any(Image.class))).thenReturn(0);
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
    }

    // ==================== L2 批量化（2026-09-23 注册提速批） ====================

    @Test
    void batchLookupsAreSingleRoundTripPerPlan() {
        // Series/SOP 反查各一次 IN 单往返（去重后整计划一次），判据面零变化——
        // 500 图检查往返 1533→~12 的两条主车道
        transaction.register(plan());

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> seriesUids =
                org.mockito.ArgumentCaptor.forClass((Class<List<String>>) (Class<?>) List.class);
        verify(repository, times(1)).findSeriesByInstanceUids(seriesUids.capture());
        assertEquals(2, seriesUids.getValue().size(), "计划 Series UID 去重后一次批查");

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> sops =
                org.mockito.ArgumentCaptor.forClass((Class<List<String>>) (Class<?>) List.class);
        verify(repository, times(1)).findImagesBySopInstanceUids(sops.capture());
        assertEquals(2, sops.getValue().size(), "计划 SOP 去重后一次批查");
    }

    @Test
    void prefetchIdsPrefillBatchAndInsertAllCarriesThrough() {
        // 预取→逐行预填 commonImageId→INSERT ALL 整批一次提交；id 来源=预取
        // 而非单行 selectKey（重打 insertImage 为不动 id 的桩以观察预填值）
        doAnswer(invocation -> 1).when(repository).insertImage(any(Image.class));
        RegistrationPlan plan = plan();

        assertTrue(transaction.register(plan).isComplete());

        verify(repository, times(1)).nextImageIds(2);
        org.mockito.ArgumentCaptor<List<Image>> batch =
                org.mockito.ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository, times(1)).insertImages(batch.capture());
        List<Image> inserted = batch.getValue();
        assertEquals(2, inserted.size());
        assertEquals(Integer.valueOf(9001), inserted.get(0).getCommonImageId());
        assertEquals(Integer.valueOf(9002), inserted.get(1).getCommonImageId());
        assertEquals(Integer.valueOf(8001), inserted.get(0).getCommonSeriesId());
        assertEquals(Integer.valueOf(8002), inserted.get(1).getCommonSeriesId());
    }

    @Test
    void prefetchRowCountMismatchRollsBackBeforeInsert() {
        // 序列预取行数≠待插数=连接/序列异常形态，先于 INSERT ALL 响亮回滚
        doAnswer(invocation -> Collections.singletonList(9001))
                .when(repository).nextImageIds(anyInt());
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
        verify(repository, never()).insertImages(anyList());
    }

    @Test
    void insertAllAffectedRowsMismatchRollsBack() {
        // INSERT ALL 影响行数≠批大小=写面异常，整体回滚（@Transactional 兜底）
        doAnswer(invocation -> 1).when(repository).insertImages(anyList());
        assertThrows(ContractViolationException.class, () -> transaction.register(plan()));
    }

    @Test
    void duplicateSopInPlanSameContractConfirmsTwiceInsertsOnce() {
        // 计划内同 SOP 重复行（防御面）：与首笔归属+路径契约一致 → 计确认两次、
        // 实插一次——等价原单查版第二笔撞自己未提交 INSERT 的核对语义
        Image first = imageRow(SERIES_A, SOP_A1);
        Image second = imageRow(SERIES_A, SOP_A1);
        RegistrationPlan plan = new RegistrationPlan(studyRow(),
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A))),
                new ArrayList<Image>(Arrays.asList(first, second)), 1, 2,
                new StudyJobKey("xxx2", "/incoming/pacs/study-a", 100L));

        RegistrationResult result = transaction.register(plan);

        assertTrue(result.isComplete());
        assertEquals(2, result.getConfirmedImageCount());
        verify(repository, times(1)).insertImages(anyList());
        org.mockito.ArgumentCaptor<List<Image>> batch =
                org.mockito.ArgumentCaptor.forClass((Class<List<Image>>) (Class<?>) List.class);
        verify(repository).insertImages(batch.capture());
        assertEquals(1, batch.getValue().size(), "同 SOP 契约一致只插一行");
    }

    @Test
    void duplicateSopInPlanDifferentPathRollsBack() {
        // 计划内同 SOP 重复行路径契约不一致 → 同款"路径契约不一致"错回滚
        // （原语义=第二笔 SELECT 看到自己 INSERT 的路径与第二笔计划不同）
        Image first = imageRow(SERIES_A, SOP_A1);
        Image second = imageRow(SERIES_A, SOP_A1);
        second.setDocumentName("renamed.dcm");
        RegistrationPlan plan = new RegistrationPlan(studyRow(),
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A))),
                new ArrayList<Image>(Arrays.asList(first, second)), 1, 2,
                new StudyJobKey("xxx2", "/incoming/pacs/study-a", 100L));

        assertThrows(ContractViolationException.class, () -> transaction.register(plan));
        verify(repository, never()).insertImages(anyList());
        verify(repository, never()).nextImageIds(anyInt());
    }

    @Test
    void duplicateSopInPlanDifferentSeriesRollsBack() {
        // 计划内同 SOP 重复行挂不同 Series（归属不一致）→ 同款"不属于预期
        // Series"错回滚
        Image first = imageRow(SERIES_A, SOP_A1);
        Image second = imageRow(SERIES_B, SOP_A1);
        RegistrationPlan plan = new RegistrationPlan(studyRow(),
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A), seriesRow(SERIES_B))),
                new ArrayList<Image>(Arrays.asList(first, second)), 2, 2,
                new StudyJobKey("xxx2", "/incoming/pacs/study-a", 100L));

        assertThrows(ContractViolationException.class, () -> transaction.register(plan));
        verify(repository, never()).insertImages(anyList());
    }

    // ==================== 夹具 ====================

    private RegistrationPlan plan() {
        Study study = studyRow();
        List<Series> series = new ArrayList<Series>(Arrays.asList(
                seriesRow(SERIES_A), seriesRow(SERIES_B)));
        List<Image> images = new ArrayList<Image>(Arrays.asList(
                imageRow(SERIES_A, SOP_A1), imageRow(SERIES_B, SOP_B1)));
        return new RegistrationPlan(study, series, images, 2, 2,
                new StudyJobKey("xxx2", "/incoming/pacs/study-a", 100L));
    }

    /** 锚定形态计划：933 形旧行已占 LEGACY_SERIES、SERIES_B 缺失待补插，
     *  计划 Study=文件真值（每轮重建全新对象，同注册计划工厂血缘） */
    private RegistrationPlan legacyAnchorPlanWithMissingB() {
        Study study = studyRow();
        study.setStudyInstanceUid(DEVICE_STUDY_UID);
        study.setHospitalId(0);
        List<Series> series = new ArrayList<Series>(Arrays.asList(
                seriesRow(LEGACY_SERIES), seriesRow(SERIES_B)));
        List<Image> images = new ArrayList<Image>(Arrays.asList(
                imageRow(LEGACY_SERIES, SOP_A1), imageRow(SERIES_B, SOP_B1)));
        return new RegistrationPlan(study, series, images, 2, 2,
                new StudyJobKey("xxx2", "/incoming/pacs/study-a", 100L));
    }

    /** xxx5 变换档（医院5 C/936/933，年龄换算开）——规则细节由 OracleWriteTransformTest 钉 */
    private static OracleWriteTransform xxx5Transform() {
        return new OracleWriteTransform("C", "C", "936", "933", true);
    }

    /** xxx5 变换档计划：检查/行集=文件真值（点分 840 形），患者字段为可变换形态 */
    private RegistrationPlan transformPlan() {
        Study study = studyRow();
        study.setAccessionNumber("12345");
        study.setPatientAge("56Y");
        List<Series> series = new ArrayList<Series>(Arrays.asList(
                seriesRow(SERIES_A), seriesRow(SERIES_B)));
        List<Image> images = new ArrayList<Image>(Arrays.asList(
                imageRow(SERIES_A, SOP_A1), imageRow(SERIES_B, SOP_B1)));
        return new RegistrationPlan(study, series, images, 2, 2,
                new StudyJobKey("xxx5", "xxx5/2026/09/24/a", 100L), xxx5Transform());
    }

    /** 孪生合并计划（2026-09-30 证据批）：计划键=真值 SERIES_A、孪生字面
     *  TRANSFORMED_SERIES_A（工厂证据核验把字面桶并入真值桶后的计划形态） */
    private RegistrationPlan twinMergedPlan(Image... images) {
        Study study = studyRow();
        study.setAccessionNumber("12345");
        return new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A))),
                new ArrayList<Image>(Arrays.asList(images)),
                1, images.length,
                new StudyJobKey("xxx5", "xxx5/2026/09/30/a", 100L), xxx5Transform(),
                Collections.singletonMap(SERIES_A, TRANSFORMED_SERIES_A));
    }

    /** xxx5_dr 变换档计划：检查=设备纯数字短真值（窄通道形态），单序列单影像 */
    private RegistrationPlan transformNumericPlan() {
        Study study = studyRow();
        study.setStudyInstanceUid(NUMERIC_STUDY_UID);
        return new RegistrationPlan(study,
                new ArrayList<Series>(Arrays.asList(seriesRow(SERIES_A))),
                new ArrayList<Image>(Arrays.asList(imageRow(SERIES_A, SOP_A1))),
                1, 1, new StudyJobKey("xxx5_dr", "dr/20260101/1147650", 100L),
                xxx5Transform());
    }

    private Study studyRow() {
        Study study = new Study();
        study.setHospitalId(5);
        study.setPatientId("pat-A");
        study.setStudyInstanceUid(STUDY_UID);
        study.setStudyTime("00:00:00");
        study.setComments("");
        return study;
    }

    private Series seriesRow(String seriesUid) {
        Series series = new Series();
        series.setStudyInstanceUid(STUDY_UID);
        series.setSeriesInstanceUid(seriesUid);
        series.setModality("CT");
        return series;
    }

    private Image imageRow(String seriesUid, String sop) {
        Image image = new Image();
        image.setSeriesInstanceUid(seriesUid);
        image.setSopInstanceUid(sop);
        image.setDocumentPath("xxx2/2024/06/01");
        image.setDocumentName(sop.substring(sop.lastIndexOf('.') + 1) + ".dcm");
        image.setStorageId(141);
        return image;
    }

    /** 模拟 selectKey 回填 commonStudyId */
    private org.mockito.stubbing.Answer<Integer> withStudyId(final int id) {
        return invocation -> {
            Study study = invocation.getArgument(0);
            study.setCommonStudyId(id);
            return 1;
        };
    }

    /** 模拟 selectKey 回填 commonSeriesId（每系列递增） */
    private org.mockito.stubbing.Answer<Integer> withSeriesId(final int startId) {
        return new org.mockito.stubbing.Answer<Integer>() {
            private int next = startId;

            @Override
            public Integer answer(org.mockito.invocation.InvocationOnMock invocation) {
                Series series = invocation.getArgument(0);
                series.setCommonSeriesId(next++);
                return 1;
            }
        };
    }

    /** 模拟 selectKey 回填 commonImageId（每影像递增） */
    private org.mockito.stubbing.Answer<Integer> withImageId(final int startId) {
        return new org.mockito.stubbing.Answer<Integer>() {
            private int next = startId;

            @Override
            public Integer answer(org.mockito.invocation.InvocationOnMock invocation) {
                Image image = invocation.getArgument(0);
                image.setCommonImageId(next++);
                return 1;
            }
        };
    }
}
