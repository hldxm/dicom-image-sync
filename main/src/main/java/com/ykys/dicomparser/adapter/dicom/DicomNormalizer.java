package com.ykys.dicomparser.adapter.dicom;

import com.ykys.dicomparser.common.DicomValidationException;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomOutputStream;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * DICOM 规范化输出（代码设计 2.2 / 6.8）。
 * 字符集只做单文件局部处理：数据集缺失 (0008,0005) 且医院 Profile 配置了
 * 默认字符集时补写该元素——dcm4che 惰性按当前字符集解码/编码，
 * 因此必须在 getString 之前补写。绝不修改 JVM 全局 System.setProperty
 * ("dcm4che.charset")：并发检查会互相影响（6.8 明令禁止）。
 */
@Component
public class DicomNormalizer {

    /**
     * 数据集缺失字符集声明时按 Profile 补写。
     * dcm4che 字符串元素在第一次 getString 时按当时的 (0008,0005) 解码并固化——
     * 因此本方法必须是解析之后对数据集的第一次字符串访问（探针验证），
     * 任何先行的 getString 都会把错误解码永久烙进元素。
     *
     * @return 补写的字符集；未补写返回 null
     */
    public String ensureCharset(Attributes dataset, HospitalProfile profile) {
        if (dataset == null || profile == null || profile.getDefaultDicomCharset() == null) {
            return null;
        }
        String declared = dataset.getString(Tag.SpecificCharacterSet);
        if (declared != null && !declared.trim().isEmpty()) {
            return null;
        }
        dataset.setString(Tag.SpecificCharacterSet, VR.CS, profile.getDefaultDicomCharset());
        return profile.getDefaultDicomCharset();
    }

    /** 重写为规范化 DICOM 成品（现网“转换服务器上的文件”语义） */
    public void writeNormalized(Attributes dataset, Attributes fileMeta, Path readyFile) {
        try (DicomOutputStream dos = new DicomOutputStream(readyFile.toFile())) {
            dos.writeDataset(fileMeta, dataset);
        } catch (IOException e) {
            throw new DicomValidationException("规范化成品写出失败: " + readyFile, e);
        }
    }

    /** 字节原样拷贝（非重写医院的现网语义：下载字节即最终字节） */
    public void copyVerbatim(Path source, Path readyFile) {
        try {
            Files.copy(source, readyFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new DicomValidationException("规范化成品拷贝失败: " + source + " -> " + readyFile, e);
        }
    }
}
