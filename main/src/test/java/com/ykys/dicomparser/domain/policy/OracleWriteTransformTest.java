package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Oracle 写侧变换规则五件（2026-09-24 写侧转化批，对齐中台工具A归一口径，
 * xxx5 系=医院5 C/936/933）：患者号前缀幂等、检查号三段长度带、年龄尾字母
 * 换算、Study/Series UID 第 3 段改写（点分≥3 段换段、纯数字包 1.2.seg3.原值、
 * 段数不足透传）、profile 工厂 null 安全。透传族（null/超界/不匹配形态）
 * 是契约面：中台规则未覆盖段按原样不动。
 */
class OracleWriteTransformTest {

    /** xxx5 变换档（医院5：患者 C、Study 936、Series 933） */
    private static OracleWriteTransform xxx5() {
        return new OracleWriteTransform("C", "C", "936", "933", true);
    }

    // ==================== 患者号前缀 ====================

    @Test
    void patientIdGetsPrefixIdempotently() {
        OracleWriteTransform transform = xxx5();
        assertEquals("Cpat-A", transform.applyPatientId("pat-A"));
        assertEquals("Cpat-A", transform.applyPatientId("Cpat-A"), "已带前缀不重复加");
        assertNull(transform.applyPatientId(null));
        assertEquals("C", transform.applyPatientId(""), "空串仍加前缀（空患者号非合法形态，交注册链把门）");
    }

    // ==================== 检查号三段长度带 ====================

    @Test
    void accessionNumberUnder16GetsPrefix() {
        OracleWriteTransform transform = xxx5();
        assertEquals("C12345", transform.applyAccessionNumber("12345"));
        assertEquals("C12345", transform.applyAccessionNumber("C12345"), "已带前缀不重复加");
        assertEquals("C123456789012345", transform.applyAccessionNumber("123456789012345"), "15 位加前缀=16 位顶格");
    }

    @Test
    void accessionNumberExactly16ReplacesFirstChar() {
        // 列宽 16 加不下：首字符换前缀字母（中台口径），长度不变
        assertEquals("C234567890123456",
                xxx5().applyAccessionNumber("1234567890123456"));
    }

    @Test
    void accessionNumberOver16AndEmptyPassThrough() {
        OracleWriteTransform transform = xxx5();
        assertEquals("12345678901234567", transform.applyAccessionNumber("12345678901234567"),
                "超 16 位=中台规则未覆盖段，原样不动");
        assertEquals("", transform.applyAccessionNumber(""));
        assertNull(transform.applyAccessionNumber(null));
    }

    // ==================== 年龄尾字母换算 ====================

    @Test
    void patientAgeUnitLettersNormalizeToYears() {
        OracleWriteTransform transform = xxx5();
        assertEquals("56", transform.applyPatientAge("56Y"));
        assertEquals("18", transform.applyPatientAge("018Y"), "前导零是 DICOM 常见形态");
        assertEquals("1", transform.applyPatientAge("18M"), "18 月=1 岁（÷12 取整）");
        assertEquals("0", transform.applyPatientAge("6M"), "6 月=0 岁（取整非四舍五入）");
        assertEquals("1", transform.applyPatientAge("400D"), "400 天=1 岁（÷365 取整）");
        assertEquals("0", transform.applyPatientAge("30D"));
        assertEquals("56", transform.applyPatientAge("56y"), "小写单位同换算");
        assertEquals("4", transform.applyPatientAge("56m"), "小写月单位同换算（56÷12）");
        assertEquals("70", transform.applyPatientAge("70岁"), "工作站中文尾（xxx5 彩超 GBK 重解形态）＝岁数即 Y");
        assertEquals("18", transform.applyPatientAge("018岁"), "前导零＋中文尾同换算");
    }

