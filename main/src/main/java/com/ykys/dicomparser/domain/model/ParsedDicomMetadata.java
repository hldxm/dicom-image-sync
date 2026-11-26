package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.util.Date;

/**
 * 解析出的 DICOM 元数据（代码设计 5.4 / 6.8.5）。
 * 字段清单复刻现网 image360 写入口径（DicomParseTaskV3Async 1086-1108 行）：
 * seriesInstanceUid 携带文件内实际值，入库时按 DWD 归属规则由调用方决定，
 * 不在处理器内猜测（6.8.7）。所有字段可空——缺失时沿用现网默认（如高度宽度 0）。
 */
@Value
public class ParsedDicomMetadata {

    String studyInstanceUid;
    String seriesInstanceUid;
    String sopInstanceUid;
    String sopClassUid;

    Integer instanceNumber;
    String patientOrientation;
    String imageType;
    Date instanceCreationDate;
    String instanceCreationTime;
    String acquisitionNumber;
    Date acquisitionDate;
    String acquisitionTime;
    String imageComments;
    String imagePosition;
    String modality;
    Integer imageHeight;   // Rows
    Integer imageWidth;    // Columns
    Integer bitsAllocated;
    Integer bitsStored;
    String imageOrientation;

    /** (0008,0005) 原值；用于字符集审计与本地规范化记录 */
    String specificCharacterSet;
}
