package com.ykys.dicomparser.entity;

import lombok.Data;

import java.util.Date;

/**
 * @author zzx
 * @date 2024/10/17 11:10
 */
@Data
public class Image {
    /** ID */
    private Integer commonImageId;
    /** 序列ID */
    private Integer commonSeriesId;
    /** 序列UID */
    private String seriesInstanceUid;
    /** 影像序号 */
    private Integer instanceNumber;
    /** 影像UID */
    private String sopInstanceUid;
    /** 患者朝向 */
    private String patientOrientation;
    /** 影像类型 */
    private String imageType;
    /** 生成日期 */
    private Date instanceCreationDate;
    /** 生成时间 */
    private String instanceCreationTime;
    /** 获取序号 */
    private String acquisitionNumber;
    /** 获取日期 */
    private Date acquisitionDate;
    /** 获取时间 */
    private String acquisitionTime;
    /** 获取时间 */
    private String acquisitionDatetime;
    /** 影像备注 */
    private String imageComments;
    /** 存储ID */
    private Integer storageId;
    /** 文件路径 */
    private String documentPath;
    /** 文件名 */
    private String documentName;
    /** 摄像位置 */
    private String imagePosition;
    /** 接收时间 */
    private Date receiveTime;
    /** 影像设备 */
    private String modality;
    /** SOP UID */
    private String sopClassUid;
    /** 影像高度 */
    private Integer imageHeight;
    /** 影像宽度 */
    private Integer imageWidth;
    /** 数据为分配 */
    private Integer bitsAllocated;
    /** 数据位使用 */
    private Integer bitsStored;
    /** 状态标识 */
    private Integer status;
    /** 备注 */
    private String comments;
    /** 最近一次状态改变时间 */
    private Date lastStatusChangeDate;
    /** 文件MD5 */
    private String fileMd5;
    private Integer frameNum;
    /** 是否关键影像 */
    private Integer keyImage;
    /** 病人方位 */
    private String imageOrientation;
    /** 压缩标识 */
    private Integer compressFlag;
}
