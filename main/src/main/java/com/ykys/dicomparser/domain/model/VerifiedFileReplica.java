package com.ykys.dicomparser.domain.model;

import lombok.Data;
import java.time.LocalDateTime;

/** Previously published physical source path plus its canonical local file. */
@Data
public class VerifiedFileReplica {
    private String remotePath;
    private Long fileSize;
    private LocalDateTime sourceMtime;
    private String finalPath;
    private String sha256;
}
