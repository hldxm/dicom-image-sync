package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.SyncDrainProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/**
 * 指标周期报告冒烟（代码设计 13.2 一期）：enabled 时输出一行快照不抛异常，
 * disabled 时静默返回；执行器水位读取失败不致命。
 */
class MetricsReporterTest {

    private ThreadPoolTaskExecutor download = executor("mrep-dl-");
    private ThreadPoolTaskExecutor registration = executor("mrep-reg-");
    private ThreadPoolTaskExecutor verification = executor("mrep-verify-");

    @AfterEach
    void tearDown() {
        download.shutdown();
        registration.shutdown();
        verification.shutdown();
    }

    @Test
    void reportSmokeDoesNotThrow() {
        SyncMetrics metrics = new SyncMetrics();
        metrics.increment("sync_exam_processed_total", "role=download",
                "hospital=xxx2", "outcome=success");
        MetricsReporter reporter = new MetricsReporter(metrics,
                new HospitalProfileProperties(),
                new DrainController(new SyncDrainProperties()),
                download, registration, verification, true);

        assertDoesNotThrow(reporter::reportMetrics);
    }

    @Test
    void disabledReporterIsSilentNoThrow() {
        MetricsReporter reporter = new MetricsReporter(new SyncMetrics(),
                new HospitalProfileProperties(),
                new DrainController(new SyncDrainProperties()),
                download, registration, verification, false);

        assertDoesNotThrow(reporter::reportMetrics);
    }

    @Test
    void uninitializedExecutorWaterfallDoesNotKillReport() {
        // 未 initialize 的执行器读水位会抛 IllegalArgumentException——报告不得因此中断
        ThreadPoolTaskExecutor raw = new ThreadPoolTaskExecutor();
        MetricsReporter reporter = new MetricsReporter(new SyncMetrics(),
                new HospitalProfileProperties(),
                new DrainController(new SyncDrainProperties()),
                raw, raw, raw, true);

        assertDoesNotThrow(reporter::reportMetrics);
    }

    private static ThreadPoolTaskExecutor executor(String prefix) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(5);
        executor.setThreadNamePrefix(prefix);
        executor.initialize();
        return executor;
    }
}
