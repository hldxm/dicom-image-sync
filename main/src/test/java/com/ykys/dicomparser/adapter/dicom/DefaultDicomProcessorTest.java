package com.ykys.dicomparser.adapter.dicom;

import com.ykys.dicomparser.common.DicomValidationException;
import com.ykys.dicomparser.config.SyncDicomProperties;
import com.ykys.dicomparser.domain.model.DicomProcessingOutput;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.testsupport.SampleDicomFiles;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DICOM 处理器（代码设计 5.4 / 6.8 / 16.1 DicomProcessorTest）：
 * UID 提取、字符集（禁止 JVM 全局注入）、坏文件、输出再读取、
 * 压缩一律解压重写、重写开关语义、-22 候选与解析失败的区分。
 */
class DefaultDicomProcessorTest {

    @TempDir
    Path tempDir;

    private DefaultDicomProcessor processor;

    private String uid(String suffix) {
        return SampleDicomFiles.TEST_UID_ROOT + "." + suffix;
    }

    @BeforeEach
    void setUp() {
        processor = new DefaultDicomProcessor(new DicomDecoder(new SyncDicomProperties()),
                new DicomNormalizer());
    }

    private HospitalProfile profile(boolean rewrite) {
        return HospitalProfile.builder()
                .hospitalCode("xxx3")
                .finalRoot("/data/xxx3/ImageData")
                .rewriteDicomOutput(rewrite)
                .build();
    }

    @Test
    void standardDicomExtractsLegacyFieldSet() throws IOException {
        Path source = SampleDicomFiles.writeStandardDicom(tempDir.resolve("a.dcm"),
                uid("1"), uid("2"), uid("3"));
        Path ready = tempDir.resolve("a.ready");

        DicomProcessingOutput out = processor.parseAndNormalize(source, ready,
                new TreeSet<String>(Arrays.asList(uid("2"))), profile(false));

        assertTrue(out.isParseSucceeded());
        assertTrue(out.isReadbackVerified());
        assertEquals(uid("1"), out.getMetadata().getStudyInstanceUid());
        assertEquals(uid("2"), out.getMetadata().getSeriesInstanceUid());
        assertEquals(uid("3"), out.getMetadata().getSopInstanceUid());
        assertEquals(Integer.valueOf(7), out.getMetadata().getInstanceNumber());
        assertEquals(Integer.valueOf(8), out.getMetadata().getImageHeight());   // Rows
        assertEquals(Integer.valueOf(6), out.getMetadata().getImageWidth());    // Columns
        assertEquals("OT", out.getMetadata().getModality());
        assertEquals("synthetic-test-comment", out.getMetadata().getImageComments());
        // 非重写医院：下载字节即最终字节（现网语义）
        assertArrayEquals(Files.readAllBytes(source), Files.readAllBytes(ready));
    }

    @Test
    void compressedDicomIsAlwaysRewrittenDecompressed() throws IOException {
        Path source = SampleDicomFiles.writeZipDicom(tempDir.resolve("a.dcm.pk"),
                uid("1"), uid("2"), uid("3"));
        Path ready = tempDir.resolve("a.ready");

        DicomProcessingOutput out = processor.parseAndNormalize(source, ready,
                new TreeSet<String>(), profile(false));

        assertTrue(out.isParseSucceeded());
        // 6.5 冻结契约：压缩成品必须解压重写为 DICOM（非重写医院同样适用）
        byte[] readyBytes = Files.readAllBytes(ready);
        assertFalse(readyBytes.length > 3 && readyBytes[0] == 'P' && readyBytes[1] == 'K');
        try (DicomInputStream dis = new DicomInputStream(ready.toFile())) {
            assertEquals(uid("3"), dis.readDataset(-1, -1).getString(Tag.SOPInstanceUID));
        }
    }

    @Test
    void trailingGarbageFailsParseCleanly() throws IOException {
        // 合法 DICOM + 1 字节尾部垃圾：dcm4che 3.3.8 readDataset 抛 EOF
        // ——现网同版本同行为（解析失败保持 0），与重写开关无关
        byte[] clean = SampleDicomFiles.standardDicomBytes(uid("1"), uid("2"), uid("3"));
        byte[] dirty = Arrays.copyOf(clean, clean.length + 1);
        Path source = tempDir.resolve("x.7");
        Files.write(source, dirty);

        for (boolean rewrite : new boolean[]{false, true}) {
            Path ready = tempDir.resolve(rewrite ? "r.ready" : "v.ready");
            DicomProcessingOutput out = processor.parseAndNormalize(source, ready,
                    new TreeSet<String>(), profile(rewrite));
            assertFalse(out.isParseSucceeded(), "尾部垃圾属解析失败（保持 0）");
            assertNull(out.getNormalizedFile());
            assertFalse(Files.exists(ready), "解析失败不得产出成品");
        }
    }

