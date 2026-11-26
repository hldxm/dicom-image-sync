package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * 文件分类策略（代码设计 6.5）。识别默认 = 现网兼容基线：
 * 压缩 .dcm.pk/.dic.pk/.dic.PK 与现网 .dic 兼容口径；标准 .dcm/.DCM；
 * 附件 .jpg（Profile 可增补）；数字后缀 .*\.\d+；其余 = 其他现网文件
 * （下载并记录，不解析，绝不因“不认识后缀”静默丢文件）；
 * Profile 忽略清单命中 = 明确忽略（不下载不记录）。
 */
@Component
public class FileTypePolicy {

    private static final String DIGIT_SUFFIX_PATTERN = ".*\\.\\d+$";

    public FileCategory classify(String sourceFileName, HospitalProfile profile) {
        if (sourceFileName == null || sourceFileName.isEmpty()) {
            return FileCategory.OTHER_CURRENT;
        }
        String lower = sourceFileName.toLowerCase(Locale.ROOT);

        if (profile != null && profile.getIgnoredExtensions() != null) {
            for (String ext : profile.getIgnoredExtensions()) {
                String normalized = ext == null ? "" : ext.toLowerCase(Locale.ROOT).replace(".", "");
                if (!normalized.isEmpty() && lower.endsWith("." + normalized)) {
                    return FileCategory.IGNORED;
                }
            }
        }

        // 6.5 冻结清单 .dcm.pk/.dic.pk/.dic.PK + 现网 .dic 兼容口径（旧链路按 zip 流解析）；
        // 后缀比较统一走小写（现网文件名存在 .DCM/.DCM.PK 等大写形态）
        if (lower.endsWith(".dcm.pk") || lower.endsWith(".dic.pk")
                || lower.endsWith(".dic")) {
            return FileCategory.COMPRESSED_DICOM;
        }
        if (lower.endsWith(".dcm")) {
            return FileCategory.STANDARD_DICOM;
        }
        if (profile != null && profile.getAttachmentExtensions() != null) {
            for (String ext : profile.getAttachmentExtensions()) {
                String normalized = ext == null ? "" : ext.toLowerCase(Locale.ROOT).replace(".", "");
                if (!normalized.isEmpty() && lower.endsWith("." + normalized)) {
                    return FileCategory.IMAGE_ATTACHMENT;
                }
            }
        }
        if (sourceFileName.matches(DIGIT_SUFFIX_PATTERN)) {
            return FileCategory.DIGIT_SUFFIX_DICOM;
        }
        return FileCategory.OTHER_CURRENT;
    }
}
