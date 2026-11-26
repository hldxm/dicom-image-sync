package com.ykys.dicomparser.domain.model;

/**
 * 文件分类（代码设计 6.5 文件分类策略）。
 * 一期以现网行为为默认兼容基线；识别默认值在 FileTypePolicy，
 * 医院 Profile 可显式配置附件扩展名与忽略清单。
 * 仅用于分支、日志和指标，不能直接投影成新的 dcm_parse_status（4.3）。
 */
public enum FileCategory {

    /** 标准 DICOM（.dcm/.DCM） */
    STANDARD_DICOM(true, true),

    /** 压缩 DICOM（.dcm.pk/.dic.pk/.dic.PK，含现网 .dic 兼容口径） */
    COMPRESSED_DICOM(true, true),

    /** 数字后缀 DICOM（.*\.\d+，最终名称补 .dcm） */
    DIGIT_SUFFIX_DICOM(true, true),

    /** 图片附件（.jpg；其他格式待现场确认后由 Profile 增补） */
    IMAGE_ATTACHMENT(false, true),

    /** 其他现网文件：下载并按冻结契约记录，不解析 */
    OTHER_CURRENT(false, true),

    /** Profile 明确忽略：不下载、不记录、不参与门禁 */
    IGNORED(false, false);

    private final boolean dicomParseable;
    private final boolean participatesInStatus2Gate;

    FileCategory(boolean dicomParseable, boolean participatesInStatus2Gate) {
        this.dicomParseable = dicomParseable;
        this.participatesInStatus2Gate = participatesInStatus2Gate;
    }

    /** 是否进入 DICOM 解析（6.5 表：仅三个 DICOM 类别为“是”） */
    public boolean isDicomParseable() {
        return dicomParseable;
    }

    /** 是否参与状态 2 门禁（6.5 表：除“明确忽略”外均为“是”） */
    public boolean participatesInStatus2Gate() {
        return participatesInStatus2Gate;
    }
}
