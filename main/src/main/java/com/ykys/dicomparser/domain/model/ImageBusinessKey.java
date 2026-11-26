package com.ykys.dicomparser.domain.model;

import lombok.Value;

/**
 * image360 业务键（代码设计 5.5）：两套作用域查询共用一个键对象。
 * DICOM 键 = domain + series + sop；全文件键 = domain + document_path + document_name。
 * 附件（jpg 等）无 SOP UID，sopInstanceUid 为 null，只参与路径作用域。
 * 禁止退回全局 SOP UID 查询/删除。
 */
@Value
public class ImageBusinessKey {

    String domainId;

    String seriesInstanceUid;

    /** 附件为 null；DICOM 必填 */
    String sopInstanceUid;

    String documentPath;

    String documentName;

    public boolean hasCompleteIdentity() {
        return domainId != null && !domainId.trim().isEmpty()
                && seriesInstanceUid != null && !seriesInstanceUid.trim().isEmpty()
                && documentPath != null && !documentPath.trim().isEmpty()
                && documentName != null && !documentName.trim().isEmpty();
    }
}
