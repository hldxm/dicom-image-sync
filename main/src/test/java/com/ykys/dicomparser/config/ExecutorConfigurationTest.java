package com.ykys.dicomparser.config;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 扫描池大小旋钮单测（9-15）：缺省 2 零行为、配 N 即 core=max=N、<=0 回落缺省。
 * core=max 使线程数即并行度（队列 20 吸收院数溢出，再溢出拒绝告警）。
 * 下载/注册池同款旋钮（2026-09-20 xxx5 切换提速批）：此前硬编码且 core<max
 * 的 max 是死值（队列未满不扩），扩容须 core=max 同值。
 */
class ExecutorConfigurationTest {

    private final ExecutorConfiguration configuration = new ExecutorConfiguration();

    @Test
    void scanPoolDefaultsToTwoThreads() {
        ThreadPoolTaskExecutor executor = configuration.syncScanExecutor(new SyncDiscoveryProperties());

        assertEquals(2, executor.getCorePoolSize());
        assertEquals(2, executor.getMaxPoolSize());
    }

    @Test
    void scanPoolSizeFollowsKnob() {
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setScanPoolSize(10);

        ThreadPoolTaskExecutor executor = configuration.syncScanExecutor(properties);

        assertEquals(10, executor.getCorePoolSize());
        assertEquals(10, executor.getMaxPoolSize());
    }

    @Test
    void nonPositiveScanPoolSizeFallsBackToDefault() {
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setScanPoolSize(0);
        assertEquals(2, configuration.syncScanExecutor(properties).getCorePoolSize());

        properties.setScanPoolSize(-3);
        assertEquals(2, configuration.syncScanExecutor(properties).getCorePoolSize());
    }

    @Test
    void downloadPoolDefaultsToCurrentHardcodedValues() {
        ThreadPoolTaskExecutor executor =
                configuration.syncDownloadExecutor(new SyncExecutorProperties());

        assertEquals(4, executor.getCorePoolSize(), "缺省=原硬编码值，不配零行为变化");
        assertEquals(4, executor.getMaxPoolSize(), "core=max：扩容旋钮必须同值生效");
    }

    @Test
    void downloadPoolSizeFollowsKnob() {
        SyncExecutorProperties properties = new SyncExecutorProperties();
        properties.setDownloadPoolSize(16);

        ThreadPoolTaskExecutor executor = configuration.syncDownloadExecutor(properties);

        assertEquals(16, executor.getCorePoolSize());
        assertEquals(16, executor.getMaxPoolSize());
    }

    @Test
    void nonPositiveDownloadPoolSizeFallsBackToDefault() {
        SyncExecutorProperties properties = new SyncExecutorProperties();
        properties.setDownloadPoolSize(0);
        assertEquals(4, configuration.syncDownloadExecutor(properties).getCorePoolSize());

        properties.setDownloadPoolSize(-1);
        assertEquals(4, configuration.syncDownloadExecutor(properties).getCorePoolSize());
    }

    @Test
    void registrationPoolDefaultsToCurrentHardcodedValues() {
        ThreadPoolTaskExecutor executor =
                configuration.syncRegistrationExecutor(new SyncExecutorProperties());

        assertEquals(2, executor.getCorePoolSize());
        assertEquals(2, executor.getMaxPoolSize());
    }

    @Test
    void registrationPoolSizeFollowsKnob() {
        SyncExecutorProperties properties = new SyncExecutorProperties();
        properties.setRegistrationPoolSize(4);

        ThreadPoolTaskExecutor executor = configuration.syncRegistrationExecutor(properties);

        assertEquals(4, executor.getCorePoolSize());
        assertEquals(4, executor.getMaxPoolSize());
    }

    @Test
    void nonPositiveRegistrationPoolSizeFallsBackToDefault() {
        SyncExecutorProperties properties = new SyncExecutorProperties();
        properties.setRegistrationPoolSize(-2);
        assertEquals(2, configuration.syncRegistrationExecutor(properties).getCorePoolSize());
    }
}
