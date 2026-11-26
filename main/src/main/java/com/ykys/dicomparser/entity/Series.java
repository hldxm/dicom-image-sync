package com.ykys.dicomparser.entity;

import lombok.Data;

import java.util.Date;

/**
 * @author zzx
 * @date 2024/10/17 11:26
 */
@Data
public class Series {
    /**  */
    private Integer commonSeriesId;
    private Integer commonStudyId;
    private String studyInstanceUid;
    private String seriesInstanceUid;
    private String modality;
    private String seriesNumber;
    private Date seriesDate;
    private String seriesTime;
    private String performingPhysiciansName;
    private String seriesDescription;
    private String patientPosition;
    private String protocolName;
    private String operatorsName;
    private String bodyPartExamined;
    private String laterality;
    private String callingAeTitle;
    private Integer storageId;
    private String thumbPath;
    private String thumbFilename;
    private String comments;
    private String slicesPacing;
    private String institutionName;
    private Integer status;
    private Integer thumbStatus;
}
