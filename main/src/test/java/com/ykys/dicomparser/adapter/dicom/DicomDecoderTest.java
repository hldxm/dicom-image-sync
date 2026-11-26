package com.ykys.dicomparser.adapter.dicom;

import com.ykys.dicomparser.common.DicomValidationException;
import com.ykys.dicomparser.config.SyncDicomProperties;
import com.ykys.dicomparser.testsupport.SampleDicomFiles;
import org.dcm4che3.data.Tag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 受限解压门禁（代码设计 6.8.2-3 / 16.1：坏文件、压缩炸弹、Zip Slip）+
 * 内容识别（6.8.1：不只看扩展名）。
 */
class DicomDecoderTest {

    @TempDir
    Path tempDir;

    private SyncDicomProperties properties;
    private DicomDecoder decoder;

    @BeforeEach
    void setUp() {
        properties = new SyncDicomProperties();
        properties.setMaxZipEntries(1);
        properties.setMaxZipEntryBytes(1024 * 1024);
        properties.setMaxCompressionRatio(100);
        decoder = new DicomDecoder(properties);
    }

    private String uid(String suffix) {
        return SampleDicomFiles.TEST_UID_ROOT + "." + suffix;
    }

    @Test
    void standardDicomDetectedByContent() throws IOException {
        Path file = SampleDicomFiles.writeStandardDicom(tempDir.resolve("a.dcm"),
                uid("1"), uid("2"), uid("3"));
        assertTrue(decoder.looksLikePart10(file));
        assertFalse(decoder.looksLikeZip(file));
        DicomDecoder.DecodedDicom decoded = decoder.decode(file);
        assertEquals(uid("3"), decoded.getDataset().getString(Tag.SOPInstanceUID));
        assertFalse(decoded.isZipWrapped());
    }

    @Test
    void zipContentDecodedRegardlessOfExtension() throws IOException {
        // 内容识别优先：扩展名不是 .pk 但内容是 ZIP → 走受限解压
        Path file = SampleDicomFiles.writeZipDicom(tempDir.resolve("noext"),
                uid("1"), uid("2"), uid("3"));
        assertTrue(decoder.looksLikeZip(file));
        DicomDecoder.DecodedDicom decoded = decoder.decode(file);
        assertEquals(uid("3"), decoded.getDataset().getString(Tag.SOPInstanceUID));
        assertTrue(decoded.isZipWrapped());
        assertEquals("1.dcm", decoded.getEntryName());
    }

    @Test
    void garbageFileFailsAsIOExceptionNotHardError() throws IOException {
        Path file = tempDir.resolve("garbage");
        Files.write(file, new byte[]{'x', 'y'});
        // 坏文件 = 解析失败语义（保持 0），不是确定性硬失败
        assertThrows(IOException.class, () -> decoder.decode(file));
    }

    @Test
    void emptyZipFailsAsIOException() throws IOException {
        Path file = tempDir.resolve("empty.zip");
        try (ZipOutputStream zos = new ZipOutputStream(
                Files.newOutputStream(file))) {
            // 无 entry
        }
        assertThrows(IOException.class, () -> decoder.decode(file));
    }

    @Test
    void zipBombByDeclaredSizeRejected() throws IOException {
        byte[] bigZeros = new byte[2 * 1024 * 1024]; // 展开声明 2MB > 上限 1MB
        Path file = tempDir.resolve("bomb.pk");
        Files.write(file, SampleDicomFiles.zipWrapped(bigZeros, "1.dcm"));
        assertThrows(DicomValidationException.class, () -> decoder.decode(file));
    }

    @Test
    void zipBombByRatioRejected() throws IOException {
        // 512KB 全零（压缩后约 500B）：大小低于单 entry 上限、压缩比超限；
        // 豁免线压到 100B 使本包落在比值判定区内（大包高比值仍拒）
        byte[] zeros = new byte[512 * 1024];
        properties.setMaxCompressionRatio(100);
        properties.setRatioCheckMinCompressedBytes(100L);
        Path file = tempDir.resolve("ratio.pk");
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(raw)) {
            zos.putNextEntry(new ZipEntry("1.dcm"));
            zos.write(zeros);
            zos.closeEntry();
        }
        Files.write(file, raw.toByteArray());
        assertThrows(DicomValidationException.class, () -> decoder.decode(file));
    }

    @Test
    void smallHighRatioZipExemptFromRatioCheck() throws IOException {
        byte[] zeros = new byte[512 * 1024]; // 压缩后约 500B < 64KB 豁免线
        Path file = tempDir.resolve("small-ratio.pk");
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(raw)) {
            zos.putNextEntry(new ZipEntry("1.dcm"));
            zos.write(zeros);
            zos.closeEntry();
        }
        Files.write(file, raw.toByteArray());
        try {
            decoder.decode(file);
        } catch (DicomValidationException e) {
            fail("小包高比值不应再走压缩比防线: " + e.getMessage());
        }
    }

    @Test
    void multipleEntriesRejected() throws IOException {
        byte[] dicom = SampleDicomFiles.standardDicomBytes(uid("1"), uid("2"), uid("3"));
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(raw)) {
            zos.putNextEntry(new ZipEntry("1.dcm"));
            zos.write(dicom);
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("2.dcm"));
            zos.write(dicom);
            zos.closeEntry();
        }
        Path file = tempDir.resolve("two.pk");
        Files.write(file, raw.toByteArray());
        assertThrows(DicomValidationException.class, () -> decoder.decode(file));
    }

    @Test
    void zipSlipEntryNameRejected() throws IOException {
        byte[] dicom = SampleDicomFiles.standardDicomBytes(uid("1"), uid("2"), uid("3"));
        Path file = tempDir.resolve("slip.pk");
        Files.write(file, SampleDicomFiles.zipWrapped(dicom, "../evil.dcm"));
        assertThrows(DicomValidationException.class, () -> decoder.decode(file));
    }

    @Test
    void absoluteOrBackslashEntryNamesRejected() throws IOException {
        byte[] dicom = SampleDicomFiles.standardDicomBytes(uid("1"), uid("2"), uid("3"));
        Files.write(tempDir.resolve("abs.pk"),
                SampleDicomFiles.zipWrapped(dicom, "/etc/passwd"));
        assertThrows(DicomValidationException.class,
                () -> decoder.decode(tempDir.resolve("abs.pk")));

        Files.write(tempDir.resolve("back.pk"),
                SampleDicomFiles.zipWrapped(dicom, "a\\b.dcm"));
        assertThrows(DicomValidationException.class,
                () -> decoder.decode(tempDir.resolve("back.pk")));
    }
}