    @Test
    void patientAgeUnmatchedFormsPassThrough() {
        OracleWriteTransform transform = xxx5();
        assertEquals("056", transform.applyPatientAge("056"), "纯数字（已是无单位形态）透传");
        assertEquals("56W", transform.applyPatientAge("56W"), "DICOM 无 W 单位，不匹配透传");
        assertEquals("056Y ", transform.applyPatientAge("056Y "), "带空白不匹配透传");
        assertNull(transform.applyPatientAge(null));
    }

    @Test
    void patientAgeNormalizeOffPassesEverythingThrough() {
        OracleWriteTransform off = new OracleWriteTransform("C", "C", "936", "933", false);
        assertEquals("56Y", off.applyPatientAge("56Y"), "开关关=原样落库");
        assertEquals("18M", off.applyPatientAge("18M"));
    }

    // ==================== UID 第 3 段改写 ====================

    @Test
    void studyUidDottedFormReplacesSegment3() {
        OracleWriteTransform transform = xxx5();
        assertEquals("1.2.936.113619.2.55.3.100",
                transform.applyStudyUid("1.2.840.113619.2.55.3.100"));
        assertEquals("1.2.936", transform.applyStudyUid("1.2.840"), "恰 3 段=末段即第 3 段");
        assertEquals("1.2.936.113619.2.55.3.100",
                transform.applyStudyUid("1.2.936.113619.2.55.3.100"), "已是目标段原值不变");
    }

    @Test
    void seriesUidDottedFormReplacesSegment3() {
        assertEquals("1.2.933.113619.2.55.3.100.1",
                xxx5().applySeriesUid("1.2.840.113619.2.55.3.100.1"));
    }

    @Test
    void numericUidWrapsIntoSegmentSpace() {
        // DR 设备纯数字短真值：包成 1.2.<seg3>.<原值>——与工具A的 <原值>.936.<N>
        // 空间互斥；残余碰撞由注册事务查前置反查+唯一索引兜底（不在此声明无碰撞）
        OracleWriteTransform transform = xxx5();
        assertEquals("1.2.936.1147650", transform.applyStudyUid("1147650"));
        assertEquals("1.2.933.1147651", transform.applySeriesUid("1147651"),
                "含点分的两段 UID 不属纯数字形态，走段数不足透传（见下例）");
        assertEquals("1147650.1", transform.applySeriesUid("1147650.1"),
                "两段无从谈第 3 段，透传");
    }

    @Test
    void uidInsufficientSegmentsAndNullPassThrough() {
        OracleWriteTransform transform = xxx5();
        assertEquals("1.2", transform.applyStudyUid("1.2"), "两段无从谈第 3 段，透传");
        assertNull(transform.applyStudyUid(null));
        assertNull(transform.applySeriesUid(null));
    }

    // ==================== profile 工厂 ====================

    @Test
    void fromProfileIsNullSafe() {
        assertNull(OracleWriteTransform.from(null));
        HospitalProfile noTransform = HospitalProfile.builder()
                .hospitalCode("xxx2").domainId("dom").build();
        assertNull(OracleWriteTransform.from(noTransform), "未配 transform 块=不变换形态");
    }

    @Test
    void fromProfileCarriesSettings() {
        HospitalProfile profile = HospitalProfile.builder()
                .hospitalCode("xxx5").domainId("dom")
                .transform(HospitalProfile.TransformSettings.builder()
                        .patientIdPrefix("C").accessionPrefix("C")
                        .studyUidSegment3("936").seriesUidSegment3("933").build())
                .build();
        OracleWriteTransform transform = OracleWriteTransform.from(profile);
        assertNotNull(transform);
        assertEquals("Cpat", transform.applyPatientId("pat"));
        assertEquals("1.2.936.1", transform.applyStudyUid("1.2.840.1"));
        assertEquals("1.2.933.1", transform.applySeriesUid("1.2.840.1"));
        assertEquals("56", transform.applyPatientAge("56Y"), "年龄换算缺省开");
    }
}
