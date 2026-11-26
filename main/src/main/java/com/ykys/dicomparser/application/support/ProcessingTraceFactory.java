package com.ykys.dicomparser.application.support;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 处理追踪号工厂（代码设计 3.2 ProcessingTraceFactory / 13.1）：
 * traceId 只用于日志与消息关联，不含患者信息；
 * 进程内单调序号 + 启动时间戳保证可读与唯一。
 */
@Component
public class ProcessingTraceFactory {

    private final String bootTag;

    private final AtomicLong sequence = new AtomicLong();

    public ProcessingTraceFactory() {
        this.bootTag = Long.toHexString(System.currentTimeMillis() & 0xFFFFFFFL);
    }

    public String create(String jobKey) {
        return "dl-" + bootTag + "-" + Long.toHexString(sequence.incrementAndGet());
    }
}
