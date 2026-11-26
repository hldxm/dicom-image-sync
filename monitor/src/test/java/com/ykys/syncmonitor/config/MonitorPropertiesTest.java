package com.ykys.syncmonitor.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 配置绑定校验：非法快照周期必须在绑定期拒启，不静默吞掉 */
class MonitorPropertiesTest {

    @Test
    void sourceListBindsEmptyPrimaryIdAndLegacyFlagCannotStartNewBaseline() throws IOException {
        String yaml = "sync-monitor:\n  trend-baseline-enabled: true\n  hospitals:\n"
                + "    - code: xxx1\n      active-sources:\n        xxx1: [\"\", \"archive-50009\"]\n";
        StandardEnvironment environment = new StandardEnvironment() {
            @Override protected void customizePropertySources(MutablePropertySources sources) { }
        };
        for (PropertySource<?> source : new YamlPropertySourceLoader().load("sources.yml",
                new org.springframework.core.io.ByteArrayResource(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8)))) {
            environment.getPropertySources().addLast(source);
        }
        MonitorProperties p = Binder.get(environment).bind("sync-monitor", Bindable.of(MonitorProperties.class)).get();
        assertEquals(java.util.Arrays.asList("", "archive-50009"), p.getHospitals().get(0).getActiveSources().get("xxx1"));
        assertTrue(p.isTrendBaselineEnabled());
        assertFalse(p.isTrendBaselineV2Enabled());
    }

    @Test
    void snapshotMinutesDefaultsToFive() {
        assertEquals(5, new MonitorProperties().getSnapshotMinutes());
    }

    @Test
    void zeroOrNegativeSnapshotMinutesRejectedAtBinding() {
        MonitorProperties properties = new MonitorProperties();
        assertThrows(IllegalArgumentException.class, () -> properties.setSnapshotMinutes(0));
        assertThrows(IllegalArgumentException.class, () -> properties.setSnapshotMinutes(-1));
        assertEquals(5, properties.getSnapshotMinutes());
    }

    @Test
    void positiveSnapshotMinutesAccepted() {
        MonitorProperties properties = new MonitorProperties();
        properties.setSnapshotMinutes(1);
        assertEquals(1, properties.getSnapshotMinutes());
    }

    /** 绑定随 jar 发布的真实 application.yml（匿名空环境不带入系统变量，
     *  ${SYNC_MONITOR_*:缺省} 占位符一律落到缺省值），钉住线上配置形态 */
    private static MonitorProperties fromApplicationYml() throws IOException {
        StandardEnvironment environment = new StandardEnvironment() {
            @Override
            protected void customizePropertySources(MutablePropertySources propertySources) { }
        };
        for (PropertySource<?> source : new YamlPropertySourceLoader().load(
                "application.yml", new ClassPathResource("application.yml"))) {
            environment.getPropertySources().addLast(source);
        }
        return Binder.get(environment).bind("sync-monitor", Bindable.of(MonitorProperties.class)).get();
    }

    /** 复审 20260918 R4：xxx5 模态分账号拆通道（xxx5_ct/dr/mri 同域共归属）必须
     *  聚合一卡——codes 漂移（漏配/typo）在测试期即失败，不等台账出现新码后页面上漏数 */
    @Test
    void xxx5ChannelCodesAggregateIntoOneCard() throws IOException {
        MonitorProperties properties = fromApplicationYml();
        MonitorProperties.Hospital xxx5 = null;
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            if ("xxx5".equals(h.getCode())) { xxx5 = h; }
        }
        assertNotNull(xxx5);
        assertEquals(java.util.Arrays.asList("xxx5", "xxx5_ct", "xxx5_dr", "xxx5_mri"),
                xxx5.ledgerCodes());
    }

    /** 一个台账 code 只能属于一张卡：两卡重叠会让 IN 查询与失败归并双计 */
    @Test
    void ledgerCodesAcrossHospitalsAreMutuallyExclusive() throws IOException {
        Map<String, String> owner = new HashMap<String, String>();
        for (MonitorProperties.Hospital h : fromApplicationYml().getHospitals()) {
            for (String ledgerCode : h.ledgerCodes()) {
                String previous = owner.put(ledgerCode, h.getCode());
                assertNull(previous, "台账 code " + ledgerCode + " 同时挂在 "
                        + previous + " 与 " + h.getCode() + " 两张卡");
            }
        }
    }

    /** 复审 F3（20260918）：active-codes 只收窄扫描健康判定集（缺省=codes 全部，
     *  未配置零变化）；ledgerCodes（总量聚合/失败筛选/趋势）不随之收窄 */
    @Test
    void activeLedgerCodesNarrowScanHealthSetOnly() {
        MonitorProperties.Hospital h = new MonitorProperties.Hospital();
        h.setCode("xxx5");
        h.setCodes(java.util.Arrays.asList("xxx5", "xxx5_ct", "xxx5_dr", "xxx5_mri"));
        assertEquals(java.util.Arrays.asList("xxx5", "xxx5_ct", "xxx5_dr", "xxx5_mri"),
                h.activeLedgerCodes(), "未配 active-codes 时缺省=codes 全部");
        h.setActiveCodes(java.util.Arrays.asList("xxx5_ct", "xxx5_dr", "xxx5_mri"));
        assertEquals(java.util.Arrays.asList("xxx5_ct", "xxx5_dr", "xxx5_mri"),
                h.activeLedgerCodes());
        assertEquals(java.util.Arrays.asList("xxx5", "xxx5_ct", "xxx5_dr", "xxx5_mri"),
                h.ledgerCodes(), "总量聚合集合不随 active-codes 收窄");
    }

    /** 切换上线后（9-20 xxx5 四码并行在扫）yml 不收窄：所有医院心跳判定集 =
     *  台账全集（xxx5 四码逐码判最差，复审 F3）。哪院要停用部分码，须显式配
     *  active-codes 且只配 codes 内的码——配了 codes 外的码或漏配都会在此失败 */
    @Test
    void applicationYmlJudgesAllLedgerCodesAfterChannelCutover() throws IOException {
        for (MonitorProperties.Hospital h : fromApplicationYml().getHospitals()) {
            assertEquals(h.ledgerCodes(), h.activeLedgerCodes(),
                    h.getCode() + " 未配 active-codes，心跳应按 codes 全集逐码判定");
        }
    }

    /** 写入探针默认关闭且参数域非法值拒启（snapshot-minutes 先例）：这是对只读
     *  监控的刻意例外，开启与调参都只能显式做；yml 缺省形态一并钉住 */
    @Test
    void writeProbeDisabledByDefaultAndBoundsEnforced() throws IOException {
        MonitorProperties.WriteProbe fromYml = fromApplicationYml().getWriteProbe();
        assertFalse(fromYml.isEnabled());
        assertEquals(30, fromYml.getIntervalMinutes());
        assertEquals(8, fromYml.getFiles());
        assertEquals(64, fromYml.getFileSizeKb());

        MonitorProperties.WriteProbe bad = new MonitorProperties.WriteProbe();
        assertThrows(IllegalArgumentException.class, () -> bad.setIntervalMinutes(0));
        assertThrows(IllegalArgumentException.class, () -> bad.setFiles(0));
        assertThrows(IllegalArgumentException.class, () -> bad.setFiles(65));
        assertThrows(IllegalArgumentException.class, () -> bad.setFileSizeKb(0));
        assertThrows(IllegalArgumentException.class, () -> bad.setFileSizeKb(2048));
        assertEquals(30, bad.getIntervalMinutes(), "非法值不得落字段");
        assertEquals(8, bad.getFiles());
        assertEquals(64, bad.getFileSizeKb());
    }

    /** 吞吐趋势（2026-09-22 夜窗实验）：yml 缺省形态（10 秒采样/14 天原始/
     *  180 天分钟桶/10 分钟缓存刷新）与参数域拒启一并钉住 */
    @Test
    void throughputDefaultsAndBoundsEnforced() throws IOException {
        MonitorProperties.Throughput fromYml = fromApplicationYml().getThroughput();
        assertEquals(10, fromYml.getSampleSeconds());
        assertEquals(14, fromYml.getRawRetentionDays());
        assertEquals(180, fromYml.getMinuteRetentionDays());
        assertEquals(600_000L, fromYml.getRefreshMs());

        MonitorProperties.Throughput bad = new MonitorProperties.Throughput();
        assertThrows(IllegalArgumentException.class, () -> bad.setSampleSeconds(0));
        assertThrows(IllegalArgumentException.class, () -> bad.setSampleSeconds(601));
        assertThrows(IllegalArgumentException.class, () -> bad.setRawRetentionDays(0));
        assertThrows(IllegalArgumentException.class, () -> bad.setMinuteRetentionDays(0));
        assertThrows(IllegalArgumentException.class, () -> bad.setRefreshMs(9_999L));
        assertEquals(10, bad.getSampleSeconds(), "非法值不得落字段");
        assertEquals(14, bad.getRawRetentionDays());
        assertEquals(180, bad.getMinuteRetentionDays());
        assertEquals(600_000L, bad.getRefreshMs());
    }
}
