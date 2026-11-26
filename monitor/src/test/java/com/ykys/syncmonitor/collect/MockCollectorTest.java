package com.ykys.syncmonitor.collect;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;

/** mock 吞吐昼夜曲线边界：小时小数只能算一次（曾双算致 19:30 直达夜间平台、
 *  昼夜过渡提前半小时）；噪声因子是确定性纯函数，期望值用真 hash01 复算，
 *  断言只钉 night 水位（0/0.5/1）在六个边界时刻的正确性 */
class MockCollectorTest {
    @Test
    void overviewIncludesMainProcessAndOnlyActualFailureItemsInRuntimeAlerts() {
        MockCollector collector = new MockCollector(FailureFacetsTest.properties());
        com.ykys.syncmonitor.collect.model.OverviewData overview = collector.overview();
        assertEquals(collector.system().service.state, overview.mainServiceState);
        assertEquals(collector.failures(null, null, 1, 5).total.longValue(), overview.kpi.failedFiles.longValue());
        assertEquals(1L, overview.alerts.stream().filter(a -> "failure".equals(a.kind)).count());
        assertTrue(overview.alerts.stream().anyMatch(a -> "metric".equals(a.kind) && a.text.contains("扫描间隔")));
    }


    private static final double MIB = 1_048_576.0;

    private static long at(int hour, int minute) {
        return LocalDateTime.of(2026, 9, 22, hour, minute)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    /** axis 0=netRx：白天基线 6.0 MiB、夜窗 115.0 MiB（与 MockCollector.base 同源） */
    private static double expected(long t, double level) throws Exception {
        Method hash = MockCollector.class.getDeclaredMethod("hash01", long.class, long.class);
        hash.setAccessible(true);
        double noise = (Double) hash.invoke(null, t, 0L);
        return level * MIB * (0.82 + 0.36 * noise);
    }

    @Test
    void dayNightTransitionCarriesHourFraction() throws Exception {
        assertEquals(expected(at(19, 0), 6.0), MockCollector.levelAt(at(19, 0), 0), 1e-6, "19:00 仍在白天平台");
        assertEquals(expected(at(19, 30), 60.5), MockCollector.levelAt(at(19, 30), 0), 1e-6,
                "19:30 应在昼夜中点，不得提前到达夜间平台");
        assertEquals(expected(at(20, 0), 115.0), MockCollector.levelAt(at(20, 0), 0), 1e-6, "20:00 到夜窗平台");
        assertEquals(expected(at(7, 0), 115.0), MockCollector.levelAt(at(7, 0), 0), 1e-6, "07:00 仍在夜窗平台");
        assertEquals(expected(at(7, 30), 60.5), MockCollector.levelAt(at(7, 30), 0), 1e-6,
                "07:30 应在昼夜中点，不得提前回到白天");
        assertEquals(expected(at(8, 0), 6.0), MockCollector.levelAt(at(8, 0), 0), 1e-6, "08:00 回白天平台");
    }

    @Test
    void mockDoesNotInventHostUptime() {
        MockCollector collector = new MockCollector(FailureFacetsTest.properties());

        assertNull(collector.system().host.uptimeDays,
                "mock 不应把固定演示值当成主机真实开机时长");
    }
}
