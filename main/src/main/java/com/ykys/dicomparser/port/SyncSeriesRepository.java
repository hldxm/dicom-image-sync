package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;

import java.util.List;

/**
 * Series 级元数据端口（代码设计 4.7 / 8.2，PR-V4）。
 * 写入侧：发布事务内随 image360 同库落 sync_series（uk(job_id, series_uid)
 * 幂等、首写为准、只增不改）；读取侧：注册计划工厂与可见性验证的
 * Series 期望集来源——DWD Series 退役后的唯一持久化归属行。
 */
public interface SyncSeriesRepository {

    /**
     * 批量落 Series 级元数据行（发布事务内调用）。
     * 已存在的 (job_id, series_uid) 行不动——解析段同 UID 字段一致性
     * 已由 SeriesCandidateIndex 把关，首写即终值。
     */
    void upsertBatch(Long jobId, List<ParsedSeriesMetadata> series);

    /** 该检查的全部 Series 归属行（注册计划与验证期望集） */
    List<ParsedSeriesMetadata> findByJob(Long jobId);
}
