package com.ykys.dicomparser.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 台账锚点行（切换水印 W1）：单院 max(id) 与 max(registered_at)。
 */
@Data
public class SyncJobAnchorDTO {

    private Long maxJobId;

    private LocalDateTime maxRegisteredAt;
}
