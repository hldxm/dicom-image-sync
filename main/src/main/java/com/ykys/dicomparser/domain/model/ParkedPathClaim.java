package com.ykys.dicomparser.domain.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class ParkedPathClaim {

    private Long jobId;

    private String remotePath;

    private String finalPath;

    /** final_path 的 SHA-256 hex 点查键（仓储层写入前计算，读取侧为空） */
    private String pathKey;

    /** 发布成品字节数；NULL=存量回填行待补证 */
    private Long productSize;

    /** 发布成品 SHA-256 hex；存量回填行为 NULL */
    private String productSha256;
}
