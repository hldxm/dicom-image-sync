package com.ykys.dicomparser.adapter.dicom;

import com.ykys.dicomparser.common.DicomValidationException;
import com.ykys.dicomparser.domain.model.DicomProcessingOutput;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.ParsedStudyMetadata;
import com.ykys.dicomparser.port.DicomProcessor;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.SortedSet;

/**
 * 默认 DICOM 处理器（代码设计 5.4 端口实现 / 6.8 处理门禁）。
 * 顺序固定：内容识别 → 受限解压（压缩）→ 读取 → 字符集局部处理 →
 * 规范化成品（压缩一律解压重写；标准/数字后缀按医院重写开关）→ 字段提取 → 成品复读验证。
 * 字段提取必须在成品写出之后：dcm4che 惰性解码会把 getString 触碰过的字符串元素
 * 换成解码值缓存（CS 按 ASCII 解码，遇非 ASCII 字节逐字节替换 '?'），随后写盘会
 * 重编码缓存值——写盘前读取会改写出字节（20260922 跨链字节分歧事故根因）。
 * CS 字段解码残值（U+FFFD）不进字段（v3.30）：对齐旧链+工具A 的列口径——
 * ASCII 照存、解不动落 NULL，医院设备写进 CS 的 GBK 中文不落库成乱码。
 * PN/AS 文本字段解码残值含 U+FFFD 时按元素原始字节严格 GBK 兜底重解（v3.64）：
 * 工作站按 GBK 写中文且不声明 (0008,0005) 的文件（xxx5 彩超 ZLSOFT 实见），
 * 重解出合法中文才采纳、解不动保持原值，成品字节零改动；文件已声明 UTF-8 家族
 * 字符集时不重解——声明在先，UTF-8 含替换残值整串重解会把正确前缀改错（v3.66）。
 * 解析失败（坏文件/读取失败）不抛异常——返回 parseSucceeded=false，由调用方保持 0；
 * 确认 SOP UID 为空同样以输出携带（-22 候选），不在此投影状态。
 * 超限/Zip Slip/写出复读失败抛 DicomValidationException 属确定性硬失败。
 */
@Component
public class DefaultDicomProcessor implements DicomProcessor {

    private static final Logger log = LoggerFactory.getLogger(DefaultDicomProcessor.class);

    /** GBK 在 JDK 为扩展必装字符集（非 StandardCharsets 成员），按名取一次复用 */
    private static final Charset GBK = Charset.forName("GBK");

    private final DicomDecoder decoder;
    private final DicomNormalizer normalizer;

    public DefaultDicomProcessor(DicomDecoder decoder, DicomNormalizer normalizer) {
        this.decoder = decoder;
        this.normalizer = normalizer;
    }

    @Override
    public DicomProcessingOutput parseAndNormalize(Path downloadedFile,
                                                   Path normalizedReadyFile,
                                                   SortedSet<String> candidateSeriesInstanceUids,
                                                   HospitalProfile profile) {
        DicomDecoder.DecodedDicom decoded;
        try {
            decoded = decoder.decode(downloadedFile);
        } catch (IOException e) {
            log.warn("DICOM 解析失败（保持 0）: {} -> {}", downloadedFile, e.getMessage());
            return new DicomProcessingOutput(false, "解析失败: " + e.getMessage(),
                    null, null, false, Collections.<String>emptyList(), null, null);
        }
        if (decoded.getDataset() == null) {
            return new DicomProcessingOutput(false, "数据集为空", null, null, false,
                    Collections.<String>emptyList(), null, null);
        }

        List<String> notes = new ArrayList<>();
        String appliedCharset = normalizer.ensureCharset(decoded.getDataset(), profile);
        if (appliedCharset != null) {
            notes.add("按医院默认字符集补写 (0008,0005)=" + appliedCharset);
        }

        // 规范化成品：压缩一律解压重写（6.5 冻结契约）；
        // 标准/数字后缀按医院重写开关（现网转换名单），无 FileMeta 时无法重写则原样保留
        boolean rewrite = decoded.isZipWrapped()
                || (profile != null && profile.isRewriteDicomOutput());
        if (rewrite && decoded.getFileMetaInformation() == null) {
            notes.add("缺少 File Meta Information，无法重写，改为原样拷贝");
            rewrite = false;
        }
        if (rewrite) {
            normalizer.writeNormalized(decoded.getDataset(), decoded.getFileMetaInformation(),
                    normalizedReadyFile);
        } else {
            normalizer.copyVerbatim(downloadedFile, normalizedReadyFile);
        }

        // 字段提取必须在成品写出之后（类注释）：写盘用的数据集在写出前保持零读取，
        // 被读元素的解码值缓存不得回流进成品字节（与旧链产物逐位一致的前提）
        ParsedDicomMetadata metadata = extract(decoded.getDataset());
        ParsedStudyMetadata studyTags = extractStudyTags(decoded.getDataset());
        ParsedSeriesMetadata seriesTags = extractSeriesTags(decoded.getDataset());

        verifyReadback(normalizedReadyFile, metadata);

        return new DicomProcessingOutput(true, null, metadata, normalizedReadyFile, true, notes,
                studyTags, seriesTags);
    }

