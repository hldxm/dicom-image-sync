package com.ykys.dicomparser.dto;

import lombok.Data;

/**
 * sync_job 单行状态视图：CAS 0 行后的重查载体（代码设计 8.2）。
 * claimToken 用于排查"状态未变但令牌被接管"（CLAIM_LOST）现场。
 */
@Data
public class SyncJobStateDTO {

    private String state;

    private String claimToken;
}
