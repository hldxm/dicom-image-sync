package com.ykys.dicomparser.adapter.ftp;

import java.io.IOException;
import java.io.InputStream;

/**
 * RETR 数据流的限速包装：实读多少字节就取多少令牌（FtpSession 拷贝循环
 * 64KB 粒度），不足在桶侧锁外睡眠等待。短读合法（InputStream 契约，
 * 调用方循环容忍）；close 只委托——completePendingCommand 语义由
 * FtpSession 在流关闭后照常执行，不受包装影响。
 */
public final class ThrottledInputStream extends InputStream {

    private final InputStream delegate;
    private final ThrottleBucket bucket;

    public ThrottledInputStream(InputStream delegate, ThrottleBucket bucket) {
        this.delegate = delegate;
        this.bucket = bucket;
    }

    @Override
    public int read() throws IOException {
        int value = delegate.read();
        if (value >= 0) {
            bucket.acquire(1);
        }
        return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        int read = delegate.read(buffer, offset, length);
        if (read > 0) {
            bucket.acquire(read);
        }
        return read;
    }

    @Override
    public int available() throws IOException {
        return delegate.available();
    }

    @Override
    public void close() throws IOException {
        delegate.close();
    }
}