    /** 6.8.10：成品重新打开验证，三个 UID 必须与首次解析一致 */
    private void verifyReadback(Path readyFile, ParsedDicomMetadata first) {
        Attributes reread;
        try (java.io.InputStream fin = java.nio.file.Files.newInputStream(readyFile);
             java.io.BufferedInputStream bin = new java.io.BufferedInputStream(fin, 64 * 1024);
             DicomInputStream dis = new DicomInputStream(bin)) {
            reread = dis.readDataset(-1, -1);
        } catch (IOException e) {
            throw new DicomValidationException("规范化成品复读失败: " + readyFile, e);
        }
        if (!equalsNullable(first.getStudyInstanceUid(), reread.getString(Tag.StudyInstanceUID))
                || !equalsNullable(first.getSeriesInstanceUid(), reread.getString(Tag.SeriesInstanceUID))
                || !equalsNullable(first.getSopInstanceUid(), reread.getString(Tag.SOPInstanceUID))) {
            throw new DicomValidationException("规范化成品复读 UID 不一致: " + readyFile);
        }
    }

    /** 字段清单 = 现网 image360 写入口径（DicomParseTaskV3Async 1086-1108 行） */
    private ParsedDicomMetadata extract(Attributes attrs) {
        return new ParsedDicomMetadata(
                attrs.getString(Tag.StudyInstanceUID),
                attrs.getString(Tag.SeriesInstanceUID),
                attrs.getString(Tag.SOPInstanceUID),
                attrs.getString(Tag.SOPClassUID),
                attrs.getInt(Tag.InstanceNumber, 0),
                csValueOrNull(attrs, Tag.PatientOrientation),
                csValueOrNull(attrs, Tag.ImageType),
                attrs.getDate(Tag.InstanceCreationDate),
                attrs.getString(Tag.InstanceCreationTime),
                attrs.getString(Tag.AcquisitionNumber),
                attrs.getDate(Tag.AcquisitionDate),
                attrs.getString(Tag.AcquisitionTime),
                attrs.getString(Tag.ImageComments),
                attrs.getString(Tag.ImagePosition),
                csValueOrNull(attrs, Tag.Modality),
                attrs.getInt(Tag.Rows, 0),
                attrs.getInt(Tag.Columns, 0),
                attrs.getInt(Tag.BitsAllocated, 0),
                attrs.getInt(Tag.BitsStored, 0),
                attrs.getString(Tag.ImageOrientation),
                csValueOrNull(attrs, Tag.SpecificCharacterSet));
    }

    /** 检查级头（4.7 GENERALSTUDY 血缘）：DWD Study 退役后的 Oracle 行集来源 */
    private ParsedStudyMetadata extractStudyTags(Attributes attrs) {
        return new ParsedStudyMetadata(
                attrs.getString(Tag.PatientID),
                textValueOrGbkFallback(attrs, Tag.PatientName),
                attrs.getDate(Tag.PatientBirthDate),
                csValueOrNull(attrs, Tag.PatientSex),
                textValueOrGbkFallback(attrs, Tag.PatientAge),
                attrs.getDate(Tag.StudyDate),
                attrs.getString(Tag.StudyTime),
                attrs.getString(Tag.AccessionNumber),
                attrs.getString(Tag.ReferringPhysicianName),
                attrs.getString(Tag.StudyDescription),
                attrs.getString(Tag.StudyID));
    }

    /** Series 级头（4.7 GENERALSERIES 血缘）：ftpCode 留空由调用方补归属 */
    private ParsedSeriesMetadata extractSeriesTags(Attributes attrs) {
        return new ParsedSeriesMetadata(
                attrs.getString(Tag.SeriesInstanceUID),
                null,
                csValueOrNull(attrs, Tag.Modality),
                attrs.getString(Tag.SeriesNumber),
                attrs.getDate(Tag.SeriesDate),
                attrs.getString(Tag.SeriesTime),
                attrs.getString(Tag.SeriesDescription),
                csValueOrNull(attrs, Tag.PatientPosition),
                attrs.getString(Tag.ProtocolName),
                attrs.getString(Tag.PerformingPhysicianName),
                attrs.getString(Tag.OperatorsName),
                csValueOrNull(attrs, Tag.BodyPartExamined),
                csValueOrNull(attrs, Tag.Laterality),
                spacingBetweenSlices(attrs),
                attrs.getString(Tag.InstitutionName));
    }

