package com.ykys.dicomparser.common;

/**
 * FTP 初始连接/登录失败（代码设计 6.2 InitialFtpException）。
 * message 保留底层异常关键字（timeout/refused/login incorrect 等），
 * 供 FtpFailurePolicy 分类使用。
 */
public class InitialFtpException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public InitialFtpException(String message, Throwable cause) {
        super(message, cause);
    }
}
