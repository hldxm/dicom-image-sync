package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.config.MonitorProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Date;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReplicaAccountingTest {
    private JdbcTemplate db, mon;
    private Connection connection;
    private TrendSampler sampler;
    private final Date day = Date.valueOf("2026-10-07");

    @BeforeEach void setup() throws Exception {
        db = mock(JdbcTemplate.class);
        mon = mock(JdbcTemplate.class);
        DataSource ds = mock(DataSource.class);
        connection = mock(Connection.class);
        when(ds.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        sampler = new TrendSampler(mock(DataSource.class), ds, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(sampler, "db360", db);
        ReflectionTestUtils.setField(sampler, "dbMon", mon);
    }

    @Test void alreadyReusedRowsKeepPhysicalFileCountButExcludeBytesInSameSnapshot() throws Exception {
        doAnswer(call -> {
            String sql = call.getArgument(0);
            assertTrue(sql.contains("COALESCE(r.original_size, a.file_size)"));
            ResultSet rs = mock(ResultSet.class);
            when(rs.getLong(1)).thenReturn(3L);
            when(rs.getLong(2)).thenReturn(300L);
            when(rs.getLong(3)).thenReturn(200L);
            ((RowCallbackHandler) call.getArgument(1)).processRow(rs);
            return null;
        }).when(db).query(anyString(), any(RowCallbackHandler.class), eq(10L), eq(20L));
        ReflectionTestUtils.invokeMethod(sampler, "accumulateWindow", day, null, "", null, 10L, 20L);
        verify(mon).update(startsWith("INSERT INTO artifact_daily_v2"), eq(day), eq(""), eq(3L), eq(100L), eq(20L));
        verify(mon).update(startsWith("INSERT INTO artifact_byte_window"), eq(day), eq("D"), eq(""), eq(10L), eq(20L), eq(200L));
        verify(connection).commit();
    }

    @Test void lateReuseUpdatesSettledDailyAndTotalOnceAndSurvivesRetry() throws Exception {
        long[] deducted = {0L};
        mockWindowReads(deducted, false);
        when(db.queryForObject(contains("FROM sync_artifact_reuse"), eq(Long.class), eq(10L), eq(20L))).thenReturn(100L);
        doAnswer(call -> { deducted[0] = call.getArgument(1); return 1; }).when(mon).update(
                startsWith("UPDATE artifact_byte_window SET excluded_bytes = ?"), eq(100L), eq(""), eq("D"), eq(day), eq(10L));
        ReflectionTestUtils.invokeMethod(sampler, "refreshReusedBytes");
        ReflectionTestUtils.invokeMethod(sampler, "refreshReusedBytes");
        verify(mon, times(1)).update(startsWith("UPDATE artifact_daily_v2 SET bytes"), eq(-100L), eq(day), eq(""));
        verify(mon, times(1)).update(startsWith("UPDATE artifact_total_v2 SET bytes"), eq(-100L), eq(""), eq(day));
        verify(connection, times(1)).commit();
    }

    @Test void dailyBeforeBaselineIsCorrectedWithoutDeductingTotalTwice() throws Exception {
        mockWindowReads(new long[]{0L}, true);
        when(db.queryForObject(contains("FROM sync_artifact_reuse"), eq(Long.class), eq(10L), eq(20L))).thenReturn(100L);
        when(db.queryForObject(contains("FROM sync_artifact_reuse"), eq(Long.class), eq(0L), eq(20L))).thenReturn(100L);
        ReflectionTestUtils.invokeMethod(sampler, "refreshReusedBytes");
        verify(mon, times(1)).update(startsWith("UPDATE artifact_daily_v2 SET bytes"), eq(-100L), eq(day), eq(""));
        verify(mon, times(1)).update(startsWith("UPDATE artifact_total_v2 SET bytes"), eq(-100L), eq(""), eq(day));
        verify(connection, times(2)).commit();
    }

    @Test void deductionCheckpointFailureRollsBackCountersAndCanRetry() throws Exception {
        mockWindowReads(new long[]{0L}, false);
        when(db.queryForObject(contains("FROM sync_artifact_reuse"), eq(Long.class), eq(10L), eq(20L))).thenReturn(100L);
        when(mon.update(startsWith("UPDATE artifact_byte_window SET excluded_bytes = ?"), eq(100L), eq(""), eq("D"), eq(day), eq(10L)))
                .thenThrow(new IllegalStateException("synthetic checkpoint failure")).thenReturn(1);
        ReflectionTestUtils.invokeMethod(sampler, "refreshReusedBytes");
        verify(connection).rollback();
        verify(connection, never()).commit();
        ReflectionTestUtils.invokeMethod(sampler, "refreshReusedBytes");
        verify(connection).commit();
    }

    @Test void missingOrShrinkingFactsDoNotAdvanceDeductionCheckpoint() throws Exception {
        mockWindowReads(new long[]{100L}, false);
        when(db.queryForObject(contains("FROM sync_artifact_reuse"), eq(Long.class), eq(10L), eq(20L))).thenReturn(null, 20L);
        ReflectionTestUtils.invokeMethod(sampler, "refreshReusedBytes");
        ReflectionTestUtils.invokeMethod(sampler, "refreshReusedBytes");
        verify(mon, never()).update(anyString(), any(Object[].class));
        verify(connection, never()).commit();
    }

    @Test void todayDownloadQueryExcludesReuseBytesWhileKeepingFileCount() {
        ReflectionTestUtils.invokeMethod(sampler, "recomputeTodayDownloads");
        verify(db).query(contains("SUM(CASE WHEN a.state = 'REUSED' THEN 0 ELSE a.file_size END)"),
                any(RowCallbackHandler.class), any(Date.class));
    }

    @Test void bootstrapBatchesBigRangeAndPublishesAtomicallyFromPersistedProgress() throws Exception {
        final Map<String, long[]> sim = new LinkedHashMap<>();
        simulateProgress(mon, sim);
        final List<long[]> ranges = new ArrayList<>();
        doAnswer(call -> {
            ranges.add(new long[]{((Number) call.getArgument(2)).longValue(),
                    ((Number) call.getArgument(3)).longValue()});
            RowCallbackHandler handler = call.getArgument(1);
            for (Object[] row : new Object[][]{
                    {"xxx5", 1L, 100L, 10L}, {"xxx6", 2L, 200L, 20L},
                    {"ghost", 5L, 500L, 50L}, {null, 7L, 700L, 70L}}) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getString(1)).thenReturn((String) row[0]);
                when(rs.getLong(2)).thenReturn((Long) row[1]);
                when(rs.getLong(3)).thenReturn((Long) row[2]);
                when(rs.getLong(4)).thenReturn((Long) row[3]);
                handler.processRow(rs);
            }
            return null;
        }).when(db).query(contains("GROUP BY j.hospital_code"), any(RowCallbackHandler.class), anyLong(), anyLong());
        final List<Object[]> totals = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_total_v2"), anyString(), anyLong(), anyLong(), any(Date.class)))
                .thenAnswer(call -> { totals.add(call.getArguments()); return 1; });
        final List<Object[]> windows = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_byte_window"), eq(day), eq("T"), anyString(),
                eq(0L), anyLong(), anyLong()))
                .thenAnswer(call -> { windows.add(call.getArguments()); return 1; });

        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", day, 5_000_000L);

        assertEquals(3, ranges.size(), "500 万 id 拆 3 批");
        for (int i = 0; i < 3; i++) {
            assertEquals(i == 0 ? 0L : ranges.get(i - 1)[1], ranges.get(i)[0], "批界首尾相接");
            assertEquals(i == 2 ? 5_000_000L : (i + 1) * 2_000_000L, ranges.get(i)[1]);
        }
        // 每批出现的原始台账 code（xxx5/xxx6/ghost）+ 全局行共 4 笔进度加算 × 3 批，
        // 断点随批推进（全局行批批直写=真断点）
        verify(mon, times(12)).update(startsWith("INSERT INTO artifact_baseline_progress"),
                anyString(), anyLong(), anyLong(), anyLong(), anyLong());
        assertEquals(5_000_000L, sim.get("")[3]);
        // 发布：xxx5=3 批×1 文件；xxx11 收三码之一 xxx6；xxx1 零行；全局含 ghost
        // 与孤儿行（15 文件/批×3），净字节=毛-副本
        assertEquals(4, totals.size());
        assertTotal(totals.get(0), "xxx1", 0L, 0L);
        assertTotal(totals.get(1), "xxx5", 3L, 270L);
        assertTotal(totals.get(2), "xxx11", 6L, 540L);
        assertTotal(totals.get(3), "", 45L, 4050L);
        assertEquals(4, windows.size());
        for (Object[] w : windows) {
            assertEquals(0L, ((Number) w[4]).longValue(), "T 窗整段从 0 起");
            assertEquals(5_000_000L, ((Number) w[5]).longValue(), "T 窗右沿=锚点");
        }
        verify(mon).update("DELETE FROM artifact_baseline_progress");
        verify(connection, times(4)).commit();   // 3 批 + 1 发布，各自成对提交
    }

    /** 基线断点续跑：第 3 批大表读失败——前两批进度已落库、不发布（无 totals、
     *  无完成标记、不清进度）；重入从进度右沿续扫剩余批，已入账区间不重扫，
     *  发布值=两次运行累计，整段恰计一次 */
    @Test void bootstrapResumesFromProgressRightEdgeAfterMidRunFailure() throws Exception {
        final Map<String, long[]> sim = new LinkedHashMap<>();
        simulateProgress(mon, sim);
        final List<long[]> ranges = new ArrayList<>();
        final boolean[] failLastBatch = {true};
        doAnswer(call -> {
            if (failLastBatch[0] && ((Number) call.getArgument(3)).longValue() >= 5_000_000L) {
                throw new org.springframework.dao.DataAccessResourceFailureException("mid-run connection loss");
            }
            ranges.add(new long[]{((Number) call.getArgument(2)).longValue(),
                    ((Number) call.getArgument(3)).longValue()});
            RowCallbackHandler handler = call.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn("xxx5");
            when(rs.getLong(2)).thenReturn(1L);
            when(rs.getLong(3)).thenReturn(100L);
            when(rs.getLong(4)).thenReturn(10L);
            handler.processRow(rs);
            return null;
        }).when(db).query(contains("GROUP BY j.hospital_code"), any(RowCallbackHandler.class), anyLong(), anyLong());
        final List<Object[]> totals = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_total_v2"), anyString(), anyLong(), anyLong(), any(Date.class)))
                .thenAnswer(call -> { totals.add(call.getArguments()); return 1; });

        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", day, 5_000_000L);

        assertEquals(2, ranges.size(), "中断前两批已入库");
        assertTrue(totals.isEmpty(), "读失败不得发布任何 totals");
        assertEquals(4_000_000L, sim.get("")[3], "断点=已完成批右沿");
        verify(mon, never()).update("DELETE FROM artifact_baseline_progress");

        failLastBatch[0] = false;
        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", day, 5_000_000L);

        assertEquals(3, ranges.size(), "重入只补剩余一批");
        assertEquals(4_000_000L, ranges.get(2)[0], "从断点续扫，不重扫已入账区间");
        assertTotal(totals.get(1), "xxx5", 3L, 270L);
        assertTotal(totals.get(3), "", 3L, 270L);
        verify(mon, times(1)).update("DELETE FROM artifact_baseline_progress");
        verify(connection, times(4)).commit();   // 首跑 2 批 + 续跑 1 批 + 发布 1
    }

    /** R2（2026-10-08 外审）：基线中断后新增监控医院（其台账 code 已有历史）再
     *  续跑——进度按原始台账 code 记账、发布时才按当前配置映射：新院领到完整
     *  历史（前段 10 + 尾段 1 = 11），而不是只有断点后的尾段 1 冒充完整基线 */
    @Test void bootstrapResumeAfterLateHospitalConfigPublishesItsFullHistory() throws Exception {
        final Map<String, long[]> sim = new LinkedHashMap<>();
        simulateProgress(mon, sim);
        final List<Object[]> totals = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_total_v2"), anyString(), anyLong(), anyLong(), any(Date.class)))
                .thenAnswer(call -> { totals.add(call.getArguments()); return 1; });
        // 首跑：xxx3 尚未配置——原始 code 前段照样落进度；第 2 批读失败中断
        doAnswer(call -> {
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn("xxx3");
            when(rs.getLong(2)).thenReturn(10L);
            when(rs.getLong(3)).thenReturn(1000L);
            when(rs.getLong(4)).thenReturn(100L);
            ((RowCallbackHandler) call.getArgument(1)).processRow(rs);
            return null;
        }).when(db).query(contains("GROUP BY j.hospital_code"),
                any(RowCallbackHandler.class), eq(0L), eq(2_000_000L));
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("interrupted mid-run"))
                .doAnswer(call -> {
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString(1)).thenReturn("xxx3");
                    when(rs.getLong(2)).thenReturn(1L);
                    when(rs.getLong(3)).thenReturn(10L);
                    when(rs.getLong(4)).thenReturn(1L);
                    ((RowCallbackHandler) call.getArgument(1)).processRow(rs);
                    return null;
                })
                .when(db).query(contains("GROUP BY j.hospital_code"),
                        any(RowCallbackHandler.class), eq(2_000_000L), eq(3_000_000L));

        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", day, 3_000_000L);

        assertEquals(10L, sim.get("xxx3")[0], "未配置院的原始 code 前段照落进度");
        assertTrue(totals.isEmpty(), "中断不得发布");

        // 中断后监控配置新增 xxx3 → 续跑：尾段 +1 文件，发布按当前配置映射全量
        MonitorProperties props = FailureFacetsTest.properties();
        MonitorProperties.Hospital late = new MonitorProperties.Hospital();
        late.setCode("xxx3");
        late.setName("医院3");
        List<MonitorProperties.Hospital> hospitals = new ArrayList<>(props.getHospitals());
        hospitals.add(late);
        props.setHospitals(hospitals);
        ReflectionTestUtils.setField(sampler, "properties", props);

        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", day, 3_000_000L);

        boolean published = false;
        for (Object[] row : totals) {
            if ("xxx3".equals(row[1])) {
                published = true;
                assertEquals(11L, ((Number) row[2]).longValue(), "新院=完整历史 10+1，不是尾段 1");
                assertEquals(909L, ((Number) row[3]).longValue(), "净字节=(1000+10)-(100+1)");
            }
        }
        assertTrue(published, "发布包含新增医院行");
        verify(mon, times(1)).update("DELETE FROM artifact_baseline_progress");
    }

    /** R1（2026-10-08 外审）：基线是小时级长任务，不得占用公共调度线程——结算
     *  只交发独立执行器即返回（交发时不跑批）；在途防重入不重复提交；任务执行
     *  前复核全局完成标记，提交与执行之间被完成的形态不重扫 */
    @Test void baselineHandsOffToDedicatedExecutorAndGuardsReentry() throws Exception {
        final List<Runnable> submitted = new ArrayList<>();
        ReflectionTestUtils.setField(sampler, "baselineExecutor",
                (java.util.concurrent.Executor) submitted::add);

        ReflectionTestUtils.invokeMethod(sampler, "submitBaseline", day, 100L);
        assertEquals(1, submitted.size(), "基线任务交发独立执行器");
        verify(db, never()).query(contains("GROUP BY j.hospital_code"),
                any(RowCallbackHandler.class), anyLong(), anyLong());

        ReflectionTestUtils.invokeMethod(sampler, "submitBaseline", day, 100L);
        assertEquals(1, submitted.size(), "在途防重入，不重复提交");

        // 首次任务在执行器线程跑：趋势库进度读失败→聚合中止、不发布（零批次扫描）
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("monitor db down"))
                .when(mon).query(contains("FROM artifact_baseline_progress"),
                        any(RowCallbackHandler.class));
        submitted.get(0).run();
        verify(mon, never()).update(contains("INSERT INTO artifact_total_v2"), anyString(),
                anyLong(), anyLong(), any(Date.class));

        when(mon.queryForObject(contains("SELECT COUNT(*) FROM artifact_total_v2"),
                eq(Integer.class), eq(""))).thenReturn(1);
        ReflectionTestUtils.invokeMethod(sampler, "submitBaseline", day, 100L);
        assertEquals(2, submitted.size(), "前次任务已结束，防重入解锁");
        submitted.get(1).run();
        // 提交与执行之间已完成：任务自查完成标记直接返回，全程零批次扫描
        verify(db, never()).query(contains("GROUP BY j.hospital_code"),
                any(RowCallbackHandler.class), anyLong(), anyLong());
    }

    /** R1（2026-10-08 外审）：末段发布必须回 TrendSampler 监视器——统计修正
     *  （refreshReusedBytes）持监视器快照窗口期间，后台基线扫描已完成也不得
     *  写 totals（修复前发布与扣回无串行边界，扣回按无 T 窗的过期快照把发布
     *  已净扣的副本字节再扣一遍，累计永久低估无自愈）；监视器释放后发布完成 */
    @Test void baselinePublishWaitsForSamplerMonitorHeldByStatisticsCorrection() throws Exception {
        final Map<String, long[]> sim = new LinkedHashMap<>();
        simulateProgress(mon, sim);
        final java.util.concurrent.CountDownLatch batchDone = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch totalsWritten = new java.util.concurrent.CountDownLatch(1);
        doAnswer(call -> { batchDone.countDown(); return 1; })
                .when(mon).update(startsWith("INSERT INTO artifact_baseline_progress"),
                        anyString(), anyLong(), anyLong(), anyLong(), anyLong());
        when(mon.update(contains("INSERT INTO artifact_total_v2"), anyString(), anyLong(), anyLong(), any(Date.class)))
                .thenAnswer(call -> { totalsWritten.countDown(); return 1; });
        doAnswer(call -> {
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn("xxx5");
            when(rs.getLong(2)).thenReturn(1L);
            when(rs.getLong(3)).thenReturn(100L);
            when(rs.getLong(4)).thenReturn(10L);
            ((RowCallbackHandler) call.getArgument(1)).processRow(rs);
            return null;
        }).when(db).query(contains("GROUP BY j.hospital_code"), any(RowCallbackHandler.class), anyLong(), anyLong());

        final java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);
        final RuntimeException[] failure = new RuntimeException[1];
        Thread worker = new Thread(() -> {
            try {
                ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", day, 10L);
            } catch (RuntimeException e) {
                failure[0] = e;
            } finally {
                finished.countDown();
            }
        });
        synchronized (sampler) {   // 模拟 refreshReusedBytes：持监视器快照+扣回进行中
            worker.start();
            assertTrue(batchDone.await(5, java.util.concurrent.TimeUnit.SECONDS), "后台批扫描应先完成");
            assertFalse(totalsWritten.await(500, java.util.concurrent.TimeUnit.MILLISECONDS),
                    "统计修正持监视器期间，基线发布不得写 totals（R1 竞争）");
        }
        assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS), "监视器释放后发布应完成");
        assertTrue(totalsWritten.await(1, java.util.concurrent.TimeUnit.SECONDS), "发布最终落 totals");
        assertNull(failure[0], "后台基线不得异常收场");
    }

    /** R2（2026-10-08 外审）：旧版进度按展示 code 记账（医院11 归并行 xxx11），
     *  新版按原始台账 code 解释同表同列——续跑甄别到旧格式（落库 fmt 标记）
     *  即弃用全部进度从 0 全量重扫（基线是绝对值发布，重扫只费时不失正确），
     *  不得拿旧断点只扫尾段、发布时把旧聚合行丢在映射之外 */
    @Test void legacyDisplayKeyedProgressIsDiscardedAndRescannedFromZero() throws Exception {
        final Map<String, long[]> sim = new LinkedHashMap<>();
        simulateProgress(mon, sim);
        // 旧版（分批首版）遗留：xxx11 展示聚合行 10 文件/1000 字节＋全局行，断点 2M
        sim.put("xxx11", new long[]{10L, 1000L, 0L, 2_000_000L});
        sim.put("", new long[]{10L, 1000L, 0L, 2_000_000L});
        when(mon.queryForObject(contains("artifact_baseline_progress WHERE fmt"), eq(Integer.class)))
                .thenReturn(1);
        doAnswer(call -> { sim.clear(); return 0; })
                .when(mon).update("DELETE FROM artifact_baseline_progress");
        final List<long[]> ranges = new ArrayList<>();
        doAnswer(call -> {
            ranges.add(new long[]{((Number) call.getArgument(2)).longValue(),
                    ((Number) call.getArgument(3)).longValue()});
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn("xxx6");
            when(rs.getLong(2)).thenReturn(1L);
            when(rs.getLong(3)).thenReturn(100L);
            when(rs.getLong(4)).thenReturn(10L);
            ((RowCallbackHandler) call.getArgument(1)).processRow(rs);
            return null;
        }).when(db).query(contains("GROUP BY j.hospital_code"), any(RowCallbackHandler.class), anyLong(), anyLong());
        final List<Object[]> totals = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_total_v2"), anyString(), anyLong(), anyLong(), any(Date.class)))
                .thenAnswer(call -> { totals.add(call.getArguments()); return 1; });

        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", day, 3_000_000L);

        assertEquals(0L, ranges.get(0)[0], "旧格式进度弃用后从 0 全量重扫");
        assertEquals(2, ranges.size(), "300 万 id 两批（旧断点 2M 已弃）");
        // xxx11=两批 xxx6 之和（2 文件、200-20 字节）——不是被丢弃的旧聚合行 10，
        // 也不是修复前只扫尾段的 1 文件
        for (Object[] row : totals) {
            if ("xxx11".equals(row[1])) {
                assertEquals(2L, ((Number) row[2]).longValue());
                assertEquals(180L, ((Number) row[3]).longValue());
            }
        }
        verify(mon, times(2)).update("DELETE FROM artifact_baseline_progress");   // 甄别弃用＋发布清场
    }

    /** R2 漏检方向（2026-10-09 外审）：旧格式甄别不得依赖当前配置键名——升级
     *  时展示 code 改名（xxx11→shanghai、三台账 code 与历史不变），旧键 xxx11
     *  不在当前配置里，键名推断看不见；格式以落库 fmt 标记为准，改名后照样
     *  弃用全部进度从 0 重扫，不得只扫尾段把旧前段丢在发布映射之外 */
    @Test void legacyProgressIsDetectedByFormatMarkerEvenAfterDisplayRename() throws Exception {
        final Map<String, long[]> sim = new LinkedHashMap<>();
        simulateProgress(mon, sim);
        sim.put("xxx11", new long[]{10L, 1000L, 0L, 2_000_000L});
        sim.put("", new long[]{10L, 1000L, 0L, 2_000_000L});
        when(mon.queryForObject(contains("artifact_baseline_progress WHERE fmt"), eq(Integer.class)))
                .thenReturn(1);
        doAnswer(call -> { sim.clear(); return 0; })
                .when(mon).update("DELETE FROM artifact_baseline_progress");
        // 改名后配置：展示 shanghai、同一组台账 code，历史台账不变
        MonitorProperties props = FailureFacetsTest.properties();
        List<MonitorProperties.Hospital> hospitals = new ArrayList<>();
        for (MonitorProperties.Hospital h : props.getHospitals()) {
            if ("xxx11".equals(h.getCode())) { h.setCode("shanghai"); }
            hospitals.add(h);
        }
        props.setHospitals(hospitals);
        ReflectionTestUtils.setField(sampler, "properties", props);
        final List<long[]> ranges = new ArrayList<>();
        doAnswer(call -> {
            ranges.add(new long[]{((Number) call.getArgument(2)).longValue(),
                    ((Number) call.getArgument(3)).longValue()});
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn("xxx6");
            when(rs.getLong(2)).thenReturn(1L);
            when(rs.getLong(3)).thenReturn(100L);
            when(rs.getLong(4)).thenReturn(10L);
            ((RowCallbackHandler) call.getArgument(1)).processRow(rs);
            return null;
        }).when(db).query(contains("GROUP BY j.hospital_code"), any(RowCallbackHandler.class), anyLong(), anyLong());
        final List<Object[]> totals = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_total_v2"), anyString(), anyLong(), anyLong(), any(Date.class)))
                .thenAnswer(call -> { totals.add(call.getArguments()); return 1; });

        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", day, 3_000_000L);

        assertEquals(0L, ranges.get(0)[0], "格式标记甄别不依赖键名，改名后照样从 0 全量重扫");
        assertEquals(2, ranges.size(), "旧断点 2M 已弃，300 万 id 两批扫完");
        for (Object[] row : totals) {
            if ("shanghai".equals(row[1])) {
                assertEquals(2L, ((Number) row[2]).longValue(), "新院名领到完整重扫历史");
                assertEquals(180L, ((Number) row[3]).longValue());
            }
        }
        verify(mon, times(2)).update("DELETE FROM artifact_baseline_progress");
    }

    @Test void rawCodeNamedLikeDisplayCodeIsNotMistakenForLegacyFormat() throws Exception {
        final Map<String, long[]> sim = new LinkedHashMap<>();
        simulateProgress(mon, sim);
        // 新版已落进度：原始 code 恰与展示 code 同名 xxx11＋全局行，断点 2M
        sim.put("xxx11", new long[]{1L, 100L, 10L, 2_000_000L});
        sim.put("", new long[]{1L, 100L, 10L, 2_000_000L});
        when(mon.queryForObject(contains("artifact_baseline_progress WHERE fmt"), eq(Integer.class)))
                .thenReturn(0);
        final List<long[]> ranges = new ArrayList<>();
        doAnswer(call -> {
            ranges.add(new long[]{((Number) call.getArgument(2)).longValue(),
                    ((Number) call.getArgument(3)).longValue()});
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn("xxx6");
            when(rs.getLong(2)).thenReturn(1L);
            when(rs.getLong(3)).thenReturn(100L);
            when(rs.getLong(4)).thenReturn(10L);
            ((RowCallbackHandler) call.getArgument(1)).processRow(rs);
            return null;
        }).when(db).query(contains("GROUP BY j.hospital_code"), any(RowCallbackHandler.class), anyLong(), anyLong());
        final List<Object[]> totals = new ArrayList<>();
        when(mon.update(contains("INSERT INTO artifact_total_v2"), anyString(), anyLong(), anyLong(), any(Date.class)))
                .thenAnswer(call -> { totals.add(call.getArguments()); return 1; });

        ReflectionTestUtils.invokeMethod(sampler, "bootstrapTotals", day, 3_000_000L);

        assertEquals(2_000_000L, ranges.get(0)[0], "同名原始行是新版进度，从断点续跑不重扫");
        assertEquals(1, ranges.size(), "只补尾段一批");
        // 仅发布清场一次，无甄别误伤清表
        verify(mon, times(1)).update("DELETE FROM artifact_baseline_progress");
        // 同名原始行不在 ledgerCodes 只进全局；分院=尾段 xxx6；全局=前段＋尾段
        for (Object[] row : totals) {
            if ("xxx11".equals(row[1])) {
                assertEquals(1L, ((Number) row[2]).longValue());
                assertEquals(90L, ((Number) row[3]).longValue());
            }
            if ("".equals(row[1])) {
                assertEquals(2L, ((Number) row[2]).longValue());
                assertEquals(180L, ((Number) row[3]).longValue());
            }
        }
    }

    private static void assertTotal(Object[] row, String code, long files, long bytes) {
        assertEquals(code, row[1]);
        assertEquals(files, ((Number) row[2]).longValue());
        assertEquals(bytes, ((Number) row[3]).longValue());
    }

    /** 进度表内存模拟：读回按 sim 服务、加算 UPSERT 并入 sim（last_id 直写） */
    private void simulateProgress(JdbcTemplate mon, final Map<String, long[]> sim) throws Exception {
        doAnswer(call -> {
            RowCallbackHandler handler = call.getArgument(1);
            for (Map.Entry<String, long[]> e : sim.entrySet()) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getString(1)).thenReturn(e.getKey());
                when(rs.getLong(2)).thenReturn(e.getValue()[0]);
                when(rs.getLong(3)).thenReturn(e.getValue()[1]);
                when(rs.getLong(4)).thenReturn(e.getValue()[2]);
                when(rs.getLong(5)).thenReturn(e.getValue()[3]);
                handler.processRow(rs);
            }
            return null;
        }).when(mon).query(contains("FROM artifact_baseline_progress"), any(RowCallbackHandler.class));
        when(mon.update(startsWith("INSERT INTO artifact_baseline_progress"), anyString(), anyLong(), anyLong(), anyLong(), anyLong()))
                .thenAnswer(call -> {
                    long[] v = sim.computeIfAbsent(call.getArgument(1), k -> new long[4]);
                    v[0] += ((Number) call.getArgument(2)).longValue();
                    v[1] += ((Number) call.getArgument(3)).longValue();
                    v[2] += ((Number) call.getArgument(4)).longValue();
                    v[3] = ((Number) call.getArgument(5)).longValue();
                    return 1;
                });
    }

    private void mockWindowReads(long[] deducted, boolean includeBaseline) throws Exception {
        doAnswer(call -> {
            RowCallbackHandler handler = call.getArgument(1);
            List<Object[]> windows = new ArrayList<>();
            windows.add(new Object[]{"D", 10L, deducted[0]});
            if (includeBaseline) windows.add(new Object[]{"T", 0L, 0L});
            for (Object[] w : windows) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getDate(1)).thenReturn(day);
                when(rs.getString(2)).thenReturn((String) w[0]);
                when(rs.getString(3)).thenReturn("");
                when(rs.getLong(4)).thenReturn((Long) w[1]);
                when(rs.getLong(5)).thenReturn(20L);
                when(rs.getLong(6)).thenReturn((Long) w[2]);
                handler.processRow(rs);
            }
            return null;
        }).when(mon).query(contains("FROM artifact_byte_window"), any(RowCallbackHandler.class));
    }
}
