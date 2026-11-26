package com.ykys.dicomparser.common;

/**
 * 单次扫描条目超过调用方给定上限（v6.1 分块扫描）。
 * 与一般扫描失败分流：调用方捕获后走 SPLIT 劈子目录块路径，
 * 不按医院级扫描失败处理。
 */
public class RemoteScanLimitException extends RemoteScanException {

    private final int entryLimit;

    public RemoteScanLimitException(String message, int entryLimit) {
        super(message);
        this.entryLimit = entryLimit;
    }

    public int getEntryLimit() {
        return entryLimit;
    }
}
