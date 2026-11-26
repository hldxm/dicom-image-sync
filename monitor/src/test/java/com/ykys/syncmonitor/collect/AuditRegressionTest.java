package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.SeaweedData;
import com.ykys.syncmonitor.collect.model.SystemData;
import com.ykys.syncmonitor.config.MonitorProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/** Audit regressions: failed assertions demonstrate a reproducible baseline defect. */
class AuditRegressionTest {
    @Test void delayedSettlementUsesImmutableDayStartAndRejectsLegacyUnknownAnchor() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        java.sql.Date day = java.sql.Date.valueOf("2026-09-17");
        doAnswer(invocation -> {
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getLong(1)).thenReturn(200L); // hourly collection already advanced
            ((org.springframework.jdbc.core.RowCallbackHandler) invocation.getArgument(1)).processRow(rs);
            return null;
        }).when(mon).query(contains("SELECT last_id"), any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(day), eq(""));
        when(mon.queryForObject(contains("SELECT first_id"), eq(Long.class), eq(day), eq("")))
                .thenReturn(100L).thenReturn(null);
        assertEquals(Long.valueOf(100), ReflectionTestUtils.invokeMethod(sampler, "ensureRow", day, "", 250L));
        assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(sampler, "ensureRow", day, "", 250L));
    }

    @Test void settlementIncludesAllUnsettledDaysRatherThanYesterdayOnly() {
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        when(mon.queryForObject(contains("SELECT COUNT(*)"), eq(Integer.class), eq(""))).thenReturn(1);
        when(mon.queryForObject(contains("SELECT settled_through"), eq(java.sql.Date.class), eq("")))
                .thenReturn(java.sql.Date.valueOf("2026-09-14"));
        java.sql.Date yesterday = java.sql.Date.valueOf("2026-09-16");
        ReflectionTestUtils.invokeMethod(sampler, "settleTotals", yesterday, 250L);
        verify(mon).update(contains("d.day > t.settled_through"), eq(yesterday), eq(yesterday));
    }

    /** 结算链缺口补账（20260930 审计修复）：00:23 结算被错过（停摆/当晚故障跨
     *  日界）时，缺口 (前日行书签, 次日行日初锚点] 不属任何日行——次日行立锚不
     *  回溯、前日行未收尾到该锚点，原实现永久丢这段（finalizeRow 接链只救"昨日
     *  整行缺失"一种形态）。补账须把缺口归入未结算的本行、把前行书签推进到缺口
     *  右沿（幂等：推进后重放不再补），加算书签 GREATEST 单调不回退 */
    @Test void settlementClosesMissedSettlementGapInsteadOfLosingIt() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        DataSource dsMon = mock(DataSource.class);
        java.sql.Connection connection = mock(java.sql.Connection.class);
        when(dsMon.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), dsMon, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        final java.sql.Date dMinus1 = java.sql.Date.valueOf("2026-09-28");   // 当晚结算被错过：书签停在 50
        final java.sql.Date yesterday = java.sql.Date.valueOf("2026-09-29"); // 次日 00:08 立锚 150 不回溯，白天累到 200
        when(mon.queryForObject(contains("SELECT settled_through"), eq(java.sql.Date.class), eq("")))
                .thenReturn(java.sql.Date.valueOf("2026-09-27"));
        // 首轮扫描见缺口；补账后前行书签推进到 150，重放不再见缺口（幂等）
        final java.util.List<Object[][]> walks = new ArrayList<>();
        walks.add(new Object[][]{{dMinus1, 50L, 50L}, {yesterday, 150L, 200L}});
        doAnswer(invocation -> {
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            for (Object[] row : walks.get(0)) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getDate(1)).thenReturn((java.sql.Date) row[0]);
                when(rs.getLong(2)).thenReturn((Long) row[1]);
                when(rs.getLong(3)).thenReturn((Long) row[2]);
                handler.processRow(rs);
            }
            return null;
        }).when(mon).query(contains("ORDER BY day ASC"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(""), eq(yesterday));
        // 缺口窗口 (50,150] = 3 文件 300 字节
        doAnswer(invocation -> {
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getLong(1)).thenReturn(3L);
            when(rs.getLong(2)).thenReturn(300L);
            ((org.springframework.jdbc.core.RowCallbackHandler) invocation.getArgument(1)).processRow(rs);
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class),
                eq(50L), eq(150L));
        List<Object[]> upserts = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_daily_v2"), any(java.sql.Date.class),
                anyString(), anyLong(), anyLong(), anyLong()))
                .thenAnswer(invocation -> { upserts.add(invocation.getArguments()); return 1; });

        ReflectionTestUtils.invokeMethod(sampler, "closeChainGaps", yesterday,
                java.util.Collections.singletonMap("", (List<String>) null));

        assertEquals(1, upserts.size(), "缺口窗口恰好补一次");
        assertEquals(yesterday, upserts.get(0)[1], "缺口归入未结算的次日行");
        assertEquals(3L, upserts.get(0)[3]);
        assertEquals(300L, upserts.get(0)[4]);
        assertEquals(150L, upserts.get(0)[5]);
        assertTrue(((String) upserts.get(0)[0]).contains("GREATEST(last_id"),
                "加算书签必须单调推进: " + upserts.get(0)[0]);
        verify(mon).update(contains("SET last_id"), eq(150L), eq(dMinus1), eq(""), eq(150L));

        // 重放：前行书签已推进到缺口右沿 → 不再有新窗口、不重复补账
        walks.set(0, new Object[][]{{dMinus1, 50L, 150L}, {yesterday, 150L, 200L}});
        ReflectionTestUtils.invokeMethod(sampler, "closeChainGaps", yesterday,
                java.util.Collections.singletonMap("", (List<String>) null));
        verify(db, times(1)).query(anyString(),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(50L), eq(150L));
        assertEquals(1, upserts.size());
    }

    /** 补账中途断（第 3 批大表读失败，20261001 外审 P2-1 的断点续补面）：前行书签
     *  随批推到已完成批右沿，重放只见剩余窗口——整窗恰计一次。旧实现书签只在整窗
     *  末尾推一次，中断即次晚整窗重放，加算式 UPSERT 同窗计两遍 */
    @Test void chainGapRepairResumesFromLastPushedBatchAfterMidWindowFailure() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        DataSource dsMon = mock(DataSource.class);
        java.sql.Connection connection = mock(java.sql.Connection.class);
        when(dsMon.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), dsMon, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        final java.sql.Date dMinus1 = java.sql.Date.valueOf("2026-09-28");   // 停摆后书签停在 1
        final java.sql.Date yesterday = java.sql.Date.valueOf("2026-09-29"); // 立锚 5M：缺口 (1, 5M] 拆 3 批
        when(mon.queryForObject(contains("SELECT settled_through"), eq(java.sql.Date.class), eq("")))
                .thenReturn(java.sql.Date.valueOf("2026-09-27"));
        final java.util.List<Object[][]> walks = new ArrayList<>();
        walks.add(new Object[][]{{dMinus1, 1L, 1L}, {yesterday, 5_000_000L, 5_000_000L}});
        doAnswer(invocation -> {
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            for (Object[] row : walks.get(0)) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getDate(1)).thenReturn((java.sql.Date) row[0]);
                when(rs.getLong(2)).thenReturn((Long) row[1]);
                when(rs.getLong(3)).thenReturn((Long) row[2]);
                handler.processRow(rs);
            }
            return null;
        }).when(mon).query(contains("ORDER BY day ASC"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(""), eq(yesterday));
        final List<long[]> ranges = new ArrayList<>();
        final boolean[] failLastBatch = {true};
        doAnswer(invocation -> {
            if (failLastBatch[0] && ((Number) invocation.getArgument(3)).longValue() >= 5_000_000L) {
                throw new org.springframework.dao.DataAccessResourceFailureException("mid-window connection loss");
            }
            ranges.add(new long[]{((Number) invocation.getArgument(2)).longValue(),
                    ((Number) invocation.getArgument(3)).longValue()});
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getLong(1)).thenReturn(1L);
            when(rs.getLong(2)).thenReturn(100L);
            handler.processRow(rs);
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class),
                anyLong(), anyLong());
        List<Object[]> upserts = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_daily_v2"), any(java.sql.Date.class),
                anyString(), anyLong(), anyLong(), anyLong()))
                .thenAnswer(invocation -> { upserts.add(invocation.getArguments()); return 1; });
        List<Object[]> pushes = new ArrayList<>();
        when(mon.update(contains("SET last_id"), anyLong(), any(java.sql.Date.class),
                anyString(), anyLong()))
                .thenAnswer(invocation -> { pushes.add(invocation.getArguments()); return 1; });

        assertThrows(org.springframework.dao.DataAccessResourceFailureException.class,
                () -> ReflectionTestUtils.invokeMethod(sampler, "closeChainGaps", yesterday,
                        java.util.Collections.singletonMap("", (List<String>) null)));
        assertEquals(2, upserts.size(), "中断前两批已入库");
        assertEquals(4_000_001L, ((Number) upserts.get(1)[5]).longValue(), "断点=已完成批右沿 4,000,001");
        assertEquals(4_000_001L, ((Number) pushes.get(1)[1]).longValue(),
                "前行书签随批推进（不是整窗末尾才推）");

        // 重放：书签停在 4,000,001 → 只见剩余窗口 (4,000,001, 5M]，整窗恰计一次
        failLastBatch[0] = false;
        walks.set(0, new Object[][]{{dMinus1, 1L, 4_000_001L}, {yesterday, 5_000_000L, 5_000_000L}});
        ReflectionTestUtils.invokeMethod(sampler, "closeChainGaps", yesterday,
                java.util.Collections.singletonMap("", (List<String>) null));

        assertEquals(3, upserts.size(), "重放只补剩余一批，整窗不再重计");
        assertEquals(5_000_000L, ((Number) upserts.get(2)[5]).longValue());
        for (int i = 0; i < 3; i++) {
            assertEquals(i == 2 ? 5_000_000L : 1L + (i + 1) * 2_000_000L, ranges.get(i)[1],
                    "批界首尾相接");
            if (i > 0) { assertEquals(ranges.get(i - 1)[1], ranges.get(i)[0], "无重叠无缝隙"); }
        }
    }

    /** 补账批内两写必须成对原子（20261001 外审 P2-1 故障注入）：加算 UPSERT 已执行、
     *  书签推进写失败——两写随同一监控库事务整批回滚（书签留在窗口左沿），重放整窗
     *  重补恰计一次并提交；两写分离时该形态=加算已持久化而书签未动，重放双计 */
    @Test void chainGapRepairUpsertsAndBookmarkPushLandAtomically() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        DataSource dsMon = mock(DataSource.class);
        java.sql.Connection connection = mock(java.sql.Connection.class);
        when(dsMon.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), dsMon, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        final java.sql.Date dMinus1 = java.sql.Date.valueOf("2026-09-28");
        final java.sql.Date yesterday = java.sql.Date.valueOf("2026-09-29");
        when(mon.queryForObject(contains("SELECT settled_through"), eq(java.sql.Date.class), eq("")))
                .thenReturn(java.sql.Date.valueOf("2026-09-27"));
        // 回滚与重放共用同一链形态：前行书签始终停在 50（首轮回滚没推成）
        doAnswer(invocation -> {
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            for (Object[] row : new Object[][]{{dMinus1, 50L, 50L}, {yesterday, 150L, 200L}}) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getDate(1)).thenReturn((java.sql.Date) row[0]);
                when(rs.getLong(2)).thenReturn((Long) row[1]);
                when(rs.getLong(3)).thenReturn((Long) row[2]);
                handler.processRow(rs);
            }
            return null;
        }).when(mon).query(contains("ORDER BY day ASC"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(""), eq(yesterday));
        doAnswer(invocation -> {
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getLong(1)).thenReturn(3L);
            when(rs.getLong(2)).thenReturn(300L);
            ((org.springframework.jdbc.core.RowCallbackHandler) invocation.getArgument(1)).processRow(rs);
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class),
                eq(50L), eq(150L));
        List<Object[]> upserts = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_daily_v2"), any(java.sql.Date.class),
                anyString(), anyLong(), anyLong(), anyLong()))
                .thenAnswer(invocation -> { upserts.add(invocation.getArguments()); return 1; });
        final boolean[] pushFailed = {false};
        when(mon.update(contains("SET last_id"), anyLong(), any(java.sql.Date.class),
                anyString(), anyLong()))
                .thenAnswer(invocation -> {
                    if (!pushFailed[0]) {
                        pushFailed[0] = true;
                        throw new org.springframework.dao.QueryTimeoutException("bookmark push lost");
                    }
                    return 1;
                });

        assertThrows(org.springframework.dao.QueryTimeoutException.class,
                () -> ReflectionTestUtils.invokeMethod(sampler, "closeChainGaps", yesterday,
                        java.util.Collections.singletonMap("", (List<String>) null)));
        verify(connection).rollback();
        verify(connection, never()).commit();

        ReflectionTestUtils.invokeMethod(sampler, "closeChainGaps", yesterday,
                java.util.Collections.singletonMap("", (List<String>) null));
        verify(connection).commit();
        // 书签未动（回滚）→ 重放重走整窗，而不是从半途续：加算只持久化一次
        verify(db, times(2)).query(anyString(),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(50L), eq(150L));
        assertEquals(2, upserts.size(), "首笔随事务回滚未持久化，重放整窗重补一次");
        // 书签推进两次同参调用（首次随事务回滚、重放重推），只有重放这次落库
        verify(mon, times(2)).update(contains("SET last_id"), eq(150L), eq(dMinus1), eq(""), eq(150L));
    }

    @Test void chainGapOnSettledRowIsSkippedNotDoubleCounted() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        final java.sql.Date settled = java.sql.Date.valueOf("2026-09-27");   // 该行已并账（≤ settled_through）
        final java.sql.Date yesterday = java.sql.Date.valueOf("2026-09-29");
        when(mon.queryForObject(contains("SELECT settled_through"), eq(java.sql.Date.class), eq("")))
                .thenReturn(java.sql.Date.valueOf("2026-09-27"));
        doAnswer(invocation -> {
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            for (Object[] row : new Object[][]{
                    {java.sql.Date.valueOf("2026-09-26"), 10L, 20L},   // 前行书签停在 20
                    {settled, 100L, 150L},                             // 立锚 100：缺口 (20,100] 右沿行已结算
                    {yesterday, 150L, 200L}}) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getDate(1)).thenReturn((java.sql.Date) row[0]);
                when(rs.getLong(2)).thenReturn((Long) row[1]);
                when(rs.getLong(3)).thenReturn((Long) row[2]);
                handler.processRow(rs);
            }
            return null;
        }).when(mon).query(contains("ORDER BY day ASC"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(""), eq(yesterday));
        List<Object[]> upserts = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_daily_v2"), any(java.sql.Date.class),
                anyString(), anyLong(), anyLong(), anyLong()))
                .thenAnswer(invocation -> { upserts.add(invocation.getArguments()); return 1; });

        ReflectionTestUtils.invokeMethod(sampler, "closeChainGaps", yesterday,
                java.util.Collections.singletonMap("", (List<String>) null));

        assertTrue(upserts.isEmpty(), "已结算区间的缺口不得重新入账（基线已含/不可辨，再补双计）");
        verifyNoInteractions(db);   // 已结算缺口不查大表窗口
        // 书签仍推进到缺口右沿：链位归位，次晚扫描不再重见同一缺口
        verify(mon).update(contains("SET last_id"), eq(100L),
                eq(java.sql.Date.valueOf("2026-09-26")), eq(""), eq(100L));
    }

    /** 基线未建立（全局行缺）：补账整面跳过——基线=全历史聚合（id ≤ 当日锚点）
     *  已覆盖一切更早缺口，不查链、不打大表 */
    @Test void chainGapRepairSkippedUntilBaselineExists() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        when(mon.queryForObject(contains("SELECT settled_through"), eq(java.sql.Date.class), eq("")))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));

        ReflectionTestUtils.invokeMethod(sampler, "closeChainGaps", java.sql.Date.valueOf("2026-09-29"),
                java.util.Collections.singletonMap("", (List<String>) null));

        verify(mon, never()).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class), anyString(), any(java.sql.Date.class));
        verifyNoInteractions(db);
    }
    @Test void nulDelimitedSecretsWithSpacesNeverLeak() {
        String command = "java\0-Ddb.password=prefix leaked-value-one\0--token\0first leaked-value-two\0-jar\0app.jar\0";
        // Reproduce the old production pipeline: flattening argv loses the value boundary.
        assertTrue(LiveCollector.safeCmdline(command.replace('\0', ' ')).contains("leaked-value-one"));
        String safe = LiveCollector.safeCmdline(command);
        assertFalse(safe.contains("leaked-value-one"));
        assertFalse(safe.contains("leaked-value-two"));
        assertTrue(safe.contains("app.jar"));
    }

    @Test void mountIdentityMustMatchExactlyNotAnExistingParent() {
        String rootOnly = "1 0 8:1 / / rw - ext4 /dev/sda1 rw\n";
        assertFalse(FilesystemProbe.isMounted("/data/weed", rootOnly));
        assertFalse(FilesystemProbe.isMounted("/data/weed", null));
        assertTrue(FilesystemProbe.isMounted("/data/weed", rootOnly
                + "2 1 0:9 / /data/weed rw - fuse.seaweedfs weed rw\n"));
        assertTrue(FilesystemProbe.isMounted("/data/weed space", rootOnly
                + "2 1 0:9 / /data/weed\\040space rw - fuse.seaweedfs weed rw\n"));
    }

    @Test void detailQueriesShareStateSnapshotSortFullDatesAndExcludeSplitParents() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.contains("DATE_FORMAT(first_seen_at")) {
                org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
                for (String date : new String[]{"2026-01-02", "2025-12-31", "2026-01-01"}) {
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getString(1)).thenReturn(date);
                    when(rs.getLong(2)).thenReturn(1L);
                    handler.processRow(rs);
                }
            }
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class), eq("xxx1"));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        com.ykys.syncmonitor.collect.model.HospitalDetailData detail = collector.hospitalDetail("xxx1");
        assertEquals("2025-12-31", detail.daily.get(0).day);
        assertEquals("2026-01-02", detail.daily.get(2).day);
        verify(db, times(1)).query(contains("SELECT state, COUNT(*)"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), eq("xxx1"));
        verify(db).query(contains("AND status <> 'SPLIT'"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), eq("xxx1"));
    }

    @Test void unavailableDetailIsNotAnUnonboardedHospitalOrZeroFailures() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("test failure"))
                .when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class), eq("xxx1"));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        com.ykys.syncmonitor.collect.model.HospitalDetailData detail = collector.hospitalDetail("xxx1");
        assertNull(detail.failedFiles);
        assertNull(detail.categoryCounts);
        assertNull(detail.scan.total);
        assertFalse(detail.warnings.stream().anyMatch(w -> w.contains("未接入")));
    }

    @Test void groupedFailureUsesSelectableHospitalAndUnknownRetryCount() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(db.query(anyString(), org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<FailureFacets.Bucket>>any()))
                .thenReturn(FailureFacetsTest.buckets());
        doAnswer(invocation -> {
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getString(2)).thenReturn("xxx6");
            ((org.springframework.jdbc.core.RowCallbackHandler) invocation.getArgument(1)).processRow(rs);
            return null;
        }).when(db).query(contains("SELECT a.id"), any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(20), eq(0));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        com.ykys.syncmonitor.collect.model.FailuresData data = collector.failures(null, null, 1, 20);
        assertEquals("xxx11", data.items.get(0).hospital);
        assertNull(data.items.get(0).retries);
    }

    @Test void sourceRetirementIgnoresStaleCursorButMissingOrNullEnabledSourceStaysRed() throws Exception {
        for (int scenario = 0; scenario < 4; scenario++) {
            final int mode = scenario;
            org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
            doAnswer(invocation -> {
                if (((String) invocation.getArgument(0)).contains("FROM sync_scan_cursor")) {
                    org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
                    java.sql.ResultSet primary = scanRow("xxx1", 2L);
                    when(primary.getString(3)).thenReturn("");
                    handler.processRow(primary);
                    java.sql.ResultSet retired = scanRow("xxx1", 9999L);
                    when(retired.getString(3)).thenReturn("old");
                    handler.processRow(retired);
                    if (mode == 2) {
                        java.sql.ResultSet unscanned = scanRow("xxx1", 0L);
                        when(unscanned.getString(3)).thenReturn("archive");
                        when(unscanned.wasNull()).thenReturn(true);
                        handler.processRow(unscanned);
                    }
                }
                return null;
            }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
            MonitorProperties props = FailureFacetsTest.properties();
            if (mode < 3) {
                props.getHospitals().get(0).setActiveSources(java.util.Collections.singletonMap("xxx1",
                        mode == 0 ? java.util.Collections.singletonList("") : java.util.Arrays.asList("", "archive")));
            }
            LiveCollector collector = new LiveCollector(mock(DataSource.class), null, props);
            ReflectionTestUtils.setField(collector, "db360", db);
            assertEquals(Integer.valueOf(mode == 0 ? 2 : 9999), collector.overview().hospitals.get(0).lastScanMinutesAgo);
        }
    }

    @Test void emptyEnabledSourceSetIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new MonitorProperties.Hospital().setActiveSources(
                java.util.Collections.singletonMap("xxx1", java.util.Collections.emptyList())));
    }

    @Test void failedFileQueryCannotMasqueradeAsHealthyZero() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.contains("FROM sync_artifact")) {
                throw new org.springframework.jdbc.BadSqlGrammarException("test", sql, new java.sql.SQLException("denied"));
            }
            if (sql.contains("FROM sync_scan_cursor")) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getString(1)).thenReturn("xxx1");
                when(rs.getLong(2)).thenReturn(2L);
                ((org.springframework.jdbc.core.RowCallbackHandler) invocation.getArgument(1)).processRow(rs);
            }
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        com.ykys.syncmonitor.collect.model.OverviewData result = collector.overview();
        assertTrue(result.hospitals.get(0).onboarded);
        assertNull(result.hospitals.get(0).failedFiles);
        assertNotEquals("green", result.hospitals.get(0).sync);
        assertTrue(result.warnings.stream().anyMatch(w -> w.contains("失败文件")));
    }

    /** 复审 F3（20260918）：一通道停扫 180 分钟、其余 1 分钟——心跳对全部台账码
     *  取最近会绿灯零告警；扫描健康必须对启用通道逐个判断取最差，并点名停扫通道 */
    @Test void stalledChannelScanHealthTakesWorstNotNearest() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("FROM sync_scan_cursor")) {
                // 四通道全启用（active-codes 缺省=codes）：本体 CC 也健康，仅 DR 停扫
                handler.processRow(scanRow("xxx5", 1L));
                handler.processRow(scanRow("xxx5_ct", 1L));
                handler.processRow(scanRow("xxx5_dr", 180L));
                handler.processRow(scanRow("xxx5_mri", 1L));
            } else if (sql.contains("GROUP BY hospital_code, state")) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getString(1)).thenReturn("xxx5_ct");
                when(rs.getString(2)).thenReturn("REGISTERED");
                when(rs.getLong(3)).thenReturn(5L);
                handler.processRow(rs);
            }
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null));
        ReflectionTestUtils.setField(collector, "db360", db);
        com.ykys.syncmonitor.collect.model.OverviewData result = collector.overview();
        com.ykys.syncmonitor.collect.model.OverviewData.HospitalCard card = result.hospitals.get(0);
        assertTrue(card.onboarded);
        assertEquals(Integer.valueOf(180), card.lastScanMinutesAgo);
        assertEquals("red", card.sync);
        assertTrue(result.alerts.stream().anyMatch(a -> "red".equals(a.level)
                        && a.text.contains("xxx5_dr") && a.text.contains("无扫描活动")),
                "告警须点名停扫通道 xxx5_dr: " + result.alerts);
    }

    /** 复审 F3（20260918）：旧本体停用（active-codes 收窄到三通道）后，其冻结游标
     *  不参与心跳、不长期误报；总量聚合仍按 codes 四码求和（历史数据不丢） */
    @Test void disabledLegacyCursorExcludedFromScanHealthButTotalsStillAggregate() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("FROM sync_scan_cursor")) {
                handler.processRow(scanRow("xxx5", 9999L));   // 停用本体：游标冻结
                handler.processRow(scanRow("xxx5_ct", 1L));
                handler.processRow(scanRow("xxx5_dr", 2L));
                handler.processRow(scanRow("xxx5_mri", 1L));
            } else if (sql.contains("GROUP BY hospital_code, state")) {
                handler.processRow(stateRow("xxx5", "REGISTERED", 100L));
                handler.processRow(stateRow("xxx5_ct", "REGISTERED", 5L));
                handler.processRow(stateRow("xxx5_dr", "REGISTERED", 3L));
            }
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null,
                xxx5ChannelProperties(java.util.Arrays.asList("xxx5_ct", "xxx5_dr", "xxx5_mri")));
        ReflectionTestUtils.setField(collector, "db360", db);
        com.ykys.syncmonitor.collect.model.OverviewData result = collector.overview();
        com.ykys.syncmonitor.collect.model.OverviewData.HospitalCard card = result.hospitals.get(0);
        assertEquals(Integer.valueOf(2), card.lastScanMinutesAgo, "心跳=启用通道最差值，冻结游标不参与");
        assertEquals("green", card.sync);
        assertTrue(result.alerts.stream().noneMatch(a -> a.text.contains("无扫描活动")),
                "停用本体不得制造长期误报: " + result.alerts);
        assertEquals(Integer.valueOf(108), card.success, "总量仍四码求和（100+5+3）");
    }

    /** 少量失败同样有黄告警，避免失败灯已黄而「当前告警」仍为 0。 */
    @Test void failedFileAlertsMatchLightThresholds() throws Exception {
        for (int count : new int[]{0, 1, 99, 100}) {
            org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
            doAnswer(invocation -> {
                String sql = invocation.getArgument(0);
                org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
                if (sql.contains("FROM sync_scan_cursor")) {
                    for (String code : new String[]{"xxx5", "xxx5_ct", "xxx5_dr", "xxx5_mri"}) {
                        handler.processRow(scanRow(code, 1L));
                    }
                } else if (sql.contains("GROUP BY hospital_code, state")) {
                    handler.processRow(stateRow("xxx5", "REGISTERED", 100L));
                } else if (sql.contains("FROM sync_artifact") && sql.contains("GROUP BY j.hospital_code")) {
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getString(1)).thenReturn("xxx5");
                    when(rs.getLong(2)).thenReturn((long) count);
                    handler.processRow(rs);
                }
                return null;
            }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
            LiveCollector collector = new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null));
            ReflectionTestUtils.setField(collector, "db360", db);
            com.ykys.syncmonitor.collect.model.OverviewData overview = collector.overview();
            java.util.List<com.ykys.syncmonitor.collect.model.OverviewData.AlertItem> alerts = overview.alerts.stream()
                    .filter(a -> a.text.contains("失败文件存量"))
                    .collect(java.util.stream.Collectors.toList());
            assertEquals(count == 0 ? 0 : 1, alerts.size(), "失败文件=" + count + "，告警不能漏报或重复");
            if (count > 0) {
                assertEquals(count >= 100 ? "red" : "yellow", alerts.get(0).level);
                assertEquals("failure", alerts.get(0).kind);
                assertEquals(overview.hospitals.get(0).failure, alerts.get(0).level);
                assertTrue(alerts.get(0).text.contains("失败文件存量 " + count + "，"));
            }
        }
    }

    @Test void mainProcessAndFileFailuresAreSeparateFromReferenceMetrics() throws Exception {
        for (String state : new String[]{"running", "missing", "unknown"}) {
            org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
            doAnswer(invocation -> {
                String sql = invocation.getArgument(0);
                org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
                if (sql.contains("FROM sync_scan_cursor")) {
                    for (String code : new String[]{"xxx5", "xxx5_ct", "xxx5_dr", "xxx5_mri"}) {
                        handler.processRow(scanRow(code, 180L));
                    }
                } else if (sql.contains("GROUP BY hospital_code, state")) {
                    handler.processRow(stateRow("xxx5", "REGISTERED", 100L));
                }
                return null;
            }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
            LiveCollector collector = spy(new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null)));
            ReflectionTestUtils.setField(collector, "db360", db);
            doReturn(state).when(collector).probeMainServiceState();
            com.ykys.syncmonitor.collect.model.OverviewData overview = collector.overview();
            assertEquals(state, overview.mainServiceState);
            assertEquals(Integer.valueOf(0), overview.kpi.failedFiles);
            assertTrue(overview.alerts.stream().anyMatch(a -> "metric".equals(a.kind)
                    && a.text.contains("无扫描活动")), "扫描中断仅作参考，不伪造失败项");
            long runtimeAlerts = overview.alerts.stream().filter(a -> !"metric".equals(a.kind)).count();
            assertEquals("missing".equals(state) ? 1L : 0L, runtimeAlerts);
            if ("missing".equals(state)) {
                assertTrue(overview.alerts.stream().anyMatch(a -> "service".equals(a.kind) && "red".equals(a.level)));
            }
        }
    }

    @Test void unconfiguredMainProcessIsUnknownRatherThanRunning() {
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null));
        assertEquals("unknown", collector.probeMainServiceState());
    }

    /** 角标二元口径（20261014 用户口径）：角标只回答失败详情页里有没有失败——
     *  失败灯红/黄=「存在失败」、绿=「正常」；心跳/积压的问题不冒称失败，由卡身
     *  双灯呈现。失败灯只看 failedFiles（失败明细页同源，20261014 xxx3 249 vs 5
     *  收口）；检查级阻断/隔离（明细页无对应行）不点灯、走告警文案。成分灯
     *  （activity/failure）随卡下发供前端判定，钉各红形态下成分灯与合成灯一致性 */
    @Test void badgeComponentLightsMatchRedDimension() throws Exception {
        for (int shapeIdx = 0; shapeIdx < 4; shapeIdx++) {
            final int shape = shapeIdx;
            org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
            doAnswer(invocation -> {
                String sql = invocation.getArgument(0);
                org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
                if (sql.contains("FROM sync_scan_cursor")) {
                    for (String code : new String[]{"xxx5", "xxx5_ct", "xxx5_dr", "xxx5_mri"}) {
                        handler.processRow(scanRow(code, shape == 2 ? 180L : 1L));
                    }
                } else if (sql.contains("GROUP BY hospital_code, state")) {
                    handler.processRow(stateRow("xxx5", "REGISTERED", 100L));
                    if (shape == 3) { handler.processRow(stateRow("xxx5", "FTP_BLOCKED", 30L)); }
                } else if (sql.contains("FROM sync_artifact") && sql.contains("GROUP BY j.hospital_code")
                        && shape == 1) {
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getString(1)).thenReturn("xxx5");
                    when(rs.getLong(2)).thenReturn(150L);
                    handler.processRow(rs);
                } else if (sql.contains("MIN(first_seen_at)") && shape == 0) {
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getString(1)).thenReturn("xxx5");
                    when(rs.getTimestamp(2)).thenReturn(new java.sql.Timestamp(
                            System.currentTimeMillis() - 30L * 3_600_000L));
                    handler.processRow(rs);
                }
                return null;
            }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
            LiveCollector collector = new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null));
            ReflectionTestUtils.setField(collector, "db360", db);
            com.ykys.syncmonitor.collect.model.OverviewData overview = collector.overview();
            com.ykys.syncmonitor.collect.model.OverviewData.HospitalCard card = overview.hospitals.get(0);
            if (shape == 0) {   // 模拟仅积压告警：最老在途 30h，失败/心跳均绿
                assertEquals("green", card.activity);
                assertEquals("green", card.failure);
                assertEquals("green", card.sync);
                assertEquals("red", card.backlog);
            } else if (shape == 1) {   // 失败文件红：明细同源 failedFiles 150 ≥ 100，扫描新鲜
                assertEquals("green", card.activity);
                assertEquals("red", card.failure);
                assertEquals("red", card.sync);
                assertEquals("green", card.backlog);
            } else if (shape == 2) {   // 仅心跳红：停扫 180 分钟、无失败
                assertEquals("red", card.activity);
                assertEquals("green", card.failure);
                assertEquals("red", card.sync);
            } else {   // 阻断不点失败灯（20261014）：FTP_BLOCKED 30 明细页无对应行，
                // 失败灯必须绿（角标不冒称失败），异常走「未入库检查」告警文案
                assertEquals("green", card.activity);
                assertEquals("green", card.failure);
                assertEquals("green", card.sync);
                assertEquals("green", card.backlog);
                assertTrue(overview.alerts.stream().anyMatch(a -> a.text.contains("未入库检查 30 个")),
                        "阻断须由告警文案承载: " + overview.alerts);
                assertTrue(overview.alerts.stream().noneMatch(a -> a.text.contains("失败检查")),
                        "旧「失败检查」文案退役: " + overview.alerts);
            }
        }
    }

    /** 三表弃用口径（20261013）：QUARANTINED 出自登记/归属裁决（Oracle 契约冲突、
     *  目录归属），计成功不进失败；下载失败仍由 FTP_BLOCKED/UNPARSEABLE 承载 */
    @Test void quarantinedCountsAsSuccessNotFailure() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        // 详情页状态查询带 IN 参数走 varargs 重载，总览无参走两参重载——两个都要桩
        org.mockito.stubbing.Answer<Object> states = invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("GROUP BY hospital_code, state")) {
                handler.processRow(stateRow("xxx5", "QUARANTINED", 7L));
                handler.processRow(stateRow("xxx5", "FTP_BLOCKED", 2L));
            } else if (sql.contains("GROUP BY state")) {
                handler.processRow(detailStateRow("QUARANTINED", 7L));
                handler.processRow(detailStateRow("PARSED", 10L));
                handler.processRow(detailStateRow("FTP_BLOCKED", 2L));
                handler.processRow(detailStateRow("EMPTY_SOURCE", 3L));
                handler.processRow(detailStateRow("CANCELLED", 4L));
            }
            return null;
        };
        doAnswer(states).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        doAnswer(states).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class),
                org.mockito.ArgumentMatchers.<Object[]>any());
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null));
        ReflectionTestUtils.setField(collector, "db360", db);

        com.ykys.syncmonitor.collect.model.OverviewData.HospitalCard card = collector.overview().hospitals.get(0);
        assertEquals(Integer.valueOf(7), card.success, "隔离计入成功");
        assertEquals(Integer.valueOf(2), card.abnormal, "未入库检查只含 FTP/解析阻断");

        com.ykys.syncmonitor.collect.model.HospitalDetailData detail = collector.hospitalDetail("xxx5");
        assertEquals(17L, categoryValue(detail, "成功"), "环图成功=PARSED+QUARANTINED");
        assertEquals(0L, categoryValue(detail, "执行中"), "CANCELLED 不计入任何类");
        assertEquals(3L, categoryValue(detail, "无影像"));
        assertEquals(2L, categoryValue(detail, "隔离"), "阻断进隔离类不进失败");
        // 环图全检查口径四类互斥（外审 R8）：失败是文件级指标，不再是环图分类
        assertTrue(detail.categoryCounts.stream().noneMatch(nv -> "失败".equals(nv.name)),
                "环图不得含文件级「失败」分类（单位混置虚增检查总数）");
        // 隔离数字只显示下载面（20261016 用户拍板）：登记面隔离不在状态明细显示，
        // 下载面为零（拆分查询无行＝0 拆）时「已隔离」整行隐藏
        assertTrue(detail.stateCounts.stream().noneMatch(nv -> "已隔离".equals(nv.name)),
                "登记面隔离不得出现在状态明细（下载面为零整行隐藏）");
    }

    /** QUARANTINED 双面拆分（20261013 外审 F3，20261014 失败面收口）：message 命中
     *  下载面指纹的隔离（多检查目录/连击转人工等，文件本体未入库）计「未入库检查」
     *  （环图隔离类＋告警文案）；登记面隔离仍计成功——总览卡与详情环图同拆分，
     *  两条拆分 SQL 都带齐下载面指纹 */
    @Test void downloadSideQuarantineMovesToFailureBothViews() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        List<String> executedSql = new ArrayList<>();
        org.mockito.stubbing.Answer<Object> states = invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("GROUP BY hospital_code, state")) {
                handler.processRow(stateRow("xxx5", "PARSED", 10L));
                handler.processRow(stateRow("xxx5", "QUARANTINED", 7L));
                handler.processRow(stateRow("xxx5", "FTP_BLOCKED", 2L));
            } else if (sql.contains("GROUP BY state")) {
                handler.processRow(detailStateRow("PARSED", 10L));
                handler.processRow(detailStateRow("QUARANTINED", 7L));
                handler.processRow(detailStateRow("FTP_BLOCKED", 2L));
            } else if (sql.contains("state = 'QUARANTINED'")) {
                executedSql.add(sql);
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                if (sql.contains("hospital_code IN (")) {
                    when(rs.getLong(1)).thenReturn(5L);        // 详情：COUNT(*) 单行
                } else {
                    when(rs.getString(1)).thenReturn("xxx5");  // 总览：countByHospital 两列
                    when(rs.getLong(2)).thenReturn(5L);
                }
                handler.processRow(rs);
            }
            return null;
        };
        doAnswer(states).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        doAnswer(states).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class),
                org.mockito.ArgumentMatchers.<Object[]>any());
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null));
        ReflectionTestUtils.setField(collector, "db360", db);

        com.ykys.syncmonitor.collect.model.OverviewData.HospitalCard card = collector.overview().hospitals.get(0);
        assertEquals(Integer.valueOf(12), card.success, "成功=PARSED+QUARANTINED−下载面 5");
        assertEquals(Integer.valueOf(7), card.abnormal, "未入库检查=FTP_BLOCKED 2＋下载面隔离 5");

        com.ykys.syncmonitor.collect.model.HospitalDetailData detail = collector.hospitalDetail("xxx5");
        assertEquals(12L, categoryValue(detail, "成功"), "环图成功与总览卡同拆分");
        assertEquals(7L, categoryValue(detail, "隔离"), "环图隔离=阻断＋下载面隔离，与总览卡 abnormal 同拆分");
        assertTrue(detail.categoryCounts.stream().noneMatch(nv -> "失败".equals(nv.name)),
                "环图不得含文件级「失败」分类（外审 R8，失败文件单列 KPI）");
        // 状态明细「已隔离」只报下载面（20261016 用户拍板）：总 7 中下载面 5，
        // 登记面 2 已计入成功、不在监控显示
        assertEquals(5L, stateValue(detail, "已隔离"), "状态明细已隔离只报下载面计数");

        assertEquals(2, executedSql.size(), "总览与详情各一条拆分 SQL");
        for (String sql : executedSql) {
            for (String pattern : QuarClassification.DOWNLOAD_SIDE_PATTERNS) {
                assertTrue(sql.contains(pattern), "拆分 SQL 缺下载面指纹: " + pattern);
            }
            assertTrue(sql.contains("数据冲突连续"), "拆分 SQL 缺「数据冲突」二分入口: " + sql);
            for (String libDetail : QuarClassification.IN_LIBRARY_CONFLICT_DETAILS) {
                assertTrue(sql.contains("NOT LIKE '%" + libDetail + "%'"),
                        "拆分 SQL 缺在库证据细节排除: " + libDetail);
            }
        }
    }

    /** 「数据冲突连续」细节二分（20261014 xxx3 实证修订；20261016 xxx1 增补）：
     *  该指纹出自下载服务的 DataConflictException 单一 catch，细节带任一在库证据
     *  （「image360 唯一索引冲突」＝同 SOP 已在库；「outside the configured storage
     *  root」＝360 成功行收养、正式路径在现行根外＝影像已在库）归登记面计成功；
     *  其余冲突细节（final 已存在不同内容等）文件本体未入库，仍计下载面失败 */
    @Test void dataConflictQuarantineSplitByInLibraryDetail() {
        boolean plainListed = false;
        for (String pattern : QuarClassification.DOWNLOAD_SIDE_PATTERNS) {
            if (pattern.contains("数据冲突连续")) { plainListed = true; }
        }
        assertFalse(plainListed, "「数据冲突连续」不得整族列下载面（在库族会误报失败）");
        String predicate = QuarClassification.downloadSidePredicate(null);
        assertTrue(predicate.contains("LIKE '%数据冲突连续%'"), "谓词须保留数据冲突连击指纹: " + predicate);
        for (String detail : QuarClassification.IN_LIBRARY_CONFLICT_DETAILS) {
            assertTrue(predicate.contains("NOT LIKE '%" + detail + "%'"),
                    "谓词须按在库证据细节二分（" + detail + " 族归登记面）: " + predicate);
        }
    }

    /** 详情页失败文件 KPI 与失败明细页同源（20261014 xxx3 249 vs 5 收口；外审
     *  R8/R11 修订）：不再单查 COUNT——与失败原因分布（GROUP BY error_class）
     *  复用同一采集结果求和，KPI=明细行数永远相等；同一检查贡献多个失败文件
     *  不再进环图（检查总数与成功占比不被文件数扭曲），查询失败时 KPI 为
     *  null（未知）而非虚构 0 */
    @Test void failedFilesKpiEqualsFailureReasonsSumNotRingCategory() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        List<String> executedSql = new ArrayList<>();
        org.mockito.stubbing.Answer<Object> states = invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("GROUP BY state")) {
                handler.processRow(detailStateRow("PARSED", 100L));
            } else if (sql.contains("GROUP BY a.error_class")) {
                executedSql.add(sql);
                handler.processRow(facetRow(null, 3L));   // 未分类历史行
                handler.processRow(facetRow("DOWNLOAD_VERIFY", 2L));
            }
            return null;
        };
        doAnswer(states).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        doAnswer(states).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class),
                org.mockito.ArgumentMatchers.<Object[]>any());
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null));
        ReflectionTestUtils.setField(collector, "db360", db);

        com.ykys.syncmonitor.collect.model.HospitalDetailData detail = collector.hospitalDetail("xxx5");
        assertEquals(Integer.valueOf(5), detail.failedFiles, "失败文件 KPI=原因分布合计（明细同源）");
        assertEquals(3L, detail.failureReasons.get(0).value, "原因分布按桶如实呈现");
        assertTrue(detail.categoryCounts.stream().noneMatch(nv -> "失败".equals(nv.name)),
                "环图不得含文件级「失败」分类（外审 R8：100 检查＋5 失败文件不得得 105）");
        assertEquals(1, executedSql.size(), "详情页一条失败原因分布 SQL（不再单查 COUNT）");
        String sql = executedSql.get(0);
        assertTrue(sql.contains("a.state = 'FAILED'"), "同源谓词：文件级 FAILED: " + sql);
        assertTrue(sql.contains("NOT IN ('UK_CLAIMED','ATTRIBUTION_CONFLICT','SOURCE_VANISHED')"),
                "同源谓词：登记侧/源删同一剔除片段: " + sql);
    }

    /** 拆分未知不虚构成功（外审 R11）：下载面隔离拆分查询失败时，QUARANTINED
     *  不得整族计入成功（旧回落全成功口径＝把采集故障转成业务状态改善）——
     *  总览卡与详情环图同规则：QUAR 整体退出成功/异常两栏，黄条如实提示 */
    @Test void quarantineSplitUnknownExcludesQuarFromSuccess() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.mockito.stubbing.Answer<Object> states = invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("GROUP BY hospital_code, state")) {
                handler.processRow(stateRow("xxx5", "PARSED", 10L));
                handler.processRow(stateRow("xxx5", "QUARANTINED", 7L));
                handler.processRow(stateRow("xxx5", "FTP_BLOCKED", 2L));
            } else if (sql.contains("GROUP BY state")) {
                handler.processRow(detailStateRow("PARSED", 10L));
                handler.processRow(detailStateRow("QUARANTINED", 7L));
                handler.processRow(detailStateRow("FTP_BLOCKED", 2L));
            } else if (sql.contains("state = 'QUARANTINED'")) {
                throw new RuntimeException("split query down");
            }
            return null;
        };
        doAnswer(states).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        doAnswer(states).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class),
                org.mockito.ArgumentMatchers.<Object[]>any());
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null));
        ReflectionTestUtils.setField(collector, "db360", db);

        com.ykys.syncmonitor.collect.model.OverviewData.HospitalCard card = collector.overview().hospitals.get(0);
        assertEquals(Integer.valueOf(10), card.success, "拆分未知：QUAR 7 退出成功（只余 PARSED）");
        assertEquals(Integer.valueOf(2), card.abnormal, "拆分未知：QUAR 不虚构进未入库检查");

        com.ykys.syncmonitor.collect.model.HospitalDetailData detail = collector.hospitalDetail("xxx5");
        assertEquals(10L, categoryValue(detail, "成功"), "环图同规则：QUAR 整体退出，宁可少计不虚计");
        assertEquals(2L, categoryValue(detail, "隔离"), "隔离只含确定阻断，不含未知拆分 QUAR");
        assertTrue(detail.warnings.stream().anyMatch(w -> w.contains("下载面隔离拆分查询失败")),
                "采集失败必须黄条提示（未知≠正常）");
    }

    /** 总览 KPI 失败文件合计（20261014）：「失败文件」瓷砖与「查看失败明细」链接
     *  落到的页面行数必然相等——合计=各院 failedFiles 之和（明细同源口径） */
    @Test void kpiFailedFilesTotalsCards() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("FROM sync_artifact") && sql.contains("GROUP BY j.hospital_code")) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getString(1)).thenReturn("xxx5");
                when(rs.getLong(2)).thenReturn(5L);
                handler.processRow(rs);
            }
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null));
        ReflectionTestUtils.setField(collector, "db360", db);
        com.ykys.syncmonitor.collect.model.OverviewData overview = collector.overview();
        assertEquals(Integer.valueOf(5), overview.kpi.failedFiles, "KPI 失败文件=各院明细同源合计");
        assertEquals(Integer.valueOf(5), overview.hospitals.get(0).failedFiles, "卡片失败文件同源");
    }

    /** 注册失败不体现（20261014 统一口径）：登记面隔离增长不再报监控告警——
     *  登记侧裁决（旧表冲突/归属）是人工台账面，登记面隔离计成功、监控不报失败
     *  （20261013 F1 黄告警随口径统一一并退役；下载面隔离仍在失败面自然可见） */
    @Test void registrationQuarantineGrowthStaysSilent() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        final long[] quarTotal = {7L};
        final long[] downloadSide = {2L};
        org.mockito.stubbing.Answer<Object> states = invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("GROUP BY hospital_code, state")) {
                handler.processRow(stateRow("xxx5", "QUARANTINED", quarTotal[0]));
            } else if (sql.contains("state = 'QUARANTINED'") && !sql.contains("hospital_code IN (")) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getString(1)).thenReturn("xxx5");
                when(rs.getLong(2)).thenReturn(downloadSide[0]);
                handler.processRow(rs);
            }
            return null;
        };
        doAnswer(states).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, xxx5ChannelProperties(null));
        ReflectionTestUtils.setField(collector, "db360", db);
        // 拆分计数走内部 TTL 缓存：轮间把缓存戳归零模拟快照周期翻页
        Object quarCache = ReflectionTestUtils.getField(collector, "quarantineSplitCache");

        com.ykys.syncmonitor.collect.model.OverviewData first =
                ReflectionTestUtils.invokeMethod(collector, "overviewUncached");
        assertTrue(first.alerts.stream().noneMatch(a -> a.text.contains("登记面")),
                "首轮不告登记面告警: " + first.alerts);

        ReflectionTestUtils.setField(quarCache, "at", 0L);
        quarTotal[0] = 9L;
        com.ykys.syncmonitor.collect.model.OverviewData second =
                ReflectionTestUtils.invokeMethod(collector, "overviewUncached");
        assertTrue(second.alerts.stream().noneMatch(a -> a.text.contains("登记面")),
                "登记面 5→7 同样不报（口径退役）: " + second.alerts);

        ReflectionTestUtils.setField(quarCache, "at", 0L);
        downloadSide[0] = 4L;
        com.ykys.syncmonitor.collect.model.OverviewData third =
                ReflectionTestUtils.invokeMethod(collector, "overviewUncached");
        assertTrue(third.alerts.stream().noneMatch(a -> a.text.contains("登记面")),
                "下载面上移、登记面回落不重复报: " + third.alerts);
    }

    /** 归属不明（20261013 外审 F2，20261014 改名）：UNATTRIBUTED 是文件侧真缺口
     *  （image360 无该 SOP 成功行），有展示名、不进登记侧剔除集；有在库证据的
     *  ATTRIBUTION_CONFLICT 仍按登记侧指纹剔除（写侧 jar 批次分流，见 ErrorClasses）；
     *  源端已删默认剔除但可下钻（20261014 统一口径） */
    @Test void unattributedClassNamedAndVisibleInDefaultFailureView() {
        assertEquals("归属不明（文件可能未同步）", ErrorClasses.displayName("UNATTRIBUTED"));
        assertEquals("UNATTRIBUTED", ErrorClasses.classOf("归属不明（文件可能未同步）"));
        assertFalse(FailureFacets.OWNERSHIP_SIDE.contains("UNATTRIBUTED"),
                "归属不明是真文件侧缺口，不得按登记侧剔除");
        assertTrue(FailureFacets.EXCLUDE_SQL.contains("ATTRIBUTION_CONFLICT"),
                "有在库证据的归属冲突仍按登记侧指纹剔除");
        assertFalse(FailureFacets.EXCLUDE_SQL.contains("UNATTRIBUTED"),
                "UNATTRIBUTED 必须出现在默认失败视图");
        assertTrue(FailureFacets.EXCLUDE_SQL.contains("SOURCE_VANISHED"),
                "源端已删默认不出现在失败视图");
        assertTrue(FailureFacets.VANISHED_SIDE.contains("SOURCE_VANISHED"),
                "源端已删走独立隐藏集（下拉单列可下钻）");
    }

    /** 详情页状态查询形状（state, cnt 两列），与总览三列 stateRow 区分 */
    private static java.sql.ResultSet detailStateRow(String state, long count) throws java.sql.SQLException {
        java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        when(rs.getString(1)).thenReturn(state);
        when(rs.getLong(2)).thenReturn(count);
        return rs;
    }

    /** 失败原因分布行（error_class, cnt 两列；raw 可为 null＝未分类历史行） */
    private static java.sql.ResultSet facetRow(String errorClass, long count) throws java.sql.SQLException {
        java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        when(rs.getString(1)).thenReturn(errorClass);
        when(rs.getLong(2)).thenReturn(count);
        return rs;
    }

    private static long categoryValue(com.ykys.syncmonitor.collect.model.HospitalDetailData d, String name) {
        for (com.ykys.syncmonitor.collect.model.NameValue nv : d.categoryCounts) {
            if (name.equals(nv.name)) { return nv.value; }
        }
        throw new AssertionError("缺少环图分类: " + name);
    }

    /** 详情页状态明细行取值（同步状态明细表，与环图 categoryValue 区分） */
    private static long stateValue(com.ykys.syncmonitor.collect.model.HospitalDetailData d, String name) {
        for (com.ykys.syncmonitor.collect.model.NameValue nv : d.stateCounts) {
            if (name.equals(nv.name)) { return nv.value; }
        }
        throw new AssertionError("缺少状态明细行: " + name);
    }

    /** 隐藏失败类（口径 20261014）：失败明细默认视图 WHERE 带剔除片段（登记侧
     *  UK_CLAIMED/ATTRIBUTION_CONFLICT＋源端已删 SOURCE_VANISHED），显式按原因
     *  下钻走等值分支（error_class 参数）不带剔除——与 FailureFacets 剔除集同源；
     *  下钻合计>0 才会发明细查询（零失败早退）。登记侧类无展示名，等值分支
     *  永远选不中（注册失败完全不可见的 SQL 侧保障） */
    @Test void failureListSqlExcludesHiddenClassesOnlyInDefaultView() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(db.query(anyString(), org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<FailureFacets.Bucket>>any()))
                .thenReturn(java.util.Arrays.asList(
                        new FailureFacets.Bucket("xxx5", "PARSE_FAILED", 5),
                        new FailureFacets.Bucket("xxx5", "SOURCE_VANISHED", 30)));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        collector.failures(null, null, 1, 20);
        collector.failures(null, "源端已删", 1, 20);
        org.mockito.ArgumentCaptor<String> def = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<String> drill = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(db).query(def.capture(), any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(20), eq(0));
        verify(db).query(drill.capture(), any(org.springframework.jdbc.core.RowCallbackHandler.class),
                eq("SOURCE_VANISHED"), eq(20), eq(0));
        assertTrue(def.getValue().contains("NOT IN ('UK_CLAIMED','ATTRIBUTION_CONFLICT','SOURCE_VANISHED')"),
                "默认视图剔除登记侧与源端已删: " + def.getValue());
        assertFalse(drill.getValue().contains("NOT IN"), "下钻不带剔除片段: " + drill.getValue());
        assertTrue(drill.getValue().contains("a.error_class = ?"));
    }

    /** 存储写入探针：任一写/删失败必须在总览出红告警并带错误现场——"剩余空间
     *  充足但写入全失败"的历史故障形态，df 水位与 SeaweedFS 槽位都看不见这层 */
    @Test void failedWriteProbeRaisesRedOverviewAlert() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("FROM sync_scan_cursor")) {
                handler.processRow(scanRow("xxx5", 1L));
            }
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        MonitorProperties props = xxx5ChannelProperties(null);
        props.getWriteProbe().setEnabled(true);
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, props);
        WriteProbeStatus probe = new WriteProbeStatus();
        probe.record(WriteProbeStatus.failure(System.currentTimeMillis(), 812L,
                "写入 probe-3.bin 失败: 设备上没有空间"));
        ReflectionTestUtils.setField(collector, "writeProbe", probe);
        ReflectionTestUtils.setField(collector, "db360", db);
        com.ykys.syncmonitor.collect.model.OverviewData result = collector.overview();
        assertTrue(result.alerts.stream().anyMatch(a -> "red".equals(a.level)
                        && a.text.contains("存储写入探针失败") && a.text.contains("probe-3.bin")),
                "探针失败须总览红告警且带错误现场: " + result.alerts);
    }

    /** 探针看门狗：健康结果超 3 个周期无更新须黄告警（长期没测≠正常）；
     *  探针关闭整面静默 */
    @Test void staleWriteProbeShowsYellowWatchdogAndDisabledStaysSilent() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("FROM sync_scan_cursor")) {
                handler.processRow(scanRow("xxx5", 1L));
            }
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        MonitorProperties props = xxx5ChannelProperties(null);
        props.getWriteProbe().setEnabled(true);
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, props);
        WriteProbeStatus probe = new WriteProbeStatus();
        probe.record(new WriteProbeStatus.Result(
                // 阈值=3 个周期 + 2 分钟=92 分钟，放 2 小时确保跨过看门狗线
                System.currentTimeMillis() - 120 * 60_000L, true, 8, 8, 900L, null));
        ReflectionTestUtils.setField(collector, "writeProbe", probe);
        ReflectionTestUtils.setField(collector, "db360", db);
        com.ykys.syncmonitor.collect.model.OverviewData stale = collector.overview();
        assertTrue(stale.alerts.stream().anyMatch(a -> "yellow".equals(a.level)
                        && a.text.contains("写入探针") && a.text.contains("无新结果")),
                "超 3 个周期无新结果须黄告警: " + stale.alerts);
        props.getWriteProbe().setEnabled(false);
        // overview() 有 TTL 缓存，二次断言换新实例（同 props 同探针）走全新采集
        LiveCollector offCollector = new LiveCollector(mock(DataSource.class), null, props);
        ReflectionTestUtils.setField(offCollector, "writeProbe", probe);
        ReflectionTestUtils.setField(offCollector, "db360", db);
        com.ykys.syncmonitor.collect.model.OverviewData off = offCollector.overview();
        assertTrue(off.alerts.stream().noneMatch(a -> a.text.contains("写入探针")),
                "探针关闭不得制造告警: " + off.alerts);
    }

    /** 审核 M3（20260920）：首轮探测卡死（没有任何完成结果）超阈值必须黄告警，
     *  不能永远灰着"等待首轮"；阈值内正常首探等待不误报 */
    @Test void hungFirstWriteProbeAlertsAfterThresholdNotBefore() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("FROM sync_scan_cursor")) {
                handler.processRow(scanRow("xxx5", 1L));
            }
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        MonitorProperties props = xxx5ChannelProperties(null);
        props.getWriteProbe().setEnabled(true);
        WriteProbeStatus probe = new WriteProbeStatus();
        probe.beginAttempt(System.currentTimeMillis() - 10 * 60_000L);   // 10 分钟 < 92 分钟阈值
        LiveCollector early = new LiveCollector(mock(DataSource.class), null, props);
        ReflectionTestUtils.setField(early, "writeProbe", probe);
        ReflectionTestUtils.setField(early, "db360", db);
        assertTrue(early.overview().alerts.stream().noneMatch(a -> a.text.contains("写入探针")),
                "阈值内的首轮等待不误报");

        probe.beginAttempt(System.currentTimeMillis() - 120 * 60_000L);   // 2 小时：卡死
        LiveCollector hung = new LiveCollector(mock(DataSource.class), null, props);
        ReflectionTestUtils.setField(hung, "writeProbe", probe);
        ReflectionTestUtils.setField(hung, "db360", db);
        assertTrue(hung.overview().alerts.stream().anyMatch(a -> "yellow".equals(a.level)
                        && a.text.contains("首次探测") && a.text.contains("无结果")),
                "首轮卡死超阈值须黄告警: " + hung.overview().alerts);
        // 存储页同口径：接口带出首轮开始时刻（ran=false 时前端据此显示黄"首轮卡死"
        // 而非灰"等待首轮"），总览与详情页不再互相矛盾
        com.ykys.syncmonitor.collect.model.WriteProbeData detail =
                hung.storage().probe;
        assertTrue(detail.enabled && !detail.ran);
        assertTrue(detail.attemptStartedAtMs > 0, "无完成结果时也要带出首轮开始时刻");
    }

    /** xxx5 四码一卡夹具：activeCodes 传 null=缺省（=codes 全部），传集合=收窄 */
    private static MonitorProperties xxx5ChannelProperties(List<String> activeCodes) {
        MonitorProperties props = new MonitorProperties();
        MonitorProperties.Hospital xxx5 = new MonitorProperties.Hospital();
        xxx5.setCode("xxx5");
        xxx5.setName("医院5");
        xxx5.setCodes(java.util.Arrays.asList("xxx5", "xxx5_ct", "xxx5_dr", "xxx5_mri"));
        if (activeCodes != null) { xxx5.setActiveCodes(activeCodes); }
        props.setHospitals(java.util.Collections.singletonList(xxx5));
        return props;
    }

    private static java.sql.ResultSet scanRow(String code, long minutes) throws java.sql.SQLException {
        java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        when(rs.getString(1)).thenReturn(code);
        when(rs.getLong(2)).thenReturn(minutes);
        return rs;
    }

    private static java.sql.ResultSet stateRow(String code, String state, long count) throws java.sql.SQLException {
        java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        when(rs.getString(1)).thenReturn(code);
        when(rs.getString(2)).thenReturn(state);
        when(rs.getLong(3)).thenReturn(count);
        return rs;
    }

    @Test void successfulEmptyBacklogWritesSynchronizedZerosForEveryHospital() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        List<Object[]> writes = new ArrayList<>();
        when(mon.update(anyString(), any(java.sql.Timestamp.class), anyString(), anyInt())).thenAnswer(invocation -> {
            writes.add(invocation.getArguments()); return 1;
        });
        ReflectionTestUtils.invokeMethod(sampler, "sampleBacklog");
        assertEquals(3, writes.size());
        for (Object[] row : writes) {
            assertEquals(writes.get(0)[1], row[1], "Every hospital shares one timestamp");
            assertEquals(0, row[3]);
        }
    }

    /** 今日同步量重算（9-23 口径切换 + 同日审核 P1 判日修正）：单条 GROUP BY 按
     *  （院 code, last_state_changed_at 日期）聚合，按展示 code 归并（医院11 系三码归一、
     *  未配置 code 丢弃），今昨两日各写按院行 + 全局行（全局=各院行之和，页面数字
     *  自洽），覆盖式 UPSERT 幂等 */
    @Test void todayDownloadsRecomputeAggregatesLedgerCodesOverwriteUpsert() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        DataSource dsMon = mock(DataSource.class);
        java.sql.Connection connection = mock(java.sql.Connection.class);
        when(dsMon.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), dsMon, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        java.sql.Date yesterday = java.sql.Date.valueOf(java.time.LocalDate.now().minusDays(1));
        java.sql.Date today = java.sql.Date.valueOf(java.time.LocalDate.now());
        doAnswer(invocation -> {
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            for (Object[] row : new Object[][]{
                    {"xxx6", yesterday, 2L, 2L * 1024 * 1024 * 1024},
                    {"xxx8", yesterday, 3L, 3L * 1024 * 1024 * 1024},
                    {"xxx5", yesterday, 4L, 4L * 1024 * 1024 * 1024},
                    {"xxx5", today, 1L, 1L * 1024 * 1024 * 1024},
                    {"not-configured", today, 99L, 99L * 1024 * 1024 * 1024}}) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getString(1)).thenReturn((String) row[0]);
                when(rs.getDate(2)).thenReturn((java.sql.Date) row[1]);
                when(rs.getLong(3)).thenReturn((Long) row[2]);
                when(rs.getLong(4)).thenReturn((Long) row[3]);
                handler.processRow(rs);
            }
            return null;
        }).when(db).query(contains("GROUP BY j.hospital_code, DATE"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), any(java.sql.Date.class));
        List<Object[]> writes = new ArrayList<>();
        when(mon.update(contains("INSERT INTO download_daily"), any(java.sql.Date.class),
                anyString(), anyLong(), anyLong()))
                .thenAnswer(invocation -> { writes.add(invocation.getArguments()); return 1; });

        ReflectionTestUtils.invokeMethod(sampler, "recomputeTodayDownloads");

        // 今昨两日 ×（各院行 + 全局行）
        assertEquals(8, writes.size());
        java.util.Map<String, Object[]> byDayCode = new java.util.HashMap<String, Object[]>();
        for (Object[] w : writes) { byDayCode.put(w[1] + "|" + w[2], w); }
        assertEquals(9L, byDayCode.get(yesterday + "|")[3], "昨日全局行=各院行之和");
        assertEquals(9L * 1024 * 1024 * 1024, byDayCode.get(yesterday + "|")[4]);
        assertEquals(1L, byDayCode.get(today + "|")[3], "今日全局行不含未配置 code");
        assertEquals(5L, byDayCode.get(yesterday + "|xxx11")[3], "医院11 系三码聚合到展示 code");
        assertEquals(0L, byDayCode.get(today + "|xxx11")[3], "今日无推进的院写零行");
        assertEquals(0L, byDayCode.get(yesterday + "|xxx1")[3]);
        assertEquals(4L, byDayCode.get(yesterday + "|xxx5")[3]);
        for (Object[] w : writes) {
            assertTrue(((String) w[0]).contains("VALUES(files)"), "覆盖写 UPSERT（重跑不双计）: " + w[0]);
        }
    }

    /** 今日同步量文件级排除 FAILED（20260923 审核 N1）：四态检查的部分失败/源删
     *  文件不得计入——逐文件成功标记未落库（主服务 V3 扩面），文件级唯一持久
     *  事实是 FAILED，四态检查的 PENDING 行即已处置成功 */
    @Test void todayDownloadsExcludesFailedArtifactsPerFile() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        DataSource dsMon = mock(DataSource.class);
        java.sql.Connection connection = mock(java.sql.Connection.class);
        when(dsMon.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), dsMon, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        final String[] sql = new String[1];
        doAnswer(invocation -> { sql[0] = invocation.getArgument(0, String.class); return null; })
                .when(db).query(contains("GROUP BY j.hospital_code, DATE"),
                        any(org.springframework.jdbc.core.RowCallbackHandler.class), any(java.sql.Date.class));

        ReflectionTestUtils.invokeMethod(sampler, "recomputeTodayDownloads");

        assertTrue(sql[0].contains("a.state <> 'FAILED'"), "文件级排除 FAILED: " + sql[0]);
        assertTrue(sql[0].contains("j.last_state_changed_at >= ?"), "作业活动日判日: " + sql[0]);
        assertTrue(sql[0].contains(SyncStates.DOWNLOADED), "成功侧四态: " + sql[0]);
    }

    /** 今日同步量整批原子发布（20260924 外审 M24-1）：医院行写成功后全局行失败
     *  必须整批回滚——半批落库会让卡片持新值、KPI 持旧值直到下一整点；恢复后
     *  下一轮重算整批提交收敛 */
    @Test void todayDownloadsPublishesAllRowsAtomicallyOrKeepsPreviousBatch() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        DataSource dsMon = mock(DataSource.class);
        java.sql.Connection connection = mock(java.sql.Connection.class);
        when(dsMon.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), dsMon, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        java.sql.Date today = java.sql.Date.valueOf(java.time.LocalDate.now());
        doAnswer(invocation -> {
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getString(1)).thenReturn("xxx5");
            when(rs.getDate(2)).thenReturn(today);
            when(rs.getLong(3)).thenReturn(10L);
            when(rs.getLong(4)).thenReturn(10L * 1024 * 1024 * 1024);
            handler.processRow(rs);
            return null;
        }).when(db).query(contains("GROUP BY j.hospital_code, DATE"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), any(java.sql.Date.class));
        List<Object[]> writes = new ArrayList<>();
        final boolean[] globalRowFailed = {false};
        when(mon.update(contains("INSERT INTO download_daily"), any(java.sql.Date.class),
                anyString(), anyLong(), anyLong()))
                .thenAnswer(invocation -> {
                    // 当日全局行（批次末行）注入一次写失败：此前各行已在事务内执行
                    if (!globalRowFailed[0] && today.equals(invocation.getArgument(1))
                            && "".equals(invocation.getArgument(2))) {
                        globalRowFailed[0] = true;
                        throw new org.springframework.dao.QueryTimeoutException("test global-row timeout");
                    }
                    writes.add(invocation.getArguments());
                    return 1;
                });

        ReflectionTestUtils.invokeMethod(sampler, "recomputeTodayDownloads");

        verify(connection).rollback();
        verify(connection, never()).commit();
        assertEquals(7, writes.size(), "失败前 7 行均在事务内执行、随整批回滚不留半批");

        ReflectionTestUtils.invokeMethod(sampler, "recomputeTodayDownloads");
        verify(connection).commit();
        assertEquals(15, writes.size(), "恢复轮完整重发整批（7+8）并提交");
    }

    /** 监控自身累计运行时长跨重启累加（20260924）：基值每会话只加载一次——本会话
     *  检查点已入库的增量不得回流双计；累计 = 基值 + 当前 JVM 运行时长；检查点
     *  覆盖回写同式，下次启动以此为基值 */
    @Test void selfCumulativeUptimeLoadsOnceAndCheckpointsAdditively() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(db.queryForObject(anyString(), eq(Long.class))).thenReturn(1L);
        when(mon.queryForObject(anyString(), eq(Long.class))).thenReturn(1L);
        doAnswer(invocation -> {
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getLong(1)).thenReturn(360_000L);
            when(rs.getString(2)).thenReturn("2026-05-20");
            ((org.springframework.jdbc.core.RowCallbackHandler) invocation.getArgument(1)).processRow(rs);
            return null;
        }).when(mon).query(contains("FROM monitor_runtime"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        ReflectionTestUtils.setField(collector, "dbMon", mon);

        SystemData first = ReflectionTestUtils.invokeMethod(collector, "systemUncached");
        long jvmNow = java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
        assertTrue(first.self.cumulativeUptimeSeconds >= 360_000L, "累计=基值+当前 JVM，不小于基值");
        assertTrue(first.self.cumulativeUptimeSeconds <= 360_000L + jvmNow + 1);
        assertEquals("2026-05-20", first.self.cumulativeSince);

        ReflectionTestUtils.invokeMethod(collector, "systemUncached");   // 第二轮采集：不再回读
        org.mockito.ArgumentCaptor<Long> written = org.mockito.ArgumentCaptor.forClass(Long.class);
        ReflectionTestUtils.invokeMethod(collector, "checkpointSelfUptime");
        verify(mon, times(1)).query(contains("FROM monitor_runtime"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class));
        verify(mon).update(contains("INSERT INTO monitor_runtime"), written.capture());
        jvmNow = java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
        assertTrue(written.getValue() >= 360_000L && written.getValue() <= 360_000L + jvmNow + 1,
                "检查点=基值+当前 JVM（覆盖式，重启后以此为基值）: " + written.getValue());
    }

    /** 单行未落（功能首次上线）：从零起步、首次记录日记当日；检查点 UPSERT 的
     *  更新分支不改写 first_boot_at（首次记录日定格） */
    @Test void selfCumulativeUptimeStartsAtZeroWhenRowAbsent() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(db.queryForObject(anyString(), eq(Long.class))).thenReturn(1L);
        when(mon.queryForObject(anyString(), eq(Long.class))).thenReturn(1L);
        doAnswer(invocation -> null)   // 表已建但单行未落：无行回调
                .when(mon).query(contains("FROM monitor_runtime"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        ReflectionTestUtils.setField(collector, "dbMon", mon);

        SystemData data = ReflectionTestUtils.invokeMethod(collector, "systemUncached");
        long jvmNow = java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
        assertNotNull(data.self.cumulativeUptimeSeconds, "无行=零起步，不是未知");
        assertTrue(data.self.cumulativeUptimeSeconds >= 0 && data.self.cumulativeUptimeSeconds <= jvmNow + 1);
        assertEquals(java.time.LocalDate.now().toString(), data.self.cumulativeSince);

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Long> value = org.mockito.ArgumentCaptor.forClass(Long.class);
        ReflectionTestUtils.invokeMethod(collector, "checkpointSelfUptime");
        verify(mon).update(sql.capture(), value.capture());
        String upsert = sql.getValue();
        assertTrue(upsert.contains("ON DUPLICATE KEY UPDATE"), "幂等 UPSERT: " + upsert);
        assertFalse(upsert.substring(upsert.indexOf("ON DUPLICATE KEY UPDATE")).contains("first_boot_at"),
                "更新分支不得改写首次记录日: " + upsert);
        assertTrue(value.getValue() >= 0 && value.getValue() <= jvmNow + 1);
    }

    /** 趋势库读取失败：累计保持 null（页面回落本次口径，不把未知当零值）；熔断期
     *  静默不重试，半开后自动再读 */
    @Test void selfCumulativeUptimeUnreadableStaysNullAndRetriesAfterBackoff() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(db.queryForObject(anyString(), eq(Long.class))).thenReturn(1L);
        when(mon.queryForObject(anyString(), eq(Long.class))).thenReturn(1L);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("down"))
                .when(mon).query(contains("FROM monitor_runtime"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        ReflectionTestUtils.setField(collector, "dbMon", mon);

        SystemData data = ReflectionTestUtils.invokeMethod(collector, "systemUncached");
        assertNull(data.self.cumulativeUptimeSeconds);
        assertNull(data.self.cumulativeSince);
        ReflectionTestUtils.invokeMethod(collector, "systemUncached");   // 熔断期静默
        verify(mon, times(1)).query(contains("FROM monitor_runtime"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class));
        ReflectionTestUtils.setField(
                ReflectionTestUtils.getField(collector, "dbMonCircuit"), "retryAfter", 0L);   // 模拟半开
        ReflectionTestUtils.invokeMethod(collector, "systemUncached");
        verify(mon, times(2)).query(contains("FROM monitor_runtime"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class));
    }

    /** 主服务累计运行时长轮次跟踪（20260930 用户需求：跨服务重启累加、停机不计）：
     *  同轮只推进存活检查点；换启动时刻=重启，旧轮结算到最后确认存活时刻；
     *  进程消失即结算冻结；UPSERT 更新分支不得改写首次记录日 */
    @Test void serviceUptimeSettlesRestartsAndStopsWithoutRewritingFirstSeen() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        long t0 = 1_700_000_000_000L;
        doAnswer(invocation -> {
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getLong(1)).thenReturn(1000L);          // 已结算累计（不含当前轮）
            when(rs.getLong(2)).thenReturn(t0);             // 当前轮进程启动时刻
            when(rs.getString(3)).thenReturn("2026-05-20");
            when(rs.getLong(4)).thenReturn(t0 + 60_000L);   // 最后确认存活时刻
            ((org.springframework.jdbc.core.RowCallbackHandler) invocation.getArgument(1)).processRow(rs);
            return null;
        }).when(mon).query(contains("FROM service_runtime"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        List<Object[]> writes = new ArrayList<>();
        // matcher 必须带类型：裸 any() 会把 stub 绑到 update(String,Object[],int[]) 重载
        when(mon.update(contains("INSERT INTO service_runtime"), anyLong(), nullable(Long.class), nullable(String.class)))
                .thenAnswer(invocation -> {
                    // varargs 实参在 getArguments() 里可能打包为末位数组，解包成 [sql, acc, runStart]
                    Object[] raw = invocation.getArguments();
                    Object last = raw[raw.length - 1];
                    Object[] varargs = last instanceof Object[]
                            ? (Object[]) last : java.util.Arrays.copyOfRange(raw, 1, raw.length);
                    writes.add(new Object[]{raw[0], varargs[0], varargs[1]});
                    return 1;
                });
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        ReflectionTestUtils.setField(collector, "dbMon", mon);

        ReflectionTestUtils.invokeMethod(collector, "ensureServiceRuntime");
        // ① 同轮继续（重载后身份未知，锚点容忍窗内）：只推进存活检查点，累计基值不动
        ReflectionTestUtils.invokeMethod(collector, "trackServiceRun", "boot-1:1", t0, t0 + 300_000L);
        assertEquals(Long.valueOf(1000L), writes.get(0)[1]);
        assertEquals(Long.valueOf(t0), writes.get(0)[2]);
        // ② 换进程身份=服务重启：旧轮结算 [t0, 最后存活 t0+300s]，新轮从新时刻起
        ReflectionTestUtils.invokeMethod(collector, "trackServiceRun", "boot-1:2", t0 + 3_600_000L, t0 + 3_900_000L);
        assertEquals(Long.valueOf(1300L), writes.get(1)[1]);
        assertEquals(Long.valueOf(t0 + 3_600_000L), writes.get(1)[2]);
        // ③ 进程消失：当前轮结算后累计冻结、当前轮置空
        ReflectionTestUtils.invokeMethod(collector, "trackServiceRun", null, null, t0 + 4_200_000L);
        assertEquals(Long.valueOf(1600L), writes.get(2)[1]);
        assertNull(writes.get(2)[2], "停止后持久化的当前轮为 null");
        // ④ 再启动：累计基值不变、新轮重新跟踪——"停止再启动继续往上加"
        ReflectionTestUtils.invokeMethod(collector, "trackServiceRun", "boot-1:3", t0 + 5_000_000L, t0 + 5_300_000L);
        assertEquals(Long.valueOf(1600L), writes.get(3)[1]);
        assertEquals(Long.valueOf(t0 + 5_000_000L), writes.get(3)[2]);
        String upsert = (String) writes.get(3)[0];
        assertFalse(upsert.substring(upsert.indexOf("ON DUPLICATE KEY UPDATE")).contains("first_seen_at"),
                "更新分支不得改写首次记录日: " + upsert);
        // ⑤ 显示：running = 已结算 + 当前轮全长（检查点已跟踪同一轮）
        SystemData.ServiceProcess service = new SystemData.ServiceProcess();
        ReflectionTestUtils.invokeMethod(collector, "applyServiceCumulative", service, t0 + 5_000_000L);
        long expectMin = 1600L + (System.currentTimeMillis() - (t0 + 5_000_000L)) / 1000;
        assertNotNull(service.cumulativeUptimeSeconds);
        assertTrue(service.cumulativeUptimeSeconds >= expectMin, "累计=1600+当前轮全长: " + service.cumulativeUptimeSeconds);
        assertEquals("2026-05-20", service.cumulativeSince);
    }

    /** 趋势库读失败：主服务累计保持 null（页面回落只显示本次运行）；熔断期静默
     *  不重试，半开后自动再读 */
    @Test void serviceUptimeUnreadableStaysNullAndRetriesAfterBackoff() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("down"))
                .when(mon).query(contains("FROM service_runtime"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        ReflectionTestUtils.setField(collector, "dbMon", mon);

        SystemData.ServiceProcess service = new SystemData.ServiceProcess();
        ReflectionTestUtils.invokeMethod(collector, "applyServiceCumulative", service, 123L);
        assertNull(service.cumulativeUptimeSeconds);
        assertNull(service.cumulativeSince);
        ReflectionTestUtils.invokeMethod(collector, "applyServiceCumulative", service, 123L);   // 熔断期静默
        verify(mon, times(1)).query(contains("FROM service_runtime"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class));
        ReflectionTestUtils.setField(
                ReflectionTestUtils.getField(collector, "dbMonCircuit"), "retryAfter", 0L);   // 模拟半开
        ReflectionTestUtils.invokeMethod(collector, "applyServiceCumulative", service, 123L);
        verify(mon, times(2)).query(contains("FROM service_runtime"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class));
    }

    /** 单行未落（功能首次上线）：从零起步、首次记录日记当日；当前这轮从进程真实
     *  启动时刻整段计入（历史轮不可追溯，功能上线前的不计） */
    @Test void serviceUptimeStartsAtZeroWhenRowAbsent() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> null)   // 表已建但单行未落：无行回调
                .when(mon).query(contains("FROM service_runtime"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        ReflectionTestUtils.setField(collector, "dbMon", mon);

        SystemData.ServiceProcess service = new SystemData.ServiceProcess();
        long started = System.currentTimeMillis() - 120_000L;
        ReflectionTestUtils.invokeMethod(collector, "applyServiceCumulative", service, started);
        assertNotNull(service.cumulativeUptimeSeconds, "无行=零起步，不是未知");
        assertTrue(service.cumulativeUptimeSeconds >= 120L && service.cumulativeUptimeSeconds <= 180L,
                "累计含当前轮全长: " + service.cumulativeUptimeSeconds);
        assertEquals(java.time.LocalDate.now().toString(), service.cumulativeSince);
    }

    /** 基线首批读失败：不得写任何监控库行（不发布完成标记；进度表读回属查询） */
    @Test void failedBaselineReadMustNotPublishGlobalCompletionMarker() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("injected read failure"))
                .when(db).query(contains("GROUP BY j.hospital_code"),
                        any(org.springframework.jdbc.core.RowCallbackHandler.class), anyLong(), anyLong());
        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", java.sql.Date.valueOf("2026-09-16"), 100L);
        verify(mon, never()).update(anyString(), any(Object[].class));
    }

    /** 基线发布事务原子性：发布段分院行写失败→整段回滚（完成标记不出、进度
     *  留存不清）；重试不再重扫已入账区间（断点已到锚点），直接发布一次成功 */
    @Test void baselineWriteFailureRollsBackAndCanRetry() throws Exception {
        DataSource ds = mock(DataSource.class);
        java.sql.Connection connection = mock(java.sql.Connection.class);
        when(ds.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), ds, FailureFacetsTest.properties());
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        final java.util.Map<String, long[]> sim = new java.util.LinkedHashMap<>();
        doAnswer(invocation -> {
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            for (java.util.Map.Entry<String, long[]> e : sim.entrySet()) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getString(1)).thenReturn(e.getKey());
                when(rs.getLong(2)).thenReturn(e.getValue()[0]);
                when(rs.getLong(3)).thenReturn(e.getValue()[1]);
                when(rs.getLong(4)).thenReturn(e.getValue()[2]);
                when(rs.getLong(5)).thenReturn(e.getValue()[3]);
                handler.processRow(rs);
            }
            return null;
        }).when(mon).query(contains("FROM artifact_baseline_progress"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class));
        when(mon.update(startsWith("INSERT INTO artifact_baseline_progress"), anyString(), anyLong(), anyLong(), anyLong(), anyLong()))
                .thenAnswer(invocation -> {
                    long[] v = sim.computeIfAbsent(invocation.getArgument(1), k -> new long[4]);
                    v[0] += ((Number) invocation.getArgument(2)).longValue();
                    v[1] += ((Number) invocation.getArgument(3)).longValue();
                    v[2] += ((Number) invocation.getArgument(4)).longValue();
                    v[3] = ((Number) invocation.getArgument(5)).longValue();
                    return 1;
                });
        doAnswer(invocation -> {   // 单批 (0,100]：xxx5 2 文件、毛 200、副本 20
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getString(1)).thenReturn("xxx5");
            when(rs.getLong(2)).thenReturn(2L);
            when(rs.getLong(3)).thenReturn(200L);
            when(rs.getLong(4)).thenReturn(20L);
            handler.processRow(rs);
            return null;
        }).when(db).query(contains("GROUP BY j.hospital_code"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(0L), eq(100L));
        when(mon.update(anyString(), eq("xxx5"), anyLong(), anyLong(), any(java.sql.Date.class)))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("injected write failure"))
                .thenReturn(1);

        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", java.sql.Date.valueOf("2026-09-16"), 100L);
        verify(connection).rollback();
        verify(connection, times(1)).commit();   // 批进度已提交；发布段整段回滚
        verify(mon, never()).update("DELETE FROM artifact_baseline_progress");

        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", java.sql.Date.valueOf("2026-09-16"), 100L);
        verify(connection, times(2)).commit();   // 重试=发布段一次提交
        verify(db, times(1)).query(contains("GROUP BY j.hospital_code"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(0L), eq(100L));
        verify(mon, times(1)).update(contains("INSERT INTO artifact_total_v2"),
                eq(""), eq(2L), eq(180L), any(java.sql.Date.class));
        verify(mon, times(1)).update("DELETE FROM artifact_baseline_progress");
    }

    @Test void failedBacklogReadDoesNotInventZeroSamples() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("unavailable"))
                .when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        ReflectionTestUtils.invokeMethod(sampler, "sampleBacklog");
        verifyNoInteractions(mon);
    }

    @Test
    void failedTopologyRequestKeepsItsDiagnosticInCachedResult() {
        MonitorProperties.Seaweed cfg = new MonitorProperties.Seaweed();
        cfg.setMasterUrl("http://master.test:9333");
        SeaweedClient client = new SeaweedClient(cfg);
        RestTemplate http = (RestTemplate) ReflectionTestUtils.getField(client, "http");
        MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();
        server.expect(requestTo("http://master.test:9333/cluster/status"))
                .andRespond(withSuccess("{\"Leader\":\"master.test:9333\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://master.test:9333/dir/status"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        List<String> warnings = new ArrayList<>();
        SeaweedData result = client.collect(warnings);
        server.verify();
        assertTrue(result.leaderOk, "Leader discovery really succeeded");
        assertEquals(-1, result.slotMax, "Topology really failed");
        assertFalse(warnings.isEmpty(), "The HTTP failure generated a diagnostic");
        assertEquals(warnings, result.notes, "Cached/API result must retain the diagnostic");
    }

    @Test
    void leaderAloneCannotMakeUnavailableTopologyHealthy() {
        MonitorProperties properties = new MonitorProperties();
        properties.getSeaweed().setEnabled(true);
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), properties);
        SeaweedClient seaweed = mock(SeaweedClient.class);
        SeaweedData partial = new SeaweedData();
        partial.leaderOk = true;
        partial.leader = "master.test:9333";
        partial.slotMax = -1;
        partial.slotFree = -1;
        when(seaweed.collect(anyList())).thenReturn(partial);
        ReflectionTestUtils.setField(collector, "seaweed", seaweed);
        SystemData.DepStatus dep = ReflectionTestUtils.invokeMethod(collector, "seaweedDep");
        assertNotEquals("up", dep.state, "Unknown write capacity must not display a green dependency");
    }

    /** 复审 20260917 R2：书签追赶拆批——大区间按 200 万 id 一批推进，
     *  批界首尾相接、加算书签逐批前移到 upper（中间书签即断点，中断可续） */
    @Test void bookmarkCatchUpSplitsHugeRangesIntoBoundedBatches() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        DataSource dsMon = mock(DataSource.class);
        java.sql.Connection connection = mock(java.sql.Connection.class);
        when(dsMon.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        TrendSampler sampler = new TrendSampler(mock(DataSource.class), dsMon, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
        List<long[]> ranges = new ArrayList<>();
        doAnswer(invocation -> {
            ranges.add(new long[]{invocation.getArgument(2), invocation.getArgument(3)});
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getLong(1)).thenReturn(3L);
            when(rs.getLong(2)).thenReturn(100L);
            handler.processRow(rs);
            return null;
        }).when(db).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class), anyLong(), anyLong());
        List<Object[]> upserts = new ArrayList<>();
        when(mon.update(anyString(), any(java.sql.Date.class), anyString(), anyLong(), anyLong(), anyLong()))
                .thenAnswer(invocation -> { upserts.add(invocation.getArguments()); return 1; });
        ReflectionTestUtils.invokeMethod(sampler, "accumulateWindow",
                java.sql.Date.valueOf("2026-09-17"), null, "", null, 1L, 10_000_000L);
        assertEquals(5, ranges.size());
        assertEquals(5, upserts.size());
        for (int i = 0; i < 5; i++) {
            assertEquals(1L + i * 2_000_000L, ranges.get(i)[0], "批界首尾相接");
            assertEquals(Math.min(10_000_000L, 1L + (i + 1) * 2_000_000L), ranges.get(i)[1]);
            assertEquals(ranges.get(i)[1], ((Number) upserts.get(i)[5]).longValue(), "书签逐批前移");
        }
        assertEquals(10_000_000L, ranges.get(4)[1], "末批收在 upper，整窗追平");
    }

    /** 今日同步量 KPI = download_daily 当日全局行（下载完成口径，整点重算）：
     *  只读自建小表，绝不再打 sync_artifact 大表（旧实时小窗机制已随口径切换退役） */
    @Test void todayKpiReadsDownloadDailyNotBigTable() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getString(1)).thenReturn("");
            when(rs.getLong(2)).thenReturn(15L);
            when(rs.getLong(3)).thenReturn(6L * 1_073_741_824L);
            handler.processRow(rs);
            return null;
        }).when(mon).query(contains("FROM download_daily"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        ReflectionTestUtils.setField(collector, "dbMon", mon);
        com.ykys.syncmonitor.collect.model.OverviewData data =
                new com.ykys.syncmonitor.collect.model.OverviewData();
        data.kpi = new com.ykys.syncmonitor.collect.model.OverviewData.Kpi();
        data.hospitals = new ArrayList<>();
        ReflectionTestUtils.invokeMethod(collector, "fillTodayVolumes", data);
        assertEquals(15L, data.kpi.filesToday);
        assertEquals(6.0, data.kpi.bytesTodayGb);
        verify(db, never()).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class));
    }

    /** 今日同步量 KPI 与卡片同一条一致性读（20260924 外审 M24-2）：两次独立
     *  SELECT 会被整点重算事务的提交夹在中间，拼出卡片旧批/KPI 新批的混合快照
     *  并活满一个快照周期；单语句读下同一结果集必然同批 */
    @Test void todayKpiAndCardsComeFromSingleDownloadDailyRead() throws Exception {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            for (Object[] row : new Object[][]{
                    {"xxx5", 10L, 10L * 1_073_741_824L},
                    {"", 10L, 10L * 1_073_741_824L}}) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getString(1)).thenReturn((String) row[0]);
                when(rs.getLong(2)).thenReturn((Long) row[1]);
                when(rs.getLong(3)).thenReturn((Long) row[2]);
                handler.processRow(rs);
            }
            return null;
        }).when(mon).query(contains("FROM download_daily"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        ReflectionTestUtils.setField(collector, "dbMon", mon);
        com.ykys.syncmonitor.collect.model.OverviewData data =
                new com.ykys.syncmonitor.collect.model.OverviewData();
        data.kpi = new com.ykys.syncmonitor.collect.model.OverviewData.Kpi();
        com.ykys.syncmonitor.collect.model.OverviewData.HospitalCard card =
                new com.ykys.syncmonitor.collect.model.OverviewData.HospitalCard();
        card.code = "xxx5";
        data.hospitals = new ArrayList<>();
        data.hospitals.add(card);

        ReflectionTestUtils.invokeMethod(collector, "fillTodayVolumes", data);

        assertEquals(10.0, data.kpi.bytesTodayGb);
        assertEquals(Double.valueOf(10.0), card.todayGb, "卡片与 KPI 同一结果集，必然同批");
        verify(mon, times(1)).query(contains("FROM download_daily"),
                any(org.springframework.jdbc.core.RowCallbackHandler.class));
    }

    /** 各院文件量 = artifact_total_v2 分院拆分（累计量同源同口径）：只读自建小表，
     *  不再实时聚合 sync_artifact 大表；未配置的院与缺行不显示为零 */
    @Test void storageSharesComeFromSettledTotalsNotLiveScan() {
        org.springframework.jdbc.core.JdbcTemplate db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.springframework.jdbc.core.JdbcTemplate mon = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(invocation -> {
            org.springframework.jdbc.core.RowCallbackHandler handler = invocation.getArgument(1);
            for (Object[] row : new Object[][]{
                    {"xxx1", 2L * 1024 * 1024 * 1024 * 1024},
                    {"xxx11", 3L * 1024 * 1024 * 1024 * 1024},
                    {"not-configured", 1L}}) {
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(rs.getString(1)).thenReturn((String) row[0]);
                when(rs.getLong(2)).thenReturn((Long) row[1]);
                handler.processRow(rs);
            }
            return null;
        }).when(mon).query(contains("FROM artifact_total_v2"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        ReflectionTestUtils.setField(collector, "dbMon", mon);
        com.ykys.syncmonitor.collect.model.StorageData data = collector.storage();
        assertEquals(2, data.shares.size());
        assertEquals("医院1", data.shares.get(0).name);
        assertEquals(2048L, data.shares.get(0).value);
        assertEquals("医院11", data.shares.get(1).name);
        assertEquals(3072L, data.shares.get(1).value);
        verify(db, never()).query(contains("PUBLISHED"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
    }
}
