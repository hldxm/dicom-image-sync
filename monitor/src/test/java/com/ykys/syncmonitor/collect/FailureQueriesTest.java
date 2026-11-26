package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.FailuresData;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 失败查询（全量口径，走 idx_state）：一份 30 秒缓存的聚合服务所有筛选与分页；
 *  统计不可用时绝不返回伪装健康的零值 */
class FailureQueriesTest {
    private LiveCollector collector(JdbcTemplate db) {
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        return collector;
    }

    @Test void oneCachedAggregationServesEveryFilterAndPage() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<FailureFacets.Bucket>>any()))
                .thenReturn(FailureFacetsTest.buckets());
        LiveCollector collector = collector(db);
        assertEquals(36L, collector.failures(null, null, 1, 20).total.longValue());
        assertEquals(5L, collector.failures("xxx11", "解析失败", 1, 20).total.longValue());
        collector.failures("xxx5", null, 2, 20);
        verify(db, times(1)).query(contains("GROUP BY j.hospital_code, a.error_class"),
                org.mockito.ArgumentMatchers.<RowMapper<FailureFacets.Bucket>>any());
        verify(db).query(contains("j.hospital_code IN (?,?,?)"), any(RowCallbackHandler.class),
                eq("xxx6"), eq("xxx7"), eq("xxx8"), eq("PARSE_FAILED"), eq(20), eq(0));
    }

    @Test void unavailableStatisticsNeverReturnAHealthyZero() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<FailureFacets.Bucket>>any()))
                .thenThrow(new DataAccessResourceFailureException("test database unavailable"));
        LiveCollector collector = collector(db);
        for (int i = 0; i < 2; i++) {
            FailuresData data = collector.failures(null, null, 1, 20);
            assertNull(data.total);
            assertNull(data.hospitalCounts);
            assertNull(data.reasonCounts);
            assertFalse(data.warnings.isEmpty());
        }
        verify(db, times(1)).query(anyString(),
                org.mockito.ArgumentMatchers.<RowMapper<FailureFacets.Bucket>>any());
    }

    @Test void nullReasonUsesIsNullInsteadOfTextEquality() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        // 库里必须真有“未知”失败（total > 0）——total=0 会走列表早退，IS NULL 的 SQL 形态无从验证
        when(db.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<FailureFacets.Bucket>>any()))
                .thenReturn(java.util.Collections.singletonList(
                        new FailureFacets.Bucket("xxx5", null, 2)));
        collector(db).failures(null, "未知", 1, 20);
        // 未知 = 未分类两种形态一并覆盖：历史/手工行的 NULL 与写侧防御值 UNKNOWN
        verify(db).query(contains("a.error_class IS NULL OR a.error_class = 'UNKNOWN'"),
                any(RowCallbackHandler.class), eq(20), eq(0));
    }
}