    @Test
    void charsetAppliedLocallyWithoutJvmGlobalProperty() throws IOException {
        String chinese = "中文注释去标识样本";
        Path source = SampleDicomFiles.writeUndeclaredGbkDicom(tempDir.resolve("legacy.dcm"),
                uid("1"), uid("2"), uid("3"), chinese);
        assertNull(System.getProperty("dcm4che.charset"), "前置条件：未设置全局字符集");

        HospitalProfile gbkProfile = HospitalProfile.builder()
                .hospitalCode("xxx3")
                .finalRoot("/data/xxx3")
                .defaultDicomCharset("GBK")
                .build();
        Path ready = tempDir.resolve("legacy.ready");
        DicomProcessingOutput out = processor.parseAndNormalize(source, ready,
                new TreeSet<String>(), gbkProfile);

        assertTrue(out.isParseSucceeded());
        assertEquals(chinese, out.getMetadata().getImageComments(),
                "局部字符集应正确解码 GBK 字节（DB 字段口径正确）");
        assertEquals("GBK", out.getMetadata().getSpecificCharacterSet());
        assertNull(System.getProperty("dcm4che.charset"),
                "禁止 System.setProperty 全局注入（6.8）");
        // 非重写医院 = 现网语义：成品为原始字节原样拷贝（文件不动、只保证 DB 字段解码）
        assertArrayEquals(Files.readAllBytes(source), Files.readAllBytes(ready));
    }

    @Test
    void rewrittenOutputCarriesDeclaredCharsetForRoundTrip() throws IOException {
        // 重写医院 + 未声明 GBK：成品重写后携带 (0008,0005)=GBK，任何消费者直读即中文
        String chinese = "中文注释去标识样本";
        Path source = SampleDicomFiles.writeUndeclaredGbkDicom(tempDir.resolve("legacy.dcm"),
                uid("1"), uid("2"), uid("3"), chinese);
        HospitalProfile gbkRewrite = HospitalProfile.builder()
                .hospitalCode("xxx3")
                .finalRoot("/data/xxx3")
                .defaultDicomCharset("GBK")
                .rewriteDicomOutput(true)
                .build();
        Path ready = tempDir.resolve("legacy.ready");
        DicomProcessingOutput out = processor.parseAndNormalize(source, ready,
                new TreeSet<String>(), gbkRewrite);

        assertTrue(out.isParseSucceeded());
        assertEquals(chinese, rereadComments(ready), "重写成品声明字符集，重读无损");
    }

    @Test
    void declaredCharsetIsNotOverriddenByProfileDefault() throws IOException {
        Path source = SampleDicomFiles.writeDeclaredCharsetDicom(tempDir.resolve("a.dcm"),
                uid("1"), uid("2"), uid("3"), "GB18030");
        HospitalProfile gbkProfile = HospitalProfile.builder()
                .hospitalCode("xxx3").finalRoot("/d")
                .defaultDicomCharset("GBK").build();
        DicomProcessingOutput out = processor.parseAndNormalize(source,
                tempDir.resolve("a.ready"), new TreeSet<String>(), gbkProfile);
        assertTrue(out.getNotes().isEmpty(), "已声明字符集不得被 Profile 默认值覆盖: "
                + out.getNotes());
        assertEquals("GB18030", out.getMetadata().getSpecificCharacterSet());
    }

    @Test
    void badFileReturnsParseFailedNotException() throws IOException {
        Path source = tempDir.resolve("bad.dcm");
        Files.write(source, new byte[]{'n', 'o', 't', ' ', 'd', 'c', 'm'});
        DicomProcessingOutput out = processor.parseAndNormalize(source,
                tempDir.resolve("bad.ready"), new TreeSet<String>(), profile(false));
        assertFalse(out.isParseSucceeded());
        assertNull(out.getMetadata());
        assertNull(out.getNormalizedFile());
        assertTrue(out.getFailureReason() != null && !out.getFailureReason().isEmpty());
    }

    @Test
    void blankSopUidIsCarriedNotFailed() throws IOException {
        // SOP UID 缺失：文件可正常读取 → parseSucceeded=true，-22 判定交给调用方
        Path source = SampleDicomFiles.writeStandardDicom(tempDir.resolve("a.dcm"),
                uid("1"), uid("2"), null);
        DicomProcessingOutput out = processor.parseAndNormalize(source,
                tempDir.resolve("a.ready"), new TreeSet<String>(), profile(false));
        assertTrue(out.isParseSucceeded());
        assertNull(out.getMetadata().getSopInstanceUid());
    }

