package com.ykys.dicomparser.domain.model;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 分块扫描的块状态行（sync_scan_chunk，v6.1）。
 * 块 = 发现根下第 chunkDepth 层目录；块级跳过/和解/劈分判断全部以
 * last_success_at 与 status 为准，不再依赖院级水位字典序（无补零月份
 * "9" &gt; "10" 的字典序错位由块表消除）。
 */
@Data
public class ScanChunk {

    /** 正常在册（含从未成功与已成功——差别在 last_success_at） */
    public static final String STATUS_PENDING = "PENDING";

    /** 已劈分：子目录成新块，本块不再扫描（枚举见 SPLIT 即下钻） */
    public static final String STATUS_SPLIT = "SPLIT";

    /** 终态失败：检查层单块仍超限，等待人工介入（无 DELETE 权限，运维 UPDATE 复位） */
    public static final String STATUS_FAILED = "FAILED";

    private Long id;

    private String hospitalCode;

    /** 相对发现根、无前后斜杠（如 CC/2026/09） */
    private String chunkPath;

    /** 块目录在发现根下的层数（1 起） */
    private Integer chunkDepth;

    private String status;

    /** 最近一次成功扫描的条目数（下一轮预算估算用） */
    private Integer entryCount;

    private LocalDateTime lastScanAt;

    private LocalDateTime lastSuccessAt;

    private Integer failCount;

    public boolean isSplit() {
        return STATUS_SPLIT.equals(status);
    }

    public boolean isFailed() {
        return STATUS_FAILED.equals(status);
    }
}
