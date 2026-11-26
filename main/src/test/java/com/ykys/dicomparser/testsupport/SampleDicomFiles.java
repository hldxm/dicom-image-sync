package com.ykys.dicomparser.testsupport;

import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 去标识合成 DICOM 样本工厂（代码设计 16.2：真实兼容格式使用去标识样本）。
 * 全部字段为合成值——不含任何真实患者数据；UID 用固定测试前缀 1.2.826.0.1.3680043.9
 * （测试专用 OID 段），中文文本仅用于字符集路径验证。
 */
public final class SampleDicomFiles {

    /** 测试专用 OID 前缀（非任何真实机构分配段） */
    public static final String TEST_UID_ROOT = "1.2.826.0.1.3680043.9";

    public static final String SOP_CLASS_UID = UID.SecondaryCaptureImageStorage;

    private SampleDicomFiles() {
    }

    public static Attributes minimalDataset(String studyUid, String seriesUid, String sopUid) {
        Attributes attrs = new Attributes();
        attrs.setString(Tag.SOPClassUID, VR.UI, SOP_CLASS_UID);
        if (sopUid != null) {
            attrs.setString(Tag.SOPInstanceUID, VR.UI, sopUid);
        }
        attrs.setString(Tag.StudyInstanceUID, VR.UI, studyUid);
        attrs.setString(Tag.SeriesInstanceUID, VR.UI, seriesUid);
        attrs.setString(Tag.Modality, VR.CS, "OT");
        attrs.setInt(Tag.InstanceNumber, VR.IS, 7);
        attrs.setInt(Tag.Rows, VR.US, 8);
        attrs.setInt(Tag.Columns, VR.US, 6);
        attrs.setInt(Tag.BitsAllocated, VR.US, 8);
        attrs.setInt(Tag.BitsStored, VR.US, 8);
        attrs.setString(Tag.ImageOrientation, VR.DS, "1\\0\\0\\0\\1\\0");
        attrs.setString(Tag.ImagePosition, VR.DS, "0\\0\\0");
        attrs.setString(Tag.PatientOrientation, VR.CS, "A\\P");
        attrs.setString(Tag.ImageType, VR.CS, "DERIVED\\PRIMARY");
        attrs.setString(Tag.AcquisitionNumber, VR.IS, "1");
        attrs.setString(Tag.AcquisitionTime, VR.TM, "010203");
        attrs.setString(Tag.ImageComments, VR.LO, "synthetic-test-comment");
        return attrs;
    }

    /** 写带 Part10 前导与 FileMeta 的标准 DICOM 文件 */
    public static byte[] standardDicomBytes(String studyUid, String seriesUid, String sopUid)
            throws IOException {
        Attributes attrs = minimalDataset(studyUid, seriesUid, sopUid);
        return serialize(attrs, fileMeta(sopUid));
    }

    public static Path writeStandardDicom(Path file, String studyUid, String seriesUid,
                                          String sopUid) throws IOException {
        Files.write(file, standardDicomBytes(studyUid, seriesUid, sopUid));
        return file;
    }

    /** 写已声明 (0008,0005) 的样本（“已声明字符集不得被 Profile 默认值覆盖”用例） */
    public static Path writeDeclaredCharsetDicom(Path file, String studyUid, String seriesUid,
                                                 String sopUid, String charset)
            throws IOException {
        Attributes attrs = minimalDataset(studyUid, seriesUid, sopUid);
        attrs.setString(Tag.SpecificCharacterSet, VR.CS, charset);
        Files.write(file, serialize(attrs, fileMeta(sopUid)));
        return file;
    }

    /**
     * 写“GBK 字节但未声明 (0008,0005)”的历史遗留样本：字符串以原始字节注入
     * （dcm4che 惰性按当前字符集解码），复刻现网 System.setProperty 黑客所针对的文件形态。
     */
    public static Path writeUndeclaredGbkDicom(Path file, String studyUid, String seriesUid,
                                               String sopUid, String chineseComment)
            throws IOException {
        Attributes attrs = minimalDataset(studyUid, seriesUid, sopUid);
        attrs.setBytes(Tag.ImageComments, VR.LO,
                chineseComment.getBytes(Charset.forName("GBK")));
        Files.write(file, serialize(attrs, fileMeta(sopUid)));
        return file;
    }