    @Test
    void rewriteOutputPreservesRawCsBytesGbkBodyPart() throws IOException {
        // 20260922 跨链字节分歧回归钉：CS 元素装 GBK 中文（xxx5 真样本形态，
        // 全文件仅 4 字节分歧的根因）——写盘前对数据集零读取，成品字节逐位透传
        byte[] gbk = "体部".getBytes(Charset.forName("GBK"));
        byte[] instGbk = "测试医院设备7".getBytes(Charset.forName("GBK"));
        Path source = SampleDicomFiles.writeCsBodyPartDicom(tempDir.resolve("cs.dcm"),
                uid("1"), uid("2"), uid("3"), gbk, "GB18030", instGbk);
        Path ready = tempDir.resolve("cs.ready");

        DicomProcessingOutput out = processor.parseAndNormalize(source, ready,
                new TreeSet<String>(), profile(true));

        assertTrue(out.isParseSucceeded());
        try (DicomInputStream dis = new DicomInputStream(ready.toFile())) {
            assertArrayEquals(gbk, dis.readDataset(-1, -1).getBytes(Tag.BodyPartExamined),
                    "重写成品的 CS 原始字节必须透传（新旧链产物一致）");
        }
        // v3.30：CS 解码残值（U+FFFD×4）不进字段——对齐旧链+工具A 列口径（ASCII 照存、解不动落 NULL）；
        // 文件侧仍逐位透传（上方断言不变），DB 侧（sync_series/Oracle）落 NULL
        assertNull(out.getSeriesTags().getBodyPartExamined());
        // 边界对照：同文件声明字符集下的 LO 中文字段正常解出，不受 CS 守卫影响
        assertEquals("测试医院设备7", out.getSeriesTags().getInstitutionName());
    }

    @Test
    void undeclaredGbkPatientFieldsDecodedByStrictFallback() throws IOException {
        // xxx5 彩超工作站形态：PN 三字名＋AS「70岁」GBK 原始字节、不声明 (0008,0005)——
        // 缺省解码高字节全 U+FFFD，提取侧按元素原始字节严格 GBK 兜底重解出真值
        String name = "张三丰";
        Path source = SampleDicomFiles.writeUndeclaredGbkPatientDicom(tempDir.resolve("gbk.dcm"),
                uid("1"), uid("2"), uid("3"),
                name.getBytes(Charset.forName("GBK")),
                "70岁".getBytes(Charset.forName("GBK")));
        Path ready = tempDir.resolve("gbk.ready");

        DicomProcessingOutput out = processor.parseAndNormalize(source, ready,
                new TreeSet<String>(), profile(false));

        assertTrue(out.isParseSucceeded());
        assertEquals(name, out.getStudyTags().getPatientName(), "PN 兜底重解出真名");
        assertEquals("70岁", out.getStudyTags().getPatientAge(), "AS 兜底重解出中文年龄");
        // 兜底只动 DB 字段口径：成品字节逐位透传（共享 final 根旧链一致契约，同 v3.29）
        assertArrayEquals(Files.readAllBytes(source), Files.readAllBytes(ready));
    }

    @Test
    void gbkFallbackKeepsOriginalWhenBytesNotChinese() throws IOException {
        // 门禁反例：姓名原始字节非合法 GBK（0xFF 非法首字节），重解被 REPORT 拒——
        // 保持缺省解码原值（含 U+FFFD），绝不把猜测值写进字段；同文件 ASCII 年龄
        // 不含 FFFD 不触发兜底，照常取值
        Path source = SampleDicomFiles.writeUndeclaredGbkPatientDicom(tempDir.resolve("bad.dcm"),
                uid("1"), uid("2"), uid("3"),
                new byte[]{'A', (byte) 0xFF}, "70".getBytes(Charset.forName("US-ASCII")));

        DicomProcessingOutput out = processor.parseAndNormalize(source,
                tempDir.resolve("bad.ready"), new TreeSet<String>(), profile(false));

        assertTrue(out.isParseSucceeded());
        assertTrue(out.getStudyTags().getPatientName().indexOf('�') >= 0,
                "解不动保持原值（缺省解码的 U+FFFD 残值原样）");
        assertEquals("70", out.getStudyTags().getPatientAge(), "无 FFFD 的 ASCII 值不受兜底影响");
    }

