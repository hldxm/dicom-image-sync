package com.ykys.dicomparser.domain.model;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 每院扫描水位与模式（sync_scan_cursor 行视图，代码设计 4.4/8.2）。
 * 水位只条件推进：新路径严格大于现水位才写入，乱序回退一律拒绝（0 行）。
 */
@Data
public class ScanCursor {

    private Long id;

    private String hospitalCode;

    /** INCREMENTAL | FULL（逐院，bootstrap 回填用 FULL） */
    private String scanMode;

    /** 已处理到的最大检查目录路径（字典序） */
    private String watermarkPath;

    /** 与水位路径绑定的最大可信 mtime */
    private LocalDateTime watermarkMtime;

    private LocalDateTime lastScanAt;

    private LocalDateTime lastSuccessAt;
}
