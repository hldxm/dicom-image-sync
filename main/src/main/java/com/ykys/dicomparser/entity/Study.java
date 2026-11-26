package com.ykys.dicomparser.entity;

import lombok.Data;

import java.util.Date;

/**
 * @author zzx
 * @date 2024/10/17 11:39
 */
@Data
public class Study {
    /** ID */
    private Integer commonStudyId;
    /** 医院ID */
    private Integer hospitalId;
    /** 患者ID */
    private String patientId;
    /** 姓名 */
    private String patientName;
    /** 生日 */
    private Date patientBirthDate;
    /** 性别 */
    private String patientSex;
    /** 年龄 */
    private String patientAge;
    /** 检查UID */
    private String studyInstanceUid;
    /** 检查日期 */
    private Date studyDate;
    /** 检查时间 */
    private String studyTime = "";
    /** 检查单号 */
    private String accessionNumber;
    /** 技师姓名 */
    private String referringPhysiciansName;
    /** 检查描述 */
    private String studyDescription;
    /** 检查ID */
    private String studyId;
    /** 检查状态 */
    private Integer status;
    /** 最近一次状态改变时间 */
    private Date lastStatusChangeTime;
    /** 最近一次接收文件时间 */
    private Date lastImageReceivedTime;
    /** 备注 */
    private String comments;
}
