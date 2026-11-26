package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.mapper.SyncEventMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.verify;

/**
 * sync_event 只追加 + detail 截断在字符边界（列宽 1024，8.2 DDL）。
 */
class SyncEventRepositoryImplTest {

    private SyncEventMapper mapper;
    private SyncEventRepositoryImpl repository;

    @BeforeEach
    void setUp() {
        mapper = Mockito.mock(SyncEventMapper.class);
        repository = new SyncEventRepositoryImpl(mapper);
    }

    @Test
    void hospitalLevelEventPassesNullJobId() {
        repository.record(null, "H1", SyncEventTypes.SCAN_COMPLETED, "dirs=3 files=12");
        verify(mapper).insert(null, "H1", "scan.completed", "dirs=3 files=12");
    }

    @Test
    void detailWithinLimitPassesUntouched() {
        String detail = repeat('x', SyncEventRepositoryImpl.DETAIL_MAX_LENGTH);
        repository.record(9L, "H1", SyncEventTypes.JOB_REVIVED, detail);
        verify(mapper).insert(9L, "H1", "job.revived", detail);
    }

    @Test
    void overlongDetailTruncatedAtCharBoundary() {
        String detail = repeat('x', SyncEventRepositoryImpl.DETAIL_MAX_LENGTH + 50);
        repository.record(9L, "H1", SyncEventTypes.JOB_STATE_CHANGED, detail);
        verify(mapper).insert(9L, "H1", "job.state.changed",
                detail.substring(0, SyncEventRepositoryImpl.DETAIL_MAX_LENGTH));
    }

    @Test
    void nullDetailStaysNull() {
        repository.record(9L, "H1", SyncEventTypes.JOB_CLAIMED, null);
        verify(mapper).insert(9L, "H1", "job.claimed", null);
        assertEquals(1024, SyncEventRepositoryImpl.DETAIL_MAX_LENGTH,
                "截断上限与 DDL 列宽硬约定");
    }

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }
}
