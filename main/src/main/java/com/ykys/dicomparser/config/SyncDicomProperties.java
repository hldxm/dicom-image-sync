package com.ykys.dicomparser.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * DICOM 受限解压配置（代码设计 6.8.2 / 11.2）：
 * 压缩包 entry 数量、单 entry 展开大小、总展开大小与压缩比上限。
 * 默认值宽松于真实医学影像上界，只为拦截压缩炸弹，不约束正常文件。
 */
@Component
@ConfigurationProperties(prefix = "sync.dicom")
public class SyncDicomProperties {

    /** 单个压缩包允许的最大 entry 数（现网压缩包默认只有一个文件） */
    private int maxZipEntries = 1;

    /** 单 entry 展开后最大字节数 */
    private long maxZipEntryBytes = 2L * 1024L * 1024L * 1024L;

    /** 压缩比上限（展开大小 / 压缩大小） */
    private int maxCompressionRatio = 200;

    /**
     * 压缩比检查豁免下限：压缩侧字节数低于该值不参与压缩比判定。
     * 小包（纯头信息的检查压缩后仅数 KB）分母小、比值天然不稳定，
     * 易越过比值上限误伤正常文件；此类包由单 entry 展开上限与读流
     * 兜底按绝对量拦截压缩炸弹，比值防线不参与。
     */
    private long ratioCheckMinCompressedBytes = 64L * 1024L;

    public int getMaxZipEntries() {
        return maxZipEntries;
    }

    public void setMaxZipEntries(int maxZipEntries) {
        this.maxZipEntries = maxZipEntries;
    }

    public long getMaxZipEntryBytes() {
        return maxZipEntryBytes;
    }

    public void setMaxZipEntryBytes(long maxZipEntryBytes) {
        this.maxZipEntryBytes = maxZipEntryBytes;
    }

    public int getMaxCompressionRatio() {
        return maxCompressionRatio;
    }

    public void setMaxCompressionRatio(int maxCompressionRatio) {
        this.maxCompressionRatio = maxCompressionRatio;
    }

    public long getRatioCheckMinCompressedBytes() {
        return ratioCheckMinCompressedBytes;
    }

    public void setRatioCheckMinCompressedBytes(long ratioCheckMinCompressedBytes) {
        this.ratioCheckMinCompressedBytes = ratioCheckMinCompressedBytes;
    }
}
