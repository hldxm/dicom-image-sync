package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.time.Duration;

/**
 * 单检查下载编排结果（代码设计 6.2）。调度方只看类型决定指标与日志；
 * 令牌/状态已由 LedgerStatusWriter 在编排内落账，结果对象不携带写库职责。
 */
@Value
public class DownloadJobResult {

    public enum Type {
        /** STAGED→PARSED 与 image360 同事务提交成功 */
        COMPLETED,
        /** 确定性业务拒绝（EMPTY_SOURCE / UNPARSEABLE 终态） */
        BUSINESS_REJECTED,
        /** FTP 持续故障确认（FTP_BLOCKED 终态） */
        SOURCE_UNAVAILABLE,
        /** 可重试（观察窗口未到/退避中） */
        RETRYABLE,
        /** 令牌被接管（fencing）：立即停写，不做任何补偿写 */
        CLAIM_LOST
    }

    Type type;

    /** 退避建议（仅 RETRYABLE 有意义；null = 由调度节奏决定） */
    Duration backoff;

    public static DownloadJobResult completed() {
        return new DownloadJobResult(Type.COMPLETED, null);
    }

    public static DownloadJobResult businessRejected() {
        return new DownloadJobResult(Type.BUSINESS_REJECTED, null);
    }

    public static DownloadJobResult sourceUnavailable() {
        return new DownloadJobResult(Type.SOURCE_UNAVAILABLE, null);
    }

    public static DownloadJobResult retryable() {
        return new DownloadJobResult(Type.RETRYABLE, null);
    }

    public static DownloadJobResult retryableWithBackoff(Duration backoff) {
        return new DownloadJobResult(Type.RETRYABLE, backoff);
    }

    public static DownloadJobResult claimLost() {
        return new DownloadJobResult(Type.CLAIM_LOST, null);
    }
}
