package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.FailuresData;
import com.ykys.syncmonitor.config.MonitorProperties;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FailureFacetsTest {
    static MonitorProperties properties() {
        MonitorProperties props = new MonitorProperties();
        MonitorProperties.Hospital healthy = new MonitorProperties.Hospital();
        healthy.setCode("xxx1");
        healthy.setName("医院1");
        MonitorProperties.Hospital failed = new MonitorProperties.Hospital();
        failed.setCode("xxx5");
        failed.setName("医院5");
        MonitorProperties.Hospital grouped = new MonitorProperties.Hospital();
        grouped.setCode("xxx11");
        grouped.setName("医院11");
        grouped.setCodes(Arrays.asList("xxx6", "xxx7", "xxx8"));
        props.setHospitals(Arrays.asList(healthy, failed, grouped));
        return props;
    }

    static List<FailureFacets.Bucket> buckets() {
        return Arrays.asList(new FailureFacets.Bucket("xxx5", "PARSE_FAILED", 20),
                new FailureFacets.Bucket("xxx5", "TRANSFER_FAILED", 7),
                new FailureFacets.Bucket("xxx6", "PARSE_FAILED", 2),
                new FailureFacets.Bucket("xxx7", "PARSE_FAILED", 3),
                new FailureFacets.Bucket("xxx8", "TRANSFER_FAILED", 4));
    }

    static long count(List<FailuresData.FilterCount> options, String value) {
        return options.stream().filter(item -> value.equals(item.value)).findFirst().get().count;
    }

    @Test void allHospitalsIncludeFailuresBeyondTheFirstHospital() {
        FailuresData data = new FailuresData();
        FailureFacets.apply(data, properties().getHospitals(), buckets(), "", "");
        assertEquals(36L, data.total.longValue());
        assertEquals(0, count(data.hospitalCounts, "xxx1"));
        assertEquals(27, count(data.hospitalCounts, "xxx5"));
        assertEquals(9, count(data.hospitalCounts, "xxx11"));
        assertEquals(25, count(data.reasonCounts, "解析失败"));
        assertEquals(0, count(data.reasonCounts, "源端已删"));
    }

    @Test void reasonCountsFollowHospitalButNeverTheSelectedReason() {
        FailuresData data = new FailuresData();
        FailureFacets.apply(data, properties().getHospitals(), buckets(), "xxx11", "解析失败");
        assertEquals(5L, data.total.longValue());
        assertEquals(4, count(data.reasonCounts, "传输失败"));
        assertEquals(27, count(data.hospitalCounts, "xxx5"));
        assertEquals(9, count(data.hospitalCounts, "xxx11"));
    }

    @Test void healthyHospitalStillShowsOtherHospitalsAndZeroReasonOptions() {
        FailuresData data = new FailuresData();
        FailureFacets.apply(data, properties().getHospitals(), buckets(), "xxx1", "");
        assertEquals(0L, data.total.longValue());
        assertTrue(data.reasonCounts.stream().allMatch(item -> item.count == 0));
        assertEquals(27, count(data.hospitalCounts, "xxx5"));
    }

    /** 统一口径（20261014）：注册失败完全不可见——登记侧类（UK_CLAIMED=认领方
     *  已发布、ATTRIBUTION_CONFLICT=文件归属另一检查）不计存量/院计数/合计，
     *  下拉不出现也不可下钻；源端已删（SOURCE_VANISHED）默认同样隐藏，但下拉
     *  单列计数、显式选择可下钻回原口径 */
    @Test void registrationSideFullyHiddenAndSourceVanishedDrillable() {
        List<FailureFacets.Bucket> rows = Arrays.asList(
                new FailureFacets.Bucket("xxx5", "UK_CLAIMED", 100),
                new FailureFacets.Bucket("xxx5", "ATTRIBUTION_CONFLICT", 30),
                new FailureFacets.Bucket("xxx5", "SOURCE_VANISHED", 40),
                new FailureFacets.Bucket("xxx5", "PARSE_FAILED", 5));
        FailuresData def = new FailuresData();
        FailureFacets.apply(def, properties().getHospitals(), rows, "", "");
        assertEquals(5L, def.total.longValue(), "默认视图剔除登记侧与源端已删");
        assertEquals(5L, count(def.hospitalCounts, "xxx5"), "院计数剔除登记侧与源端已删");
        assertEquals(40L, count(def.reasonCounts, "源端已删"), "源端已删下拉计数保留");
        assertTrue(def.reasonCounts.stream().noneMatch(item -> "归属冲突".equals(item.value)
                        || "UK_CLAIMED".equals(item.value)),
                "登记侧类在下拉完全不可见");

        FailuresData drill = new FailuresData();
        FailureFacets.apply(drill, properties().getHospitals(), rows, "", "源端已删");
        assertEquals(40L, drill.total.longValue(), "显式选源端已删＝回原口径");
        // 院下拉计数不受原因筛选影响：下钻可见全集＝源端已删 40＋解析失败 5
        assertEquals(45L, count(drill.hospitalCounts, "xxx5"), "下钻时院计数为可见全集（同旧登记侧下钻语义）");

        FailuresData ukDrill = new FailuresData();
        FailureFacets.apply(ukDrill, properties().getHospitals(), rows, "", "UK_CLAIMED");
        assertEquals(0L, ukDrill.total.longValue(), "登记侧无展示名＝不可下钻，恒零");
        FailuresData rawDrill = new FailuresData();
        FailureFacets.apply(rawDrill, properties().getHospitals(), rows, "", "ATTRIBUTION_CONFLICT");
        assertEquals(0L, rawDrill.total.longValue(), "按原始分类名同样选不中（不在展示域）");
    }

    @Test void unknownAndNewReasonsRemainVisibleAndFilterable() {
        List<FailureFacets.Bucket> rows = Arrays.asList(new FailureFacets.Bucket("xxx5", null, 2),
                new FailureFacets.Bucket("xxx5", "UNKNOWN", 5),
                new FailureFacets.Bucket("xxx5", "NEW_FAILURE", 3));
        FailuresData data = new FailuresData();
        FailureFacets.apply(data, properties().getHospitals(), rows, "", "未知");
        // NULL 与写侧防御值 UNKNOWN 同归“未知”，合计参与筛选
        assertEquals(7L, data.total.longValue());
        assertEquals(7, count(data.reasonCounts, "未知"));
        assertEquals(3, count(data.reasonCounts, "NEW_FAILURE"));
        FailureFacets.apply(data, properties().getHospitals(), Collections.emptyList(), "", "");
        assertEquals(0L, data.total.longValue());
        // 固定分类域七类（20261014 统一口径：可见六类＋源端已删；登记侧类不入域）
        assertEquals(7, data.reasonCounts.size());
    }

    @Test void mockUsesFullStockNotCurrentPageForCounts() {
        MockCollector collector = new MockCollector(properties());
        FailuresData all = collector.failures(null, null, 1, 5);
        assertTrue(all.total > all.items.size());
        assertEquals(all.total.longValue(), count(all.hospitalCounts, "xxx5"));
        FailuresData healthy = collector.failures("xxx1", "解析失败", 1, 5);
        assertEquals(0L, healthy.total.longValue());
        assertEquals(all.total.longValue(), count(healthy.hospitalCounts, "xxx5"));
    }
}