    @Test
    void declaredUtf8WithEmbeddedReplacementNotReDecodedAsGbk() throws IOException {
        // 声明门禁反例一（v3.66）：声明 ISO_IR 192 且姓名字节是合法 UTF-8、
        // 上游写入时就带了替换字符（张+U+FFFD 的 UTF-8 编码）——按声明解码出
        // 「张�」含 FFFD 触发兜底，但 UTF-8 序列恰好也是合法 GBK 序列，
        // 整串重解会把正确姓氏一并改错（修复前「张�」→「寮狅拷」）——
        // 声明在先，保持原值（正确前缀保留、替换字符可识别）
        byte[] nameRaw = "张�".getBytes(Charset.forName("UTF-8"));
        assertArrayEquals(new byte[]{(byte) 0xe5, (byte) 0xbc, (byte) 0xa0,
                (byte) 0xef, (byte) 0xbf, (byte) 0xbd}, nameRaw);
        Path source = SampleDicomFiles.writeDeclaredCharsetPatientDicom(
                tempDir.resolve("utf8-fffd.dcm"), uid("1"), uid("2"), uid("3"),
                "ISO_IR 192", nameRaw, "70".getBytes(Charset.forName("US-ASCII")));

        DicomProcessingOutput out = processor.parseAndNormalize(source,
                tempDir.resolve("utf8-fffd.ready"), new TreeSet<String>(), profile(false));

        assertTrue(out.isParseSucceeded());
        assertEquals("张�", out.getStudyTags().getPatientName(),
                "声明 UTF-8 不重解：正确姓氏保留、替换残值可识别（不写成猜测汉字）");
        assertEquals("70", out.getStudyTags().getPatientAge());
        // 声明门禁零写面：成品字节逐位透传（共享 final 根旧链一致契约）
        assertArrayEquals(Files.readAllBytes(source), Files.readAllBytes(
                tempDir.resolve("utf8-fffd.ready")));
    }

    @Test
    void declaredUtf8MalformedTailKeepsValidChinesePrefix() throws IOException {
        // 声明门禁反例二（v3.66）：声明 ISO_IR 192、UTF-8 正确前缀（张三）＋
        // 末尾两字节损坏——按声明解码出「张三＋替换残值」，兜底重解会得
        // 「寮犱笁岁」全错（尾损字节 GBK 恰解成「岁」）；声明在先保持原值
        byte[] nameRaw = new byte[]{(byte) 0xe5, (byte) 0xbc, (byte) 0xa0,
                (byte) 0xe4, (byte) 0xb8, (byte) 0x89, (byte) 0xcb, (byte) 0xea};
        Path source = SampleDicomFiles.writeDeclaredCharsetPatientDicom(
                tempDir.resolve("utf8-tail.dcm"), uid("1"), uid("2"), uid("3"),
                "ISO_IR 192", nameRaw, "70".getBytes(Charset.forName("US-ASCII")));

        DicomProcessingOutput out = processor.parseAndNormalize(source,
                tempDir.resolve("utf8-tail.ready"), new TreeSet<String>(), profile(false));

        assertTrue(out.isParseSucceeded());
        assertTrue(out.getStudyTags().getPatientName().startsWith("张三"),
                "正确前缀不得被整串重解改错（修复前变「寮犱笁岁」）");
        assertTrue(out.getStudyTags().getPatientName().indexOf('�') >= 0,
                "替换残值保留（可识别的坏标记，不静默抹成猜测汉字）");
    }

    @Test
    void rewriteOutputPreservesAsciiCsBodyPart() throws IOException {
        // 对照组（同批 B 文件形态）：ASCII 体部值文件与 DB 字段双无损
        byte[] ascii = "CHEST ".getBytes(Charset.forName("US-ASCII"));
        Path source = SampleDicomFiles.writeCsBodyPartDicom(tempDir.resolve("cs2.dcm"),
                uid("1"), uid("2"), uid("3"), ascii, null, null);
        Path ready = tempDir.resolve("cs2.ready");

        DicomProcessingOutput out = processor.parseAndNormalize(source, ready,
                new TreeSet<String>(), profile(true));

        assertTrue(out.isParseSucceeded());
        try (DicomInputStream dis = new DicomInputStream(ready.toFile())) {
            assertArrayEquals(ascii, dis.readDataset(-1, -1).getBytes(Tag.BodyPartExamined));
        }
        assertEquals("CHEST", out.getSeriesTags().getBodyPartExamined());
    }

    @Test
    void writeFailureIsHardError() throws IOException {
        Path source = SampleDicomFiles.writeStandardDicom(tempDir.resolve("a.dcm"),
                uid("1"), uid("2"), uid("3"));
        Path unreachable = tempDir.resolve("no-such-dir").resolve("a.ready");
        assertThrows(DicomValidationException.class, () -> processor.parseAndNormalize(
                source, unreachable, new TreeSet<String>(), profile(false)));
    }

    private String rereadComments(Path file) throws IOException {
        try (DicomInputStream dis = new DicomInputStream(file.toFile())) {
            return dis.readDataset(-1, -1).getString(Tag.ImageComments);
        }
    }
}
