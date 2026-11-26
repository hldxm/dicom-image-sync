package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.config.FTPConfig;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.domain.model.ThrottleThroughput;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 限速注册表：未配置透传（opt-in 零行为变化）、同端点多码共享一桶、
 * 同端点不同档启动即拦、独立端点各一桶。
 */
class ThrottleRegistryTest {

    @Test
    void noThrottleConfiguredWrapsNothing() {
        ThrottleRegistry registry = new ThrottleRegistry(
                properties(new LinkedHashMap<String, HospitalProfileProperties.Overrides>()),
                config(item("XXX3FTP", "xxx3", "10.0.0.1", 21)));
        InputStream stream = new ByteArrayInputStream(new byte[8]);
        assertSame(stream, registry.wrap("10.0.0.1:21", stream));
        assertTrue(registry.drainThroughput().isEmpty());
    }

    @Test
    void sameEndpointMultiHospitalSharesOneBucket() {
        // xxx5 本体与 xxx5_dr 拆码解析到同一 host:port：一桶管两通道
        ThrottleRegistry registry = new ThrottleRegistry(
                properties(mapOf(
                        override("xxx5", "XXX5_CC", 5.0, 10.0),
                        override("xxx5_dr", "XXX5_DR", 5.0, 10.0))),
                config(item("A", "XXX5_CC", "192.0.2.20", 2121),
                       item("B", "XXX5_DR", "192.0.2.20", 2121)));
        List<ThrottleThroughput> samples = registry.drainThroughput();
        assertEquals(1, samples.size());
        assertEquals("192.0.2.20:2121", samples.get(0).getEndpointKey());

        InputStream wrapped = registry.wrap("192.0.2.20:2121",
                new ByteArrayInputStream(new byte[8]));
        assertTrue(wrapped instanceof ThrottledInputStream, wrapped.getClass().getName());
        // 未配置限速的端点仍透传
        InputStream other = new ByteArrayInputStream(new byte[8]);
        assertSame(other, registry.wrap("9.9.9.9:21", other));
    }

    @Test
    void sameEndpointDifferentRatesFailsFast() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new ThrottleRegistry(
                properties(mapOf(
                        override("xxx5", "XXX5_CC", 5.0, 10.0),
                        override("xxx5_dr", "XXX5_DR", 7.0, 12.0))),
                config(item("A", "XXX5_CC", "192.0.2.20", 2121),
                       item("B", "XXX5_DR", "192.0.2.20", 2121))));
        assertTrue(e.getMessage().contains("冲突"), e.getMessage());
    }

    @Test
    void distinctEndpointsGetDistinctBuckets() {
        ThrottleRegistry registry = new ThrottleRegistry(
                properties(mapOf(
                        override("xxx3", "XXX3FTP", 7.0, 12.0),
                        override("xxx2", "XXX2FTP", 4.0, 8.0))),
                config(item("A", "XXX3FTP", "10.0.0.1", 21),
                       item("B", "XXX2FTP", "10.0.0.2", 2121)));
        assertEquals(2, registry.drainThroughput().size());
    }

    @Test
    void missingEndpointForThrottledHospitalFailsFast() {
        assertThrows(IllegalStateException.class, () -> new ThrottleRegistry(
                properties(mapOf(override("xxx3", "XXX3FTP", 7.0, 12.0))),
                config(item("A", "OTHER", "10.0.0.1", 21))));
    }

    @Test
    void throttleWithoutDiscoveryFailsFastAtProfileBuild() {
        // 配置层防线：限速桶按 discovery.ftp-code 解析端点，无发现层无从落桶
        HospitalProfileProperties properties = properties(mapOf(override("xxx3", null, 5.0, null)));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                properties::buildProfiles);
        assertTrue(e.getMessage().contains("download.throttle"), e.getMessage());
    }

    // ==================== 构造样板（FTPConfig 部分对齐 FtpEndpointResolverTest）====================

    /** override() 携带院码成对返回（Overrides 无 code 回读面） */
    private static Map.Entry<String, HospitalProfileProperties.Overrides> override(
            String code, String ftpCode, Double day, Double night) {
        HospitalProfileProperties.Overrides overrides = new HospitalProfileProperties.Overrides();
        if (ftpCode != null) {
            HospitalProfileProperties.Overrides.Discovery discovery = new HospitalProfileProperties.Overrides.Discovery();
            discovery.setFtpCode(ftpCode);
            overrides.setDiscovery(discovery);
        }
        HospitalProfileProperties.Overrides.Throttle throttle = new HospitalProfileProperties.Overrides.Throttle();
        throttle.setDay(day);
        throttle.setNight(night);
        HospitalProfileProperties.Overrides.Download download = new HospitalProfileProperties.Overrides.Download();
        download.setThrottle(throttle);
        overrides.setDownload(download);
        return new AbstractMap.SimpleEntry<String, HospitalProfileProperties.Overrides>(
                code, overrides);
    }

    @SafeVarargs
    private static Map<String, HospitalProfileProperties.Overrides> mapOf(
            Map.Entry<String, HospitalProfileProperties.Overrides>... entries) {
        Map<String, HospitalProfileProperties.Overrides> map =
                new LinkedHashMap<String, HospitalProfileProperties.Overrides>();
        for (Map.Entry<String, HospitalProfileProperties.Overrides> entry : entries) {
            map.put(entry.getKey(), entry.getValue());
        }
        return map;
    }

    private static HospitalProfileProperties properties(
            Map<String, HospitalProfileProperties.Overrides> map) {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        properties.setHospitals(map);
        return properties;
    }

    private static FTPConfig config(FTPConfig.FTPItem... items) {
        FTPConfig config = new FTPConfig();
        List<FTPConfig.FTPItem> list = new ArrayList<FTPConfig.FTPItem>();
        for (FTPConfig.FTPItem item : items) {
            list.add(item);
        }
        config.setFtps(list);
        return config;
    }

    private static FTPConfig.FTPItem item(String name, String code, String server, int port) {
        FTPConfig.FTPItem item = new FTPConfig.FTPItem();
        item.setName(name);
        item.setCode(code);
        item.setServer(server);
        item.setPort(port);
        item.setUsername("u");
        item.setPassword("p");
        item.setRemotePath("/");
        item.setIgnoreLogin(false);
        return item;
    }
}
