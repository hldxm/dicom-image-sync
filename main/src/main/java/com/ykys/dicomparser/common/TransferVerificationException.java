package com.ykys.dicomparser.common;

/**
 * 传输/暂存完整性校验失败（大小不符、下载字节数与 SIZE 复核不符等）。
 * 属检查级可重试失败：保持状态 0，按检查级指数退避整批重试。
 */
public class TransferVerificationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public TransferVerificationException(String message) {
        super(message);
    }

    public TransferVerificationException(String message, Throwable cause) {
        super(message, cause);
    }
}
