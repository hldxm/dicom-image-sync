package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.StorageData;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CapacityProjectionTest {
    private static final long HOUR = 3_600_000L;
    private static final long NOW = 1_800_000_000_000L;
    private StorageData.FsUsage fs() {
        StorageData.FsUsage fs = new StorageData.FsUsage();
        fs.totalGb = 1000;
        fs.usedGb = 700;
        fs.freeGb = 300;
        fs.percent = 70;
        return fs;
    }
    private List<CapacityProjection.Sample> samples(double hourlyGrowth, int hours) {
        List<CapacityProjection.Sample> result = new ArrayList<>();
        for (int hour = 0; hour <= hours; hour++) {
            result.add(new CapacityProjection.Sample(NOW - (hours - hour) * HOUR,
                    1000, 500 + hour * hourlyGrowth));
        }
        return result;
    }

    @Test void positiveGrowthUsesTimestampsNotDescendingRowCount() {
        List<CapacityProjection.Sample> rows = samples(2, 48);
        Collections.reverse(rows); // SQL returns newest first.
        StorageData.Projection p = CapacityProjection.calculate(fs(), rows, NOW);
        assertEquals("ready", p.status);
        assertEquals(48.0, p.growthGbPerDay7d, 0.0001);
        assertEquals(6.25, p.daysLeft, 0.0001);
        assertEquals(48.0, p.observedHours);
        assertEquals(49, p.sampleCount);
    }

    @Test void irregularIntervalsUseActualElapsedTime() {
        List<CapacityProjection.Sample> rows = samples(2, 48);
        rows.remove(2);
        rows.remove(9);
        StorageData.Projection p = CapacityProjection.calculate(fs(), rows, NOW);
        assertEquals(48.0, p.growthGbPerDay7d, 0.0001);
    }

    @Test void flatOrDecliningUsageDoesNotPredictZeroDays() {
        for (double slope : new double[]{0, -1}) {
            StorageData.Projection p = CapacityProjection.calculate(fs(), samples(slope, 48), NOW);
            assertEquals("stable", p.status);
            assertNull(p.daysLeft);
            assertTrue(p.growthGbPerDay7d <= 0);
        }
    }

    @Test void shortHistoryAndMissingCurrentCapacityRemainUnknown() {
        assertNull(CapacityProjection.calculate(fs(), samples(1, 7), NOW).daysLeft);
        assertNull(CapacityProjection.calculate(null, samples(1, 48), NOW).daysLeft);
        assertNull(CapacityProjection.calculate(fs(), Collections.emptyList(), NOW).growthGbPerDay7d);
    }

    @Test void staleAndFutureSamplesAreNotForecasts() {
        assertNull(CapacityProjection.calculate(fs(), samples(1, 48), NOW + 3 * HOUR).daysLeft);
        assertNull(CapacityProjection.calculate(fs(), samples(1, 48), NOW - HOUR).daysLeft);
    }

    @Test void GapsResizesAndInvalidSamplesInvalidatePrediction() {
        List<CapacityProjection.Sample> rows = samples(1, 48);
        rows.subList(10, 15).clear();
        assertNull(CapacityProjection.calculate(fs(), rows, NOW).daysLeft);
        rows = samples(1, 48);
        rows.add(new CapacityProjection.Sample(NOW - 30 * HOUR, 2000, 500));
        assertNull(CapacityProjection.calculate(fs(), rows, NOW).daysLeft);
        rows = samples(1, 48);
        rows.add(new CapacityProjection.Sample(NOW - 30 * HOUR, 1000, Double.NaN));
        assertNull(CapacityProjection.calculate(fs(), rows, NOW).daysLeft);
    }

    @Test void mockNeverInventsAProductionCommand() {
        MockCollector collector = new MockCollector(FailureFacetsTest.properties());
        assertNull(collector.system().service.cmdline);
        assertEquals("mock", collector.storage().mode);
        assertEquals("ready", collector.storage().projection.status);
    }
}
