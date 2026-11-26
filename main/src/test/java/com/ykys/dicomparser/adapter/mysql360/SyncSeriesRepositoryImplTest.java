package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.mapper.SyncSeriesMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * sync_series 仓储薄层语义（4.7，PR-V4）：空列表不触库、
 * 批量 upsert 直转 mapper、查询按 UID 序返回（行集顺序稳定）。
 */
class SyncSeriesRepositoryImplTest {

    private SyncSeriesMapper mapper;
    private SyncSeriesRepositoryImpl repository;

    @BeforeEach
    void setUp() {
        mapper = Mockito.mock(SyncSeriesMapper.class);
        repository = new SyncSeriesRepositoryImpl(mapper);
    }

    @Test
    void upsertBatchSkipsEmptyListWithoutTouchingDb() {
        repository.upsertBatch(100L, null);
        repository.upsertBatch(100L, Collections.<ParsedSeriesMetadata>emptyList());
        verify(mapper, never()).upsertBatch(anyLong(), anyList());
    }

    @Test
    void upsertBatchDelegatesToMapper() {
        List<ParsedSeriesMetadata> rows = Collections.singletonList(
                new ParsedSeriesMetadata("1.9.1", "FTP", "CT", "1", null, null, null,
                        null, null, null, null, null, null, null, null));
        repository.upsertBatch(100L, rows);
        verify(mapper).upsertBatch(100L, rows);
    }

    @Test
    void findByJobReturnsMapperResult() {
        List<ParsedSeriesMetadata> expected = Arrays.asList(
                new ParsedSeriesMetadata("1.9.1", "FTP"),
                new ParsedSeriesMetadata("1.9.0", "FTP"));
        when(mapper.selectByJobId(100L)).thenReturn(expected);
        assertEquals(expected, repository.findByJob(100L));
    }
}
