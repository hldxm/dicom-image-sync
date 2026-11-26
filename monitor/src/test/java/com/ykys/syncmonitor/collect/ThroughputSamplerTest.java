package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.ThroughputData;
import com.ykys.syncmonitor.config.MonitorProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 吞吐趋势采样（任务书 2026-09-22）：/proc 差值速率、回绕丢轮、建表 DDL、
 *  分钟桶覆盖式幂等聚合与三档预热——采样循环本体是薄胶水（基线状态机由
 *  ratesBetween 的 null 契约钉住），不启线程单测（Windows 开发机可跑） */
class ThroughputSamplerTest {

    private static final String DISK_A = String.join("\n",
            "   8       0 sda 123 4 5678 90 111 2 3333 44 0 0",
            "   8       1 sda1 1 1 1 1 1 1 1 1 0 0");
    private static final String DISK_B = String.join("\n",
            "   8       0 sda 223 4 15678 90 211 2 13333 44 0 0",
            "   8       1 sda1 1 1 1 1 1 1 1 1 0 0");
    private static final String NET_A = String.join("\n",
            "  eth0: 700 7 0 0 0 0 0 0 300 5 0 0 0 0 0 0",
            "    lo: 999999 100 0 0 0 0 0 0 999999 100 0 0 0 0 0 0");
    private static final String NET_B = String.join("\n",
            "  eth0: 20000700 7 0 0 0 0 0 0 8000300 5 0 0 0 0 0 0",
            "    lo: 999999 100 0 0 0 0 0 0 999999 100 0 0 0 0 0 0");

    @Test
    void ratesFromProcTextSamples() {
        double[] rates = ThroughputSampler.ratesBetween(
                LinuxProc.netBytes(NET_A), LinuxProc.diskSectors(DISK_A),
                LinuxProc.netBytes(NET_B), LinuxProc.diskSectors(DISK_B), 10.0);
        // 网络：20,000,000 B / 10s、8,000,000 B / 10s；磁盘：10,000 扇区 ×512B / 10s
        assertArrayEquals(new double[]{2_000_000.0, 800_000.0, 512_000.0, 512_000.0}, rates);
    }

    @Test
    void counterWraparoundDroppedForRebaseline() {
        long[] netA = LinuxProc.netBytes(NET_B);
        long[] netB = LinuxProc.netBytes(NET_A);          // 计数器变小（重启/回绕）
        long[] diskA = LinuxProc.diskSectors(DISK_A);
        long[] diskB = LinuxProc.diskSectors(DISK_B);
        assertNull(ThroughputSampler.ratesBetween(netA, diskA, netB, diskB, 10.0), "网络计数器回落必须丢轮");
        assertNull(ThroughputSampler.ratesBetween(netB, diskB, netB, diskA, 10.0), "磁盘计数器回落必须丢轮");
        assertNull(ThroughputSampler.ratesBetween(netB, diskA, netB, diskB, 0.0), "elapsed<=0 无速率可言");
        assertNull(ThroughputSampler.ratesBetween(null, diskA, netB, diskB, 10.0), "缺样本不可估速率");
    }

    @Test
    void tablesCreatedOnFirstStart() {
        JdbcTemplate dbMon = mock(JdbcTemplate.class);
        ThroughputSampler sampler = sampler(dbMon);
        sampler.ensureTables();
        verify(dbMon).execute(contains("CREATE TABLE IF NOT EXISTS throughput_sample"));
        verify(dbMon).execute(contains("CREATE TABLE IF NOT EXISTS throughput_minute"));
    }

    /** 覆盖式 UPSERT（重算整分钟覆盖写）而非窗口加算：重跑同窗不双计——幂等由
     *  SQL 语义保证，聚合循环只负责推进书签 */
    @Test
    void minuteUpsertOverwritesInsteadOfAdding() {
        assertFalse(ThroughputSampler.MINUTE_UPSERT.contains("net_rx_avg = net_rx_avg +"),
                "分钟桶必须覆盖写，加算会让重跑双计");
        assertTrue(ThroughputSampler.MINUTE_UPSERT.contains("net_rx_avg = VALUES(net_rx_avg)"));
    }

