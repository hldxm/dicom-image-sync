package com.ykys.syncmonitor.collect;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * 主服务运行轮次跟踪回归（20261008 外审 A1）：同轮判定必须用稳定身份
 * （bootId:startTick），不能拿每次由"当次墙钟−当次 uptime"重估的 startMs 按
 * 毫秒全等判重启——修复前同一进程 ±1ms 采样抖动每个检查点都误判一次重启，
 * 把同一轮反复结算进累计（离线回放：3 天真实运行被 43 个检查点放大到 128 天，
 * 即用户报的"运行不到十天显示 128 天"）。锚点取本轮首见估计、同轮不漂移；
 * 监控重启重载后按锚点容忍窗区分同轮与真实重启。
 */
class ServiceRuntimeTrackingTest {

    private static final long DAY = 86_400_000L;

    private LiveCollector collector;

    @BeforeEach
    void setUp() {
        collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class),
                FailureFacetsTest.properties());
        // 检查点前置形态：基值已加载、无在跟踪轮；写路径 mock 掉
        ReflectionTestUtils.setField(collector, "dbMon", mock(JdbcTemplate.class));
        ReflectionTestUtils.setField(collector, "serviceAcc", 0L);
    }

    private Object field(String name) {
        return ReflectionTestUtils.getField(collector, name);
    }

    /** 外审 A1 回放形态：进程已跑 3 天、43 个检查点间隔 5 分钟、估计值 ±1ms 抖动——
     *  修复前每个检查点都当重启结算一次（累计虚增到 ~128 天），修复后零结算 */
    @Test
    void jitteryStartEstimateNeverSettlesTheSameRunTwice() {
        long runStart = 1_700_000_000_000L;                       // 本轮首见估计
        for (int i = 0; i < 43; i++) {
            long estimate = runStart + (i % 2);                   // 交替 ±1ms 抖动
            collector.trackServiceRun("boot-1:4242", estimate, runStart + 3 * DAY + (i + 1) * 300_000L);
        }
        assertEquals(0L, field("serviceAcc"), "同轮不结算，累计不虚增（修复前此形态累计≈128 天）");
        assertEquals(runStart, field("serviceRunStartMs"), "锚点=首见估计，不随抖动漂移");
        assertEquals("boot-1:4242", field("serviceRunIdentity"));
    }

    /** 真实重启：换进程身份结算一次（到最后确认存活时刻），新轮重新跟踪且自身不结算 */
    @Test
    void realRestartSettlesOldRunExactlyOnce() {
        long t0 = 1_700_000_000_000L;
        collector.trackServiceRun("boot-1:100", t0, t0 + 3_600_000L);
        collector.trackServiceRun("boot-1:200", t0 + 7_200_000L, t0 + 7_200_000L);   // 新进程
        collector.trackServiceRun("boot-1:200", t0 + 7_200_001L, t0 + 9_000_000L);   // 新轮抖动
        assertEquals(3_600L, field("serviceAcc"), "旧轮恰结算一次（1 小时），新轮不结算");
        assertEquals(t0 + 7_200_000L, field("serviceRunStartMs"));
    }

    /** 监控重启重载同轮：锚点/最后存活时刻来自趋势库、身份未知——新估计只有毫秒
     *  抖动＝同轮继续，累计不重复加、库内锚点保留、身份补记后走全等判定 */
    @Test
    void monitorReloadSameRunContinuesWithoutSettle() {
        long anchor = 1_700_000_000_000L;
        ReflectionTestUtils.setField(collector, "serviceRunStartMs", anchor);
        ReflectionTestUtils.setField(collector, "serviceMarkMs", anchor + 3 * DAY);
        ReflectionTestUtils.setField(collector, "serviceAcc", 100L);
        collector.trackServiceRun("boot-1:4242", anchor + 2L, anchor + 3 * DAY + 300_000L);
        assertEquals(100L, field("serviceAcc"), "重载同轮不重复结算");
        assertEquals(anchor, field("serviceRunStartMs"), "保留库内锚点");
        assertEquals("boot-1:4242", field("serviceRunIdentity"), "身份补记");
    }

    /** 监控不在场期间服务重启过：重载后首个检查点锚点远超容忍窗——旧轮结算到
     *  库内最后确认存活时刻一次，新轮从新估计起 */
    @Test
    void monitorReloadAfterServiceRestartSettlesOldRunOnce() {
        long oldAnchor = 1_700_000_000_000L;
        long lastMark = oldAnchor + DAY;
        ReflectionTestUtils.setField(collector, "serviceRunStartMs", oldAnchor);
        ReflectionTestUtils.setField(collector, "serviceMarkMs", lastMark);
        ReflectionTestUtils.setField(collector, "serviceAcc", 10L);
        long newStart = oldAnchor + 5 * DAY;
        collector.trackServiceRun("boot-2:777", newStart, newStart + 60_000L);
        assertEquals(10L + DAY / 1000, field("serviceAcc"), "旧轮按最后确认存活结算一次（1 天）");
        assertEquals(newStart, field("serviceRunStartMs"));
    }

    /** 进程消失：当前轮结算后冻结；之后检查点不再变化 */
    @Test
    void processGoneSettlesAndFreezes() {
        long t0 = 1_700_000_000_000L;
        collector.trackServiceRun("boot-1:100", t0, t0 + 600_000L);
        collector.trackServiceRun(null, null, t0 + 900_000L);
        assertEquals(600L, field("serviceAcc"));
        assertNull(field("serviceRunStartMs"));
        assertNull(field("serviceRunIdentity"));
        collector.trackServiceRun(null, null, t0 + 1_200_000L);
        assertEquals(600L, field("serviceAcc"), "冻结后不再变化");
    }

    /** 重载后身份未知期间启动时刻读不出：带着现有锚点按同轮继续（少计不重计） */
    @Test
    void unreadableStartKeepsCurrentRunAfterReload() {
        long t0 = 1_700_000_000_000L;
        ReflectionTestUtils.setField(collector, "serviceRunStartMs", t0);
        ReflectionTestUtils.setField(collector, "serviceMarkMs", t0 + 300_000L);
        ReflectionTestUtils.setField(collector, "serviceAcc", 5L);
        collector.trackServiceRun(null, t0, t0 + 600_000L);
        assertEquals(5L, field("serviceAcc"));
        assertEquals(t0, field("serviceRunStartMs"));
    }

    @Test
    void missingBootIdThenRecoveryKeepsKnownIdentity() {
        long t0 = 1_700_000_000_000L;
        collector.trackServiceRun(LinuxProc.processIdentity("boot-1", 4242), t0, t0 + 3 * DAY);
        assertNull(LinuxProc.processIdentity(null, 4242));
        assertNull(LinuxProc.processIdentity("  ", 4242));
        assertNull(LinuxProc.processIdentity("boot-1", -1));
        collector.trackServiceRun(LinuxProc.processIdentity(null, 4242), t0 + 60_000L, t0 + 3 * DAY + 300_000L);
        assertEquals("boot-1:4242", field("serviceRunIdentity"));
        collector.trackServiceRun(LinuxProc.processIdentity("boot-1\n", 4242), t0, t0 + 3 * DAY + 600_000L);
        assertEquals(0L, field("serviceAcc"));
    }

    @Test
    void checkpointReloadSurvivesWallClockStepAndStillDetectsRestart() throws Exception {
        long t0 = 1_700_000_000_000L;
        JdbcTemplate db = (JdbcTemplate) field("dbMon");
        collector.trackServiceRun("boot-1:4242", t0, t0 + 3 * DAY);
        // Capture the actual persisted values, then read them through the real reload path.
        org.mockito.ArgumentCaptor<Object> acc = org.mockito.ArgumentCaptor.forClass(Object.class);
        org.mockito.ArgumentCaptor<Object> start = org.mockito.ArgumentCaptor.forClass(Object.class);
        org.mockito.ArgumentCaptor<Object> identity = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(db).update(contains("current_run_identity"), acc.capture(), start.capture(), identity.capture());
        java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        when(rs.getLong(1)).thenReturn((Long) acc.getValue());
        when(rs.getLong(2)).thenReturn((Long) start.getValue());
        when(rs.getLong(4)).thenReturn(t0 + 3 * DAY);
        when(rs.getString(5)).thenReturn((String) identity.getValue());
        doAnswer(invocation -> {
            ((RowCallbackHandler) invocation.getArgument(1)).processRow(rs);
            return null;
        }).when(db).query(contains("current_run_identity"), any(RowCallbackHandler.class));
        collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class), FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "dbMon", db);
        ReflectionTestUtils.invokeMethod(collector, "ensureServiceRuntime");
        collector.trackServiceRun("boot-1:4242", t0 + 60_000L, t0 + 3 * DAY + 300_000L);
        collector.trackServiceRun("boot-1:4242", t0 - 60_000L, t0 + 3 * DAY + 600_000L);
        assertEquals(0L, field("serviceAcc"), "Same persisted identity must not settle on clock changes");
        collector.trackServiceRun("boot-1:5000", t0 + 4 * DAY, t0 + 4 * DAY);
        assertEquals(3 * DAY / 1000 + 600L, field("serviceAcc"));
    }

    @Test
    void legacyCheckpointWithClockStepDoesNotRecountOverlappingHistory() {
        long t0 = 1_700_000_000_000L;
        ReflectionTestUtils.setField(collector, "serviceRunStartMs", t0);
        ReflectionTestUtils.setField(collector, "serviceMarkMs", t0 + 3 * DAY);
        collector.trackServiceRun("boot-1:4242", t0 + 60_000L, t0 + 3 * DAY + 300_000L);
        assertEquals(0L, field("serviceAcc"));
        assertEquals("boot-1:4242", field("serviceRunIdentity"));
    }
}
