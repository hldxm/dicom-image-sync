package com.ykys.dicomparser.common;

/**
 * 远端递归扫描失败：任一目录列举失败、符号链接/未知类型按策略拒绝等。
 * 快照不允许“部分成功”，本异常代表整批扫描失败，保持状态 0，不计入空目录观察。
 */
public class RemoteScanException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RemoteScanException(String message) {
        super(message);
    }

    public RemoteScanException(String message, Throwable cause) {
        super(message, cause);
    }
}
