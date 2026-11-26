package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.testsupport.SampleDicomFiles;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DICOM UID 门禁（代码设计 6.8.6-8，v6）：只产出违例清单，不投影状态；
 * SOP UID 为空是 -22 候选而非解析失败；首绑前 expected 为 null 跳过
 * Study 比对（v6 无候选集——Series 归属由文件内实际 UID 判定，6.3）。
 */
class DicomValidationPolicyTest {

    private final DicomValidationPolicy policy = new DicomValidationPolicy();

    /** 合法长度 Series UID（≥ SeriesUidRule.MIN_LENGTH=15），其余用例默认用它 */
    private static final String SERIES_OK = "1.9.2026.9.1.1.1.1.1";

    private ParsedDicomMetadata metadata(String studyUid, String seriesUid, String sopUid) {
        return new ParsedDicomMetadata(studyUid, seriesUid, sopUid, "1.2.840.10008.5.1.4.1.1.7",
                1, null, null, null, null, null, null, null, null, null, "OT",
                8, 6, 8, 8, null, null);
    }

    @Test
    void matchedUidYieldsNoViolations() {
        assertTrue(policy.validate(metadata("1.8.1", SERIES_OK, "1.10.1"), "1.8.1").isEmpty());
    }

    @Test
    void studyUidMismatchIsReported() {
        assertEquals(1, policy.validate(metadata("1.8.OTHER", SERIES_OK, "1.10.1"), "1.8.1").size());
    }

    @Test
    void nullExpectedStudySkipsComparisonBeforeFirstBind() {
        // v6：台账未绑 Study UID 时（首绑前）不比对，只查空值
        assertTrue(policy.validate(metadata("1.8.ANY", SERIES_OK, "1.10.1"), null).isEmpty());
    }

    @Test
    void blankSeriesUidIsReported() {
        String violation = policy.validate(metadata("1.8.1", "  ", "1.10.1"), "1.8.1").get(0);
        assertTrue(violation.contains("Series UID"), "空 Series UID 应报违例: " + violation);
    }

    @Test
    void shortSeriesUidIsReported() {
        // PR-V6c（测试集 C04）：长度非法与空同属确定性非法，门禁必须前置拦截，
        // 不能漏到注册段防御（曾致 image360 落 260 行后无限 waiting）
        String violation = policy.validate(metadata("1.8.1", "1.9.1", "1.10.1"), "1.8.1").get(0);
        assertTrue(violation.contains("长度非法"), "短 Series UID 应报长度违例: " + violation);
        assertTrue(violation.contains("Series UID"), "违例文案须含 Series UID（SERIES_UID_INVALID 映射依据）: " + violation);
    }

    @Test
    void seriesUidAtMinimumLengthPasses() {
        char[] chars = new char[SeriesUidRule.MIN_LENGTH];
        java.util.Arrays.fill(chars, '1');
        assertTrue(policy.validate(metadata("1.8.1", new String(chars), "1.10.1"), "1.8.1").isEmpty());
    }

    @Test
    void blankSopUidIsMinus22Candidate() {
        String violation = policy.validate(metadata("1.8.1", SERIES_OK, "  "), "1.8.1").get(0);
        assertTrue(violation.contains("-22"), "空 SOP UID 应标记为 -22 候选: " + violation);
    }

    @Test
    void missingMetadataIsAViolationItself() {
        assertEquals(1, policy.validate(null, "1.8.1").size());
    }

    @Test
    void syntheticSampleFieldsRoundtripIntoMetadata() {
        // 样本工厂契约：合成 UID 必须能通过门禁（保证其余测试样本自洽）
        assertTrue(policy.validate(
                metadata(SampleDicomFiles.TEST_UID_ROOT + ".1.1",
                        SampleDicomFiles.TEST_UID_ROOT + ".2.1",
                        SampleDicomFiles.TEST_UID_ROOT + ".3.1"),
                SampleDicomFiles.TEST_UID_ROOT + ".1.1").isEmpty());
    }
}
