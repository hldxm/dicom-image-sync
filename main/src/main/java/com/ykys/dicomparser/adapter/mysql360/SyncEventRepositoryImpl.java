package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.mapper.SyncEventMapper;
import com.ykys.dicomparser.port.SyncEventRepository;
import org.springframework.stereotype.Component;

/**
 * 台账事件追加实现：detail 超长按字符边界截断（≤1024，列宽见 8.2 DDL）。
 * 只追加；本类不提供任何更新/删除路径。
 */
@Component
public class SyncEventRepositoryImpl implements SyncEventRepository {

    /** sync_event.detail 列宽（VARCHAR(1024)） */
    static final int DETAIL_MAX_LENGTH = 1024;

    private final SyncEventMapper mapper;

    public SyncEventRepositoryImpl(SyncEventMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void record(Long jobId, String hospitalCode, String eventType, String detail) {
        mapper.insert(jobId, hospitalCode, eventType, truncate(detail));
    }

    /** 截断只发生在字符边界；null 保持 null（医院级事件 detail 可空） */
    static String truncate(String detail) {
        if (detail == null || detail.length() <= DETAIL_MAX_LENGTH) {
            return detail;
        }
        return detail.substring(0, DETAIL_MAX_LENGTH);
    }
}
