package com.ykys.dicomparser.domain.model;

import lombok.Data;

/** One logical file; physical replicas live in sync_artifact, scoped by their source job. */
@Data
public class ImageIdentity {
    private Long id;
    private String hospitalCode;
    private String imageKey;
    private String studyUid;
    private String seriesUid;
    private String sopUid;
    private String patientId;
    private Long canonicalJobId;
    private String sha256;
    private Long fileSize;
    private String finalPath;
    private String recordSeriesUid;
    private String sourceDocumentPath;
    private String ftpCode;
    private Integer storageId;
    private boolean published;
}
