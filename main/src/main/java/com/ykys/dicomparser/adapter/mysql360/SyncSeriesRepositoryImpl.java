package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.mapper.SyncSeriesMapper;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Series 级元数据 360 数据源实现（PR-V4）。
 * 数据源路由由 SyncSeriesMapper 上的 @DS("360") 承担；
 * 写入口只在发布事务内（与 image360、STAGED→PARSED CAS 同事务提交）。
 */
@Component
public class SyncSeriesRepositoryImpl implements SyncSeriesRepository {

    private final SyncSeriesMapper mapper;

    public SyncSeriesRepositoryImpl(SyncSeriesMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void upsertBatch(Long jobId, List<ParsedSeriesMetadata> series) {
        if (series == null || series.isEmpty()) {
            return;
        }
        mapper.upsertBatch(jobId, series);
    }

    @Override
    public List<ParsedSeriesMetadata> findByJob(Long jobId) {
        return mapper.selectByJobId(jobId);
    }
}