    /**
     * 写 CS 体部字段携带原始字节的样本（20260922 跨链字节分歧回归）：
     * 生产真形态=已声明 (0008,0005) 且 (0018,0015) VR=CS 装非 ASCII（GBK 中文）字节——
     * DICOM 标准规定 CS 只准 ASCII，dcm4che 对 CS 一律按 ASCII 解码（不随声明字符集）。
     * institutionNameRaw 可选注入同字符集下的 LO 原始字节（合法中文对照组，
     * 验证 CS 解码残值守卫不影响正常字符串字段按声明字符集解出中文）。
     */
    public static Path writeCsBodyPartDicom(Path file, String studyUid, String seriesUid,
                                            String sopUid, byte[] bodyPartRaw,
                                            String declaredCharset, byte[] institutionNameRaw)
            throws IOException {
        Attributes attrs = minimalDataset(studyUid, seriesUid, sopUid);
        attrs.setBytes(Tag.BodyPartExamined, VR.CS, bodyPartRaw);
        if (declaredCharset != null) {
            attrs.setString(Tag.SpecificCharacterSet, VR.CS, declaredCharset);
        }
        if (institutionNameRaw != null) {
            attrs.setBytes(Tag.InstitutionName, VR.LO, institutionNameRaw);
        }
        Files.write(file, serialize(attrs, fileMeta(sopUid)));
        return file;
    }

    /**
     * 写「患者姓名/年龄 GBK 原始字节且未声明 (0008,0005)」的工作站样本
     * （xxx5 彩超 ZLSOFT 实见形态：PN 三字名 6 字节、AS「70岁」＝37 30 CB EA）：
     * 字符串以原始字节注入，dcm4che 按缺省字符集解码高字节全变 U+FFFD，
     * 驱动提取侧 GBK 兜底重解路径。
     */
    public static Path writeUndeclaredGbkPatientDicom(Path file, String studyUid, String seriesUid,
                                                      String sopUid, byte[] nameRaw, byte[] ageRaw)
            throws IOException {
        Attributes attrs = minimalDataset(studyUid, seriesUid, sopUid);
        attrs.setBytes(Tag.PatientName, VR.PN, nameRaw);
        attrs.setBytes(Tag.PatientAge, VR.AS, ageRaw);
        Files.write(file, serialize(attrs, fileMeta(sopUid)));
        return file;
    }

    /**
     * 写「患者姓名/年龄原始字节＋显式声明 (0008,0005)」样本：声明与 GBK 冲突
     * （ISO_IR 192＝UTF-8）时上游已含 U+FFFD 或局部损坏的 UTF-8 姓名按声明
     * 解码出替换残值——兜底必须放弃重解保持原值，不得整串 GBK 改错（v3.66
     * 声明门禁反例）。
     */
    public static Path writeDeclaredCharsetPatientDicom(Path file, String studyUid,
                                                         String seriesUid, String sopUid,
                                                         String declaredCharset,
                                                         byte[] nameRaw, byte[] ageRaw)
            throws IOException {
        Attributes attrs = minimalDataset(studyUid, seriesUid, sopUid);
        attrs.setString(Tag.SpecificCharacterSet, VR.CS, declaredCharset);
        attrs.setBytes(Tag.PatientName, VR.PN, nameRaw);
        attrs.setBytes(Tag.PatientAge, VR.AS, ageRaw);
        Files.write(file, serialize(attrs, fileMeta(sopUid)));
        return file;
    }

    /** 把 DICOM 字节包成单 entry ZIP（.dcm.pk 形态） */
    public static byte[] zipWrapped(byte[] dicomBytes, String entryName) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            ZipEntry entry = new ZipEntry(entryName);
            zos.putNextEntry(entry);
            zos.write(dicomBytes);
            zos.closeEntry();
        }
        return bos.toByteArray();
    }

    public static Path writeZipDicom(Path file, String studyUid, String seriesUid, String sopUid)
            throws IOException {
        Files.write(file, zipWrapped(standardDicomBytes(studyUid, seriesUid, sopUid), "1.dcm"));
        return file;
    }

    /** 极小 JPG 头字节（不进入 DICOM 解析，仅分类用） */
    public static byte[] jpgBytes() {
        return new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0, 0x00, 0x10,
                'J', 'F', 'I', 'F', 0x00, 0x01, (byte) 0xe0, (byte) 0xd9};
    }

    private static byte[] serialize(Attributes attrs, org.dcm4che3.data.Attributes fileMeta)
            throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        // 3.3.8 无单参 OutputStream 构造器；显式 VR LE 起写，
        // writeDataset 按 FileMeta 的 TSUID 切换数据集编码（与现网 File 构造器行为一致）
        try (DicomOutputStream dos = new DicomOutputStream(bos, UID.ExplicitVRLittleEndian)) {
            dos.writeDataset(fileMeta, attrs);
        }
        return bos.toByteArray();
    }

    /** 手工构建 File Meta（createFileMetaInformation 对空 SOP UID 会 NPE，-22 候选需要空值形态） */
    private static Attributes fileMeta(String sopUid) {
        Attributes fmi = new Attributes();
        fmi.setString(Tag.MediaStorageSOPClassUID, VR.UI, SOP_CLASS_UID);
        fmi.setString(Tag.MediaStorageSOPInstanceUID, VR.UI, sopUid == null ? "" : sopUid);
        fmi.setString(Tag.TransferSyntaxUID, VR.UI, UID.ImplicitVRLittleEndian);
        return fmi;
    }
}