    @Test
    void aggregationAdvancesBookmarkAndSkipsWhenCurrent() {
        JdbcTemplate dbMon = mock(JdbcTemplate.class);
        when(dbMon.queryForObject("SELECT MAX(minute) FROM throughput_minute", Timestamp.class))
                .thenReturn(null);   // 库内无桶：从原始表头开始
        doAnswer(inv -> {
            ResultSet rs = row(new Timestamp(1_700_000_020_000L),
                    100.0, 150.0, 50.0, 70.0, 10.0, 20.0, 30.0, 40.0);
            inv.getArgument(1, RowCallbackHandler.class).processRow(rs);
            return null;
        }).when(dbMon).query(anyString(), any(RowCallbackHandler.class), any(), any());
        ThroughputSampler sampler = sampler(dbMon);
        long nowMs = 1_700_000_040_000L;   // 已对齐分钟：完结分钟 = 1,699,999,980,000

        sampler.aggregateDueMinutes(nowMs);
        verify(dbMon).update(eq(ThroughputSampler.MINUTE_UPSERT),
                eq(new Timestamp(1_700_000_020_000L)),
                eq(100.0), eq(150.0), eq(50.0), eq(70.0),
                eq(10.0), eq(20.0), eq(30.0), eq(40.0));
        // 同一时刻再跑：书签已到完结分钟，不再查、不再写
        sampler.aggregateDueMinutes(nowMs);
        verify(dbMon, times(1)).query(anyString(), any(RowCallbackHandler.class), any(), any());
        verify(dbMon, times(1)).update(eq(ThroughputSampler.MINUTE_UPSERT),
                eq(new Timestamp(1_700_000_020_000L)),
                eq(100.0), eq(150.0), eq(50.0), eq(70.0),
                eq(10.0), eq(20.0), eq(30.0), eq(40.0));
    }

    /** 在途样本闸门（2026-09-23 外审 M2 终形）：起跑计数非 0（样本钟读后、落定前
     *  可被调度挂起任意久，其行时间戳无从判断是否落进封桶窗）即弃轮——不查不写
     *  不推书签，落定后的下一轮按未动书签重查覆盖（UPSERT 幂等，任意长提交延迟
     *  闭合）。直接置计数=模拟挂起中的起跑（真方法里 +1 先于钟读） */
    @Test
    void inFlightSampleGateHoldsSealUntilSettled() {
        JdbcTemplate dbMon = mock(JdbcTemplate.class);
        ThroughputSampler sampler = sampler(dbMon);
        long minute = 1_699_999_980_000L;   // 对齐分钟：桶尚未封
        ReflectionTestUtils.setField(sampler, "lastAggregatedMinuteMs", minute - 60_000L);
        ReflectionTestUtils.setField(sampler, "runningSamples", 1);   // 起跑未落定

        // 阶段一：闸门拦下——不查不写，书签不动
        sampler.aggregateDueMinutes(minute + 120_000L);
        verify(dbMon, never()).query(anyString(), any(RowCallbackHandler.class), any(), any());
        verify(dbMon, never()).update(anyString(), any(Object[].class));

        // 阶段二：样本落定（行已可见）——书签没动，查询窗从桶头起重新覆盖封桶
        ReflectionTestUtils.setField(sampler, "runningSamples", 0);
        doAnswer(inv -> {
            ResultSet rs = row(new Timestamp(minute),
                    100.0, 150.0, 50.0, 70.0, 10.0, 20.0, 30.0, 40.0);
            inv.getArgument(1, RowCallbackHandler.class).processRow(rs);
            return null;
        }).when(dbMon).query(anyString(), any(RowCallbackHandler.class), any(), any());
        sampler.aggregateDueMinutes(minute + 180_000L);
        verify(dbMon).query(anyString(), any(RowCallbackHandler.class),
                eq(new Timestamp(minute)), eq(new Timestamp(minute + 180_000L)));
        verify(dbMon).update(eq(ThroughputSampler.MINUTE_UPSERT),
                eq(new Timestamp(minute)),
                eq(100.0), eq(150.0), eq(50.0), eq(70.0),
                eq(10.0), eq(20.0), eq(30.0), eq(40.0));
    }

    /** 闸门后起跑的完整生命周期不弃轮也不污染封桶：样本在查询执行期间起跑并落定
     *  （真 insertSample，起跑登记先于钟读）——其钟读晚于闸门时刻，分钟进不了本
     *  轮已封窗（单调钟假设），桶按快照值照常封掉。对照旧水位线口径（中途变化即
     *  弃轮）：闸门把判定收敛到快照时刻一处，中途生命周期无需再拦 */
    @Test
    void midRoundSampleLifecycleDoesNotAbortOrCorruptSeal() {
        JdbcTemplate dbMon = mock(JdbcTemplate.class);
        ThroughputSampler sampler = sampler(dbMon);
        long minute = 1_699_999_980_000L;   // 对齐分钟（固定历史时刻，真样本钟读必然在窗外）
        ReflectionTestUtils.setField(sampler, "lastAggregatedMinuteMs", minute - 2 * 60_000L);
        doAnswer(inv -> {
            ResultSet rs = row(new Timestamp(minute),
                    100.0, 150.0, 50.0, 70.0, 10.0, 20.0, 30.0, 40.0);
            inv.getArgument(1, RowCallbackHandler.class).processRow(rs);
            // 查询执行期间一次完整起跑→钟读→落库→落定（真方法走真实计数路径）
            ReflectionTestUtils.invokeMethod(sampler, "insertSample",
                    (Object) new double[]{300.0, 300.0, 300.0, 300.0});
            return null;
        }).when(dbMon).query(anyString(), any(RowCallbackHandler.class), any(), any());

        sampler.aggregateDueMinutes(minute + 180_000L);

        // 中途样本确实发生了（行已插入）……
        verify(dbMon).update(contains("INSERT INTO throughput_sample"), any(Timestamp.class),
                eq(300.0), eq(300.0), eq(300.0), eq(300.0));
        // ……而本轮照常按快照封桶、书签照常推进（该样本分钟在窗外，下轮聚合）
        verify(dbMon).update(eq(ThroughputSampler.MINUTE_UPSERT),
                eq(new Timestamp(minute)),
                eq(100.0), eq(150.0), eq(50.0), eq(70.0),
                eq(10.0), eq(20.0), eq(30.0), eq(40.0));
    }

