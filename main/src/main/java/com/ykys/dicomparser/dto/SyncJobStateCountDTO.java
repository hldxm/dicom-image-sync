package com.ykys.dicomparser.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 台账状态截面行（切换水印 W2）：state → 计数 + 最老 first_seen_at。
 * MyBatis 映射载体，仓储层转为 port 值对象。
 */
@Data
public class SyncJobStateCountDTO {

    private String state;

    private Long cnt;

    private LocalDateTime oldestFirstSeenAt;
}
