package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 文件分类策略（代码设计 6.5 / 16.1）：dcm、压缩、数字后缀、jpg、未知和忽略规则。
 * 默认识别 = 现网兼容基线；Profile 附件/忽略清单优先。
 */
class FileTypePolicyTest {

    private final FileTypePolicy policy = new FileTypePolicy();

    private HospitalProfile profile() {
        return HospitalProfile.builder().hospitalCode("xxx3").build();
    }

    @Test
    void standardDicomExtensions() {
        assertEquals(FileCategory.STANDARD_DICOM, policy.classify("a.dcm", profile()));
        assertEquals(FileCategory.STANDARD_DICOM, policy.classify("a.DCM", profile()));
        assertEquals(FileCategory.STANDARD_DICOM, policy.classify("路径/中文.dcm", profile()));
    }

    @Test
    void compressedDicomFrozenListPlusLegacyDic() {
        assertEquals(FileCategory.COMPRESSED_DICOM, policy.classify("a.dcm.pk", profile()));
        assertEquals(FileCategory.COMPRESSED_DICOM, policy.classify("a.dic.pk", profile()));
        assertEquals(FileCategory.COMPRESSED_DICOM, policy.classify("a.dic.PK", profile()));
        // 现网兼容：.dic 在旧链路按 zip 流解析
        assertEquals(FileCategory.COMPRESSED_DICOM, policy.classify("a.dic", profile()));
    }

    @Test
    void uppercaseSuffixesClassifyCaseInsensitively() {
        // A04 形态：现网文件名存在大写后缀，旧链路分类大小写宽容，不得归入"其他现网文件"
        assertEquals(FileCategory.COMPRESSED_DICOM, policy.classify("a.DCM.PK", profile()));
        assertEquals(FileCategory.COMPRESSED_DICOM, policy.classify("a.DCM.pk", profile()));
        assertEquals(FileCategory.COMPRESSED_DICOM, policy.classify("a.DIC", profile()));
        assertEquals(FileCategory.COMPRESSED_DICOM, policy.classify("a.Dic.Pk", profile()));
        assertEquals(FileCategory.STANDARD_DICOM, policy.classify("LOCALTEST_00001.DCM", profile()));
    }

    @Test
    void digitSuffixOnlyWithDotSeparator() {
        assertEquals(FileCategory.DIGIT_SUFFIX_DICOM, policy.classify("12345.001", profile()));
        assertEquals(FileCategory.DIGIT_SUFFIX_DICOM, policy.classify("IMG.7", profile()));
        // 无点分隔的纯数字不属数字后缀（现网正则 .*\.\d+$）
        assertEquals(FileCategory.OTHER_CURRENT, policy.classify("12345", profile()));
    }

    @Test
    void jpgAttachmentByDefault() {
        assertEquals(FileCategory.IMAGE_ATTACHMENT, policy.classify("w.jpg", profile()));
        assertEquals(FileCategory.IMAGE_ATTACHMENT, policy.classify("w.JPG", profile()));
    }

    @Test
    void profileCanExtendAttachments() {
        HospitalProfile pngProfile = HospitalProfile.builder()
                .hospitalCode("xxx3")
                .attachmentExtensions(Arrays.asList("jpg", "png"))
                .build();
        assertEquals(FileCategory.IMAGE_ATTACHMENT, policy.classify("w.png", pngProfile));
        // 覆盖后 jpg 仍在清单内（显式列出）
        assertEquals(FileCategory.IMAGE_ATTACHMENT, policy.classify("w.jpg", pngProfile));
    }

    @Test
    void ignoredExtensionSkipsEverything() {
        HospitalProfile p = HospitalProfile.builder()
                .hospitalCode("xxx3")
                .ignoredExtensions(Collections.singletonList("tmp"))
                .build();
        assertEquals(FileCategory.IGNORED, policy.classify("partial.dcm.tmp", p));
        assertEquals(FileCategory.IGNORED, policy.classify("x.TMP", p));
    }

    @Test
    void unknownTypesStayCurrentNotSilentlyDropped() {
        // 6.5：不得因“不认识后缀”静默丢文件——下载并记录
        assertEquals(FileCategory.OTHER_CURRENT, policy.classify("readme.txt", profile()));
        assertEquals(FileCategory.OTHER_CURRENT, policy.classify("scan.png", profile()));
        assertEquals(FileCategory.OTHER_CURRENT, policy.classify("noext", profile()));
        assertEquals(FileCategory.OTHER_CURRENT, policy.classify(null, profile()));
        assertEquals(FileCategory.OTHER_CURRENT, policy.classify("", profile()));
    }
}
