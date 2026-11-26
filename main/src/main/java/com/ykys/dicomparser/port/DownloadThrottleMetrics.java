package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.ThrottleThroughput;

import java.util.List;

/**
 * 下载限速吞吐取数端口（2026-09 download.throughput 小时事件）：
 * 清零式取数——每次调用返回自上次调用以来各限速端点的放行字节并归零，
 * 由限速注册表（adapter）提供实现。未配置任何限速 = 恒空表。
 */
public interface DownloadThrottleMetrics {

    List<ThrottleThroughput> drainThroughput();
}
