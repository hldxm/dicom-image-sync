package com.ykys.dicomparser.dto;

import lombok.Data;

/**
 * 请求根配对行（扫描批查，2026-09-28 外审 SIX-1 收口）：每个请求根一条
 * 点查形态的等值查询（UNION ALL 融合），requested_root = 调用方传入的
 * 请求拼写原样回显，job_id = 数据库按列排序规则判等命中的行；无行 =
 * 该请求根无等值行（未知键），不出现在配对结果里。
 */
@Data
public class SyncJobRootPairDTO {

    private String requestedRoot;

    private Long jobId;
}
