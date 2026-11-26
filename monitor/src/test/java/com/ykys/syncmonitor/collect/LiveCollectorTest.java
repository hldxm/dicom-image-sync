package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.OverviewData;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** safeCmdline 脱敏（第三轮审核 P3-1）：/api/system 无认证，命令行上的凭据必须被掩掉；
 *  今日量 KPI = download_daily 当日全局行（2026-09-23 口径切换：下载完成四态、
 *  TrendSampler 整点重算覆盖写，读侧只打自建小表） */
class LiveCollectorTest {

    @Test
    void plainCommandSurvivesUnchanged() {
        assertEquals("java -Xms4g -Xmx4g -jar /opt/xxx-sync/sync-main.jar --spring.profiles.active=prod",
                LiveCollector.safeCmdline(
                        "java -Xms4g -Xmx4g -jar /opt/xxx-sync/sync-main.jar --spring.profiles.active=prod"));
    }

    @Test
    void dashDValuesMaskedKeyNameKept() {
        assertEquals("java -Ddb.password=*** -jar app.jar",
                LiveCollector.safeCmdline("java -Ddb.password=hunter2 -jar app.jar"));
        assertEquals("java -D*** -jar app.jar",
                LiveCollector.safeCmdline("java -Dflag -jar app.jar"));
    }

    @Test
    void secretKeywordsMaskedEvenWithoutDashD() {
        assertEquals("java --db.password=*** -jar app.jar",
                LiveCollector.safeCmdline("java --db.password=hunter2 -jar app.jar"));
        assertEquals("java --client-secret=*** --token=*** app.jar",
                LiveCollector.safeCmdline("java --client-secret=abc --token=xyz app.jar"));
    }

    @Test
    void lengthCappedWithEllipsis() {
        String longCmd = "java -Xms4g -jar /very/long/path/" + repeat("a", 400) + ".jar";
        String masked = LiveCollector.safeCmdline(longCmd);
        assertTrue(masked.length() <= 161, "capped to 160 + ellipsis, got " + masked.length());
        assertTrue(masked.endsWith("…"));
    }

    @Test
    void nullAndEmptyPassThrough() {
        assertNull(LiveCollector.safeCmdline(null));
        assertEquals("", LiveCollector.safeCmdline(""));
    }

    @Test
    void separatedCredentialValuesAreAlsoMasked() {
        assertEquals("java -jar app.jar *** *** *** ***",
                LiveCollector.safeCmdline("java -jar app.jar --password hidden-value --api-token hidden-token"));
    }

    @Test
    void todayKpiReadsDownloadDailyGlobalRow() {
        JdbcTemplate db360 = mock(JdbcTemplate.class);
        JdbcTemplate dbMon = mock(JdbcTemplate.class);
        // download_daily 当日行：全局行 15 个 / 6 GiB（口径=当日完成下载解析的检查文件）
        doAnswer(inv -> {
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn("");
            when(rs.getLong(2)).thenReturn(15L);
            when(rs.getLong(3)).thenReturn(6L * 1_073_741_824L);
            inv.getArgument(1, RowCallbackHandler.class).processRow(rs);
            return null;
        }).when(dbMon).query(anyString(), any(RowCallbackHandler.class));

        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class),
                FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db360);
        ReflectionTestUtils.setField(collector, "dbMon", dbMon);
        OverviewData data = new OverviewData();
        data.kpi = new OverviewData.Kpi();
        data.hospitals = new ArrayList<>();
        ReflectionTestUtils.invokeMethod(collector, "fillTodayVolumes", data);
        assertEquals(Long.valueOf(15L), data.kpi.filesToday);
        assertEquals(Double.valueOf(6.0), data.kpi.bytesTodayGb);
        // 单条一致性读（20260924 外审 M24-2）：KPI 与卡片行同一次 SELECT 取回
        verify(dbMon, org.mockito.Mockito.times(1)).query(
                org.mockito.ArgumentMatchers.contains("FROM download_daily"), any(RowCallbackHandler.class));
        verify(db360, never()).query(anyString(), any(RowCallbackHandler.class));
        verify(db360, never()).queryForObject(anyString(), any(Class.class));
    }

    /** 行未建立（部署首个整点前）：KPI 保持 null，页面显示 —，不显示为零 */
    @Test
    void todayKpiStaysNullBeforeFirstHourlyRow() {
        JdbcTemplate db360 = mock(JdbcTemplate.class);
        JdbcTemplate dbMon = mock(JdbcTemplate.class);
        doAnswer(inv -> null).when(dbMon).query(anyString(), any(RowCallbackHandler.class));

        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class),
                FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db360);
        ReflectionTestUtils.setField(collector, "dbMon", dbMon);
        OverviewData data = new OverviewData();
        data.kpi = new OverviewData.Kpi();
        data.hospitals = new ArrayList<>();
        ReflectionTestUtils.invokeMethod(collector, "fillTodayVolumes", data);
        assertNull(data.kpi.filesToday);
        assertNull(data.kpi.bytesTodayGb);
    }

    /** 熔断跳闸按异常类别如实标注（9-22 生产教训：查询超时被横幅误报"连接失败"） */
    @Test
    void circuitLabelClassifiesTimeoutVsConnectionLoss() {
        LiveCollector.Circuit timeout = new LiveCollector.Circuit();
        LiveCollector.tripIfConnFailure(timeout,
                new org.springframework.dao.QueryTimeoutException("Statement cancelled after 10001 ms"));
        assertTrue(timeout.open());
        assertEquals("查询超时", timeout.label());
        assertTrue(timeout.note().contains("Statement cancelled"));

        LiveCollector.Circuit conn = new LiveCollector.Circuit();
        LiveCollector.tripIfConnFailure(conn,
                new org.springframework.dao.DataAccessResourceFailureException("Connection refused"));
        assertEquals("连接失败", conn.label());

        LiveCollector.Circuit transientErr = new LiveCollector.Circuit();
        LiveCollector.tripIfConnFailure(transientErr,
                new org.springframework.dao.TransientDataAccessResourceException("deadlock"));
        assertEquals("暂时性异常", transientErr.label());

        LiveCollector.Circuit untouched = new LiveCollector.Circuit();
        LiveCollector.tripIfConnFailure(untouched,
                new org.springframework.jdbc.BadSqlGrammarException("query", "SELECT oops", new SQLException()));
        assertFalse(untouched.open(), "SQL 语义错误不触发熔断");
    }

    @Test
    void timeoutBannerTellsTheTruthNotConnectionFailure() {
        LiveCollector collector = new LiveCollector(mock(DataSource.class), mock(DataSource.class),
                FailureFacetsTest.properties());
        LiveCollector.Circuit circuit = new LiveCollector.Circuit();
        LiveCollector.tripIfConnFailure(circuit,
                new org.springframework.dao.QueryTimeoutException("Statement cancelled after 10001 ms"));
        ReflectionTestUtils.setField(collector, "db360Circuit", circuit);
        List<String> warnings = new ArrayList<String>();
        assertFalse((Boolean) ReflectionTestUtils.invokeMethod(collector, "db360Usable", warnings));
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).startsWith("360 库查询超时（"), warnings.get(0));
        assertFalse(warnings.get(0).contains("连接失败"), warnings.get(0));
        assertTrue(warnings.get(0).contains("约 2 分钟后自动重试"));
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder(n * s.length());
        for (int i = 0; i < n; i++) { sb.append(s); }
        return sb.toString();
    }
}
