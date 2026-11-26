package com.ykys.dicomparser.domain.model;

import lombok.Value;

/**
 * 一次下载的传输回执：实际字节数 + 流式计算的 SHA-256（代码设计 5.3）。
 * 调用方必须用快照大小复核 bytesTransferred，不得只信回执。
 */
@Value
public class TransferReceipt {

    long bytesTransferred;

    String sha256;
}
