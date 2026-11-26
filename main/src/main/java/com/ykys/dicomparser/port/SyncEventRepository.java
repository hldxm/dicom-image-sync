package com.ykys.dicomparser.port;

/**
 * 台账事件时间线端口（代码设计 8.2，sync_event 只追加）。
 * detail 超长由实现截断（字符边界安全，≤1024）；医院级事件 jobId 传 null。
 * 事件字典见 {@link com.ykys.dicomparser.domain.model.SyncEventTypes}。
 */
public interface SyncEventRepository {

    void record(Long jobId, String hospitalCode, String eventType, String detail);
}