    /** (0018,0088) 数值元素：旧链路按字符串透传，这里同样不做格式加工 */
    private static String spacingBetweenSlices(Attributes attrs) {
        double[] spacing = attrs.getDoubles(Tag.SpacingBetweenSlices);
        if (spacing == null || spacing.length == 0) {
            return attrs.getString(Tag.SpacingBetweenSlices);
        }
        return String.valueOf(spacing[0]);
    }

    /** CS VR 按标准仅限 ASCII，dcm4che 对非 ASCII 字节（GBK 中文等）逐字节解码为 U+FFFD；
     *  残值不进字段，落 NULL——对齐旧链+工具A 的列口径（ASCII 照存、解不动 NULL），
     *  非 CS 字符串 VR 走声明字符集解码、中文为合法值不受此约束（v3.30） */
    private static String csValueOrNull(Attributes attrs, int tag) {
        String value = attrs.getString(tag);
        return value != null && value.indexOf('�') >= 0 ? null : value;
    }

    /** 工作站按 GBK 写 PN/AS 等文本 VR 且不声明 (0008,0005) 时（xxx5 彩超 ZLSOFT 实见），
     *  dcm4che 按缺省字符集解码高字节全变 U+FFFD——姓名/年龄整列乱码。兜底＝解码值含
     *  U+FFFD 才触发，取元素原始字节严格 GBK 重解，解出合法中文才采纳、解不动保持原值
     *  （绝不写猜测值）。成品字节零改动：补写 (0008,0005) 会改写出文件、撞共享 final 根
     *  的旧链逐位一致契约，不走该路。原始字节必须先于 getString 取——dcm4che 惰性解码
     *  会把触碰过的元素换成解码值缓存，先读后取拿到的是重编码产物（v3.64）。
     *  声明门禁：文件已声明与 GBK 明确冲突的字符集（UTF-8 家族）时不重解——UTF-8
     *  中文序列大多也是合法 GBK 序列，「严格可解＋含汉字」证明不了原编码，声明在先；
     *  声明 UTF-8 且字段已含 U+FFFD（上游替换字符/局部损坏）时整串重解会把正确
     *  前缀一并改错（2026-10-10 外审判实 R2）。无声明（xxx5 正例）不受此约束 */
    private static String textValueOrGbkFallback(Attributes attrs, int tag) {
        byte[] raw = null;
        try {
            raw = attrs.getBytes(tag);
        } catch (IOException e) {
            // 原始字节不可得（防御路径）：走原值
        }
        String value = attrs.getString(tag);
        if (value == null || value.indexOf('�') < 0) {
            return value;
        }
        String decoded = raw == null || declaredUtf8(attrs) ? null : strictGbkDecode(raw);
        return decoded != null ? decoded : value;
    }

    /** (0008,0005) 任一声明值属 UTF-8 家族（ISO_IR 192，含 ISO-IR 192 变体）即真：
     *  与 GBK 明确冲突的声明，兜底对其放弃重解（保持声明解码的原值） */
    private static boolean declaredUtf8(Attributes attrs) {
        String[] declared = attrs.getStrings(Tag.SpecificCharacterSet);
        if (declared == null) {
            return false;
        }
        for (String charset : declared) {
            if (charset == null) {
                continue;
            }
            // DICOM 定义词是空格分隔（ISO_IR 192），ISO-IR 192 连字符是常见变体
            String normalized = charset.trim()
                    .replace('-', '_').replace(' ', '_').toUpperCase(Locale.ROOT);
            if ("ISO_IR_192".equals(normalized) || "UTF_8".equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    /** 严格 GBK 解码：任一序列解不动即 null；DICOM 文本值尾随填充（空格/NUL）剥除后
     *  须无 U+FFFD 且含 CJK 才算工作站中文真值（门禁＝重解结果合法中文才采纳） */
    private static String strictGbkDecode(byte[] raw) {
        CharsetDecoder decoder = GBK.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String decoded;
        try {
            decoded = decoder.decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
        int end = decoded.length();
        while (end > 0 && (decoded.charAt(end - 1) == ' ' || decoded.charAt(end - 1) == '\0')) {
            end--;
        }
        decoded = decoded.substring(0, end);
        return decoded.indexOf('�') < 0 && containsCjk(decoded) ? decoded : null;
    }

    private static boolean containsCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                return true;
            }
        }
        return false;
    }

    private boolean equalsNullable(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
