package com.ykys.dicomparser.adapter.dicom;

import com.ykys.dicomparser.common.DicomValidationException;
import com.ykys.dicomparser.config.SyncDicomProperties;
import lombok.Value;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.springframework.stereotype.Component;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * DICOM 解码器（代码设计 2.2 / 6.8.1-3）。
 * 基于内容识别（ZIP 魔数 / DICM 前导），不只看扩展名；
 * 压缩处理受 entry 数量、单 entry 展开大小、压缩比硬上限约束；
 * 禁止 Zip Slip——entry 名称含穿越成分即整文件拒绝（输出路径本就不取自 entry 名，
 * 此校验是纵深防御）。解析失败（坏文件）以 IOException 交给调用方记“解析失败”，
 * 超限与 Zip Slip 抛 DicomValidationException 属确定性硬失败。
 */
@Component
public class DicomDecoder {

    private final SyncDicomProperties properties;

    public DicomDecoder(SyncDicomProperties properties) {
        this.properties = properties;
    }

    @Value
    public static class DecodedDicom {
        Attributes dataset;
        Attributes fileMetaInformation;
        boolean zipWrapped;
        String entryName;
    }

    /** 内容嗅探：ZIP 本地文件头 PK\x03\x04 */
    public boolean looksLikeZip(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] magic = new byte[4];
            int read = in.read(magic);
            return read >= 2 && (magic[0] & 0xff) == 'P' && (magic[1] & 0xff) == 'K'
                    && read >= 4 && (magic[2] & 0xff) == 0x03 && (magic[3] & 0xff) == 0x04;
        }
    }

    /** 内容嗅探：128 字节前导后的 DICM */
    public boolean looksLikePart10(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] skipped = new byte[128];
            int skippedRead = 0;
            while (skippedRead < 128) {
                int n = in.read(skipped, skippedRead, 128 - skippedRead);
                if (n < 0) {
                    return false;
                }
                skippedRead += n;
            }
            byte[] magic = new byte[4];
            int read = 0;
            while (read < 4) {
                int n = in.read(magic, read, 4 - read);
                if (n < 0) {
                    return false;
                }
                read += n;
            }
            return magic[0] == 'D' && magic[1] == 'I' && magic[2] == 'C' && magic[3] == 'M';
        }
    }

    /**
     * 解码：ZIP 内容走受限解压，其余按 DICOM 流读取（兼容无前导数据集）。
     *
     * @throws IOException               坏文件/读取失败（解析失败语义，保持 0）
     * @throws DicomValidationException  超限或 Zip Slip（确定性硬失败）
     */
    public DecodedDicom decode(Path file) throws IOException {
        return decode(file, false);
    }

    /**
     * 头段解码（2026-09-30 变换孪生证据批）：与 decode() 同款嗅探与 ZIP
     * 安全门禁，但数据集只读到 PixelData (7FE0,0010) 前停——(0020,000E)
     * SeriesInstanceUID 恒在其前，头段信息齐备而无需进像素数据（大文件
     * 证据核验的轻量路径）。无 PixelData 的文件读到 EOF，等价全读无害。
     */
    public DecodedDicom decodeHeader(Path file) throws IOException {
        return decode(file, true);
    }

    private DecodedDicom decode(Path file, boolean headerOnly) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("源文件不存在或不是普通文件: " + file);
        }
        if (looksLikeZip(file)) {
            return decodeZip(file, headerOnly);
        }
        return decodePlain(file, headerOnly);
    }

    private DecodedDicom decodePlain(Path file, boolean headerOnly) throws IOException {
        // 嗅探失败时 DicomInputStream 构造器会抛出——底层流必须由本方法持有，
        // 否则 try-with-resources 接管不到已打开的句柄（Windows 上泄漏）
        try (InputStream fin = Files.newInputStream(file);
             BufferedInputStream bin = new BufferedInputStream(fin, 64 * 1024);
             DicomInputStream dis = new DicomInputStream(bin)) {
            Attributes dataset = headerOnly
                    ? dis.readDataset(-1, Tag.PixelData) : dis.readDataset(-1, -1);
            return new DecodedDicom(dataset, dis.getFileMetaInformation(), false, null);
        }
    }

    private DecodedDicom decodeZip(Path file, boolean headerOnly) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            int dataEntries = 0;
            ZipEntry first = null;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                dataEntries++;
                if (dataEntries == 1) {
                    first = entry;
                }
            }
            if (dataEntries == 0) {
                throw new IOException("ZIP 文件为空: " + file);
            }
            if (dataEntries > properties.getMaxZipEntries()) {
                throw new DicomValidationException("压缩包 entry 数超上限: " + dataEntries
                        + " > " + properties.getMaxZipEntries() + " (" + file + ")");
            }
            validateEntryName(first, file);
            long declaredSize = first.getSize();
            if (declaredSize > properties.getMaxZipEntryBytes()) {
                throw new DicomValidationException("压缩包单 entry 展开超上限: " + declaredSize
                        + " > " + properties.getMaxZipEntryBytes() + " (" + file + ")");
            }
            long compressed = first.getCompressedSize();
            if (declaredSize > 0 && compressed > 0
                    && compressed >= properties.getRatioCheckMinCompressedBytes()
                    && declaredSize / compressed > properties.getMaxCompressionRatio()) {
                throw new DicomValidationException("压缩比超上限: " + (declaredSize / compressed)
                        + " > " + properties.getMaxCompressionRatio() + " (" + file + ")");
            }
            try (InputStream raw = zip.getInputStream(first);
                 InputStream bounded = new BoundedInputStream(raw, properties.getMaxZipEntryBytes());
                 DicomInputStream dis = new DicomInputStream(
                         new BufferedInputStream(bounded, 64 * 1024))) {
                Attributes dataset = headerOnly
                        ? dis.readDataset(-1, Tag.PixelData) : dis.readDataset(-1, -1);
                return new DecodedDicom(dataset, dis.getFileMetaInformation(), true, first.getName());
            }
        }
    }

    /** Zip Slip 纵深防御（6.8.3）：entry 名不得绝对/回溯/反斜杠 */
    private void validateEntryName(ZipEntry entry, Path file) {
        String name = entry.getName();
        if (name == null || name.isEmpty()) {
            throw new DicomValidationException("压缩包 entry 名为空: " + file);
        }
        if (name.startsWith("/") || name.contains(":") || name.contains("\\")
                || name.startsWith("../") || name.contains("/../") || name.equals("..")) {
            throw new DicomValidationException("压缩包 entry 名含路径穿越成分(Zip Slip): "
                    + name + " (" + file + ")");
        }
    }

    /** 读流期防御：声明大小可伪造，超限即断（声明达标但实际超限时兜底） */
    private static final class BoundedInputStream extends FilterInputStream {

        private final long maxBytes;
        private long read;

        BoundedInputStream(InputStream delegate, long maxBytes) {
            super(delegate);
            this.maxBytes = maxBytes;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                read += n;
                if (read > maxBytes) {
                    throw new DicomValidationException(
                            "压缩包展开过程中超过单 entry 上限: " + maxBytes);
                }
            }
            return n;
        }
    }
}
