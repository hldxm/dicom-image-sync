package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import lombok.Value;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Oracle 写侧变换（2026-09-24 写侧转化批，代码设计 7.4 变换段）：
 * 对齐中台工具A入库前的 UID/患者字段变换规则（xxx 360 多院聚合患者
 * 唯一键重复无法入库的归一口径）。只在 Oracle 注册事务写边界应用——
 * 台账（sync_job/sync_series/image360）恒存文件真值，计划构建口径不变。
 *
 * <p>规则五件（前缀字面量按院配置，xxx5 系=医院5 C/936/933）：
 * ①PATIENTID 前缀字母（已带前缀不重复加）；
 * ②ACCESSIONNUMBER &lt;16 位加前缀、=16 位首字符换前缀（列宽 16 加不下，
 * 超 16 位维持原值——中台规则未覆盖段按原样不动）；
 * ③StudyInstanceUID 点分≥3 段换第 3 段、无点分纯数字包成
 * "1.2.&lt;seg3&gt;.&lt;原值&gt;"（DR 设备纯数字短 UID 合法形态）；
 * ④SeriesInstanceUID 同③（seg3 另配）；
 * ⑤PATIENTAGE 尾字母 Y/岁→整数岁、M→÷12 取整、D→÷365 取整，其余形态透传
 * （岁＝工作站中文尾等值 Y，xxx5 彩超「70岁」形态归一与其他模态同口径）。
 * PATIENTSEX 中文→代码是中台源库侧规则，DICOM 链天然代码值零动作。
 *
 * <p>null（未配置）= 该院不变换，全链行为与既往逐字节一致（opt-in）。
 */
@Value
public class OracleWriteTransform {

    private static final Pattern AGE_PATTERN = Pattern.compile("^(\\d{1,3})([YMDydm]|岁)$");

    String patientIdPrefix;

    String accessionPrefix;

    String studyUidSegment3;

    String seriesUidSegment3;

    boolean patientAgeNormalize;

    /** null 安全工厂：profile 未配置 transform 块返回 null（不变换形态） */
    public static OracleWriteTransform from(HospitalProfile profile) {
        if (profile == null || profile.getTransform() == null) {
            return null;
        }
        HospitalProfile.TransformSettings settings = profile.getTransform();
        return new OracleWriteTransform(
                settings.getPatientIdPrefix(),
                settings.getAccessionPrefix(),
                settings.getStudyUidSegment3(),
                settings.getSeriesUidSegment3(),
                settings.isPatientAgeNormalize());
    }

    /** 患者号：已带前缀不重复加（幂等） */
    public String applyPatientId(String raw) {
        if (raw == null || raw.startsWith(patientIdPrefix)) {
            return raw;
        }
        return patientIdPrefix + raw;
    }

    /**
     * 检查号：&lt;16 位加前缀（已带不重复加）；=16 位首字符换前缀字母
     * （列宽 16 加不下）；&gt;16 位/空值维持原值（中台规则未覆盖段）。
     */
    public String applyAccessionNumber(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        if (raw.length() < 16) {
            return raw.startsWith(accessionPrefix) ? raw : accessionPrefix + raw;
        }
        if (raw.length() == 16) {
            return accessionPrefix + raw.substring(1);
        }
        return raw;
    }

    /** 年龄：尾缀 Y/岁/M/D 换算整数岁（岁＝工作站中文尾等值 Y，M÷12、D÷365 取整），
     *  其余形态透传 */
    public String applyPatientAge(String raw) {
        if (!patientAgeNormalize || raw == null) {
            return raw;
        }
        Matcher matcher = AGE_PATTERN.matcher(raw);
        if (!matcher.matches()) {
            return raw;
        }
        int value = Integer.parseInt(matcher.group(1));
        char unit = Character.toUpperCase(matcher.group(2).charAt(0));
        if (unit == 'Y' || unit == '岁') {
            return String.valueOf(value);
        }
        if (unit == 'M') {
            return String.valueOf(value / 12);
        }
        return String.valueOf(value / 365);
    }

    /**
     * Study UID：点分≥3 段换第 3 段字面量；无点分纯数字短真值包成
     * "1.2.&lt;seg3&gt;.&lt;原值&gt"（与工具A的 "&lt;原值&gt;.936.&lt;时钟N&gt;" 空间互斥，
     * 残余碰撞由注册事务查前置反查+唯一索引响亮兜底，不在此声明无碰撞）。
     */
    public String applyStudyUid(String raw) {
        return rewriteUid(raw, studyUidSegment3);
    }

    /** Series UID：同 {@link #applyStudyUid}，第 3 段字面量另配（xxx5=933） */
    public String applySeriesUid(String raw) {
        return rewriteUid(raw, seriesUidSegment3);
    }

    private static String rewriteUid(String raw, String segment3) {
        if (raw == null) {
            return null;
        }
        if (raw.indexOf('.') < 0) {
            return "1.2." + segment3 + "." + raw;
        }
        String[] parts = raw.split("\\.", -1);
        if (parts.length < 3) {
            return raw;
        }
        parts[2] = segment3;
        return String.join(".", parts);
    }
}