    /** 停摆数周后重启的首清可达几十万行：必须分批循环删到空，防一把 DELETE 长占锁 */
    @Test
    void retentionCleanupDeletesInBatchesUntilDrained() {
        JdbcTemplate dbMon = mock(JdbcTemplate.class);
        when(dbMon.update(contains("DELETE FROM throughput_sample"), any(Timestamp.class)))
                .thenReturn(ThroughputSampler.DELETE_BATCH, 2);
        when(dbMon.update(contains("DELETE FROM throughput_minute"), any(Timestamp.class)))
                .thenReturn(ThroughputSampler.DELETE_BATCH, 0);
        ThroughputSampler sampler = sampler(dbMon);

        sampler.cleanupIfDue(1_700_000_040_000L);

        verify(dbMon, times(2)).update(contains("DELETE FROM throughput_sample"), any(Timestamp.class));
        verify(dbMon, times(2)).update(contains("DELETE FROM throughput_minute"), any(Timestamp.class));
        verify(dbMon, times(4)).update(contains("LIMIT " + ThroughputSampler.DELETE_BATCH), any(Timestamp.class));
    }

    @Test
    void warmPublishesThreeTiersIntoCollectorSnapshot() {
        JdbcTemplate dbMon = mock(JdbcTemplate.class);
        doAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            RowCallbackHandler handler = inv.getArgument(1, RowCallbackHandler.class);
            long t = 1_700_000_000_000L;
            if (sql.contains("FROM throughput_sample")) {
                handler.processRow(row(new Timestamp(t), 11.0, 12.0, 13.0, 14.0));
            } else {
                handler.processRow(row(new Timestamp(t), 21.0, 22.0, 23.0, 24.0));
            }
            return null;
        }).when(dbMon).query(anyString(), any(RowCallbackHandler.class), any(Timestamp.class));
        LiveCollector collector = mock(LiveCollector.class);
        ThroughputSampler sampler = new ThroughputSampler(collector, mock(DataSource.class),
                new MonitorProperties());
        ReflectionTestUtils.setField(sampler, "dbMon", dbMon);

        sampler.warmTiers(1_700_000_000_000L);
        ArgumentCaptor<ThroughputData> captor = ArgumentCaptor.forClass(ThroughputData.class);
        verify(collector).publishThroughput(captor.capture());
        ThroughputData data = captor.getValue();
        Map<String, ThroughputData.Tier> tiers = data.tiers;
        assertEquals("[raw, minute, hour]", tiers.keySet().toString());
        assertEquals("24h", tiers.get("raw").span);
        assertEquals("14d", tiers.get("minute").span);
        assertEquals("180d", tiers.get("hour").span);
        assertEquals(1, tiers.get("raw").points.size());
        assertArrayEquals(new double[]{1_700_000_000_000L, 11.0, 12.0, 13.0, 14.0},
                tiers.get("raw").points.get(0));
        // minute/hour 档查询命中 minute 表桩值
        assertArrayEquals(new double[]{1_700_000_000_000L, 21.0, 22.0, 23.0, 24.0},
                tiers.get("minute").points.get(0));
        assertArrayEquals(new double[]{1_700_000_000_000L, 21.0, 22.0, 23.0, 24.0},
                tiers.get("hour").points.get(0));
        assertNotNull(data.generatedAt);
    }

    private static ResultSet row(Timestamp ts, double... values) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getTimestamp(1)).thenReturn(ts);
        for (int i = 0; i < values.length; i++) {
            when(rs.getDouble(i + 2)).thenReturn(values[i]);
        }
        return rs;
    }

    private static ThroughputSampler sampler(JdbcTemplate dbMon) {
        ThroughputSampler sampler = new ThroughputSampler(mock(LiveCollector.class),
                mock(DataSource.class), new MonitorProperties());
        ReflectionTestUtils.setField(sampler, "dbMon", dbMon);
        return sampler;
    }
}
