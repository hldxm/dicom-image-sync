package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * DICOM UID 门禁（代码设计 6.8.6-8，v6）。只产出违例清单供调用方判定与告警，
 * 不投影状态：SOP UID 为空的 UNPARSEABLE(SOP_EMPTY) 投影、归属冲突保持观察
 * 均由调用方按 9.2 失败矩阵执行。
 * v6 变化：无 DWD 候选集——Series 归属由文件内实际 UID 判定（6.3），
 * 台账已绑 Study UID 作为一致性锚（首绑前 expected 为 null，跳过比对，
 * 首绑由编排在 processAll 后执行）。
 */
@Component
public class DicomValidationPolicy {

    public List<String> validate(ParsedDicomMetadata metadata,
                                 String expectedStudyInstanceUid) {
        List<String> violations = new ArrayList<>();
        if (metadata == null) {
            violations.add("元数据缺失");
            return violations;
        }
        if (isBlank(metadata.getStudyInstanceUid())) {
            violations.add("文件内 Study UID 为空");
        } else if (expectedStudyInstanceUid != null
                && !metadata.getStudyInstanceUid().equals(expectedStudyInstanceUid)) {
            violations.add("Study UID 不匹配当前检查: 文件=" + metadata.getStudyInstanceUid()
                    + " 检查=" + expectedStudyInstanceUid);
        }
        if (isBlank(metadata.getSeriesInstanceUid())) {
            violations.add("文件内 Series UID 为空");
        } else if (!SeriesUidRule.isValid(metadata.getSeriesInstanceUid())) {
            // 长度非法与空同属确定性非法（SERIES_UID_INVALID→UNPARSEABLE），
            // 不能只靠注册段防御兜底（PR-V6c，测试集 C04：门禁缺长度时
            // 非法 UID 发布进 image360 后才被拦，注册段无限等待）
            violations.add("文件内 Series UID 长度非法: "
                    + metadata.getSeriesInstanceUid().length() + " 字符");
        }
        if (isBlank(metadata.getSopInstanceUid())) {
            // 6.8.8：文件可正常读取且确认 UID 为空 → -22 候选（v6 UNPARSEABLE/SOP_EMPTY）
            violations.add("SOP UID 为空(-22 候选)");
        }
        return violations;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
