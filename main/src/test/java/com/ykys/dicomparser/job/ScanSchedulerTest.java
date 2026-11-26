package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.discovery.FtpScanService;
import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.SyncDiscoveryProperties;
import com.ykys.dicomparser.config.SyncDrainProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.testsupport.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.RejectedExecutionException;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发现调度单测（4.4 / 10.1）：门禁三连（总开关/调度开关/排空）、
 * 未开发现层的院跳过、同院在途守卫、池拒绝回收守卫位。
 */
class ScanSchedulerTest {

    private SyncDiscoveryProperties properties;
    private FtpScanService scanService;
    private DrainController drainController;
    private ThreadPoolTaskExecutor executor;
    private ScanScheduler scheduler;

    @BeforeEach
    void setUp() {
        properties = new SyncDiscoveryProperties();
        properties.setEnabled(true);
        scanService = mock(FtpScanService.class);
        drainController = new DrainController(new SyncDrainProperties());
        executor = mock(ThreadPoolTaskExecutor.class);
        scheduler = new ScanScheduler(properties, profileProperties(), scanService,
                drainController, executor);
    }

    @Test
    void disabledDiscoverySubmitsNothing() {
        properties.setEnabled(false);

        scheduler.scheduleScanRound();

        verify(executor, never()).execute(any(Runnable.class));
    }

    @Test
    void disabledSchedulerSubmitsNothing() {
        properties.setSchedulerEnabled(false);

        scheduler.scheduleScanRound();

        verify(executor, never()).execute(any(Runnable.class));
    }

    @Test
    void hospitalsWithoutDiscoveryAreSkipped() {
        // 默认全部医院无 discovery 配置 → 零提交
        scheduler.scheduleScanRound();

        verify(executor, never()).execute(any(Runnable.class));
    }

    @Test
    void submitsOneTaskPerDiscoveredHospitalAndRunsIt() {
        // 只有一院开 discovery
        HospitalProfileProperties profileProperties = twoProfiles(true);
        scheduler = new ScanScheduler(properties, profileProperties, scanService,
                drainController, executor);
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

        scheduler.scheduleScanRound();
        verify(executor).execute(task.capture());
        task.getValue().run(); // 模拟执行完成 → 守卫位释放

        scheduler.scheduleScanRound();
        verify(executor, org.mockito.Mockito.times(2)).execute(any(Runnable.class));
        for (Runnable pending : task.getAllValues()) {
            pending.run(); // 第二轮任务也要执行完才能计入 scanHospital 次数
        }
        verify(scanService, org.mockito.Mockito.times(2))
                .scanHospital(any(HospitalProfile.class));
    }

    @Test
    void inFlightHospitalIsNotResubmitted() {
        HospitalProfileProperties profileProperties = twoProfiles(true);
        scheduler = new ScanScheduler(properties, profileProperties, scanService,
                drainController, executor);

        scheduler.scheduleScanRound(); // 提交但不 run：任务仍在途
        scheduler.scheduleScanRound();

        verify(executor).execute(any(Runnable.class)); // 第二轮被在途守卫拦下
    }

    @Test
    void inFlightSkipWarnsOnceThenDowngradesUntilCompletionResets() {
        // P3-9 频控：长轮医院每分钟一条"仍在途"warn 会刷屏——同一段在途
        // 首跳 warn、持续跳 info；扫描落地重新入队即复位，下一段在途
        // 的首跳重新 warn。频控只改日志级别，须捕获日志断言
        ch.qos.logback.classic.Logger schedulerLog = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(ScanScheduler.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                appender = new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        schedulerLog.addAppender(appender);
        try {
            HospitalProfileProperties profileProperties = twoProfiles(true);
            scheduler = new ScanScheduler(properties, profileProperties, scanService,
                    drainController, executor);
            ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

            scheduler.scheduleScanRound(); // 提交但不 run：任务在途
            verify(executor).execute(task.capture());
            scheduler.scheduleScanRound(); // 首次跳过 = warn
            scheduler.scheduleScanRound(); // 持续在途 = info

            task.getValue().run(); // 扫描落地：在途解除，频控闩随重新入队复位
            scheduler.scheduleScanRound(); // 重新提交（execute 第 2 次）
            scheduler.scheduleScanRound(); // 新一段在途的首跳 = 再 warn

            int warns = 0;
            int infos = 0;
            for (ch.qos.logback.classic.spi.ILoggingEvent event : appender.list) {
                if (event.getFormattedMessage().contains("仍在途")) {
                    if (event.getLevel() == ch.qos.logback.classic.Level.WARN) {
                        warns++;
                    } else if (event.getLevel() == ch.qos.logback.classic.Level.INFO) {
                        infos++;
                    }
                }
            }
            org.junit.jupiter.api.Assertions.assertEquals(2, warns,
                    "两段在途各首告警一次 warn");
            org.junit.jupiter.api.Assertions.assertEquals(1, infos,
                    "同段在途的持续跳过降为 info");
        } finally {
            schedulerLog.detachAppender(appender);
        }
    }

    @Test
    void scanFailureStillReleasesGuard() {
        HospitalProfileProperties profileProperties = twoProfiles(true);
        MutableClock clock = new MutableClock(Instant.parse("2026-10-01T00:00:00Z"));
        scheduler = new ScanScheduler(properties, profileProperties, scanService,
                drainController, executor, clock);
        doThrow(new RuntimeException("ftp down")).when(scanService)
                .scanHospital(any(HospitalProfile.class));
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

        scheduler.scheduleScanRound();
        verify(executor).execute(task.capture());
        try {
            task.getValue().run(); // 单院失败被调度器吞掉告警，不上抛
        } catch (RuntimeException e) {
            throw new AssertionError("runOneHospital 必须吞掉单院异常", e);
        }

        clock.advance(Duration.ofSeconds(properties.getScanFailureBackoffInitialSeconds()));
        scheduler.scheduleScanRound();
        verify(executor, org.mockito.Mockito.times(2)).execute(any(Runnable.class));
    }

    @Test
    void repeatedScanFailureIsBackedOffAndSuccessResetsIt() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-01T00:00:00Z"));
        properties.setScanFailureBackoffInitialSeconds(10);
        properties.setScanFailureBackoffMaxSeconds(20);
        scheduler = new ScanScheduler(properties, twoProfiles(true), scanService,
                drainController, executor, clock);
        when(scanService.scanHospital(any(HospitalProfile.class)))
                .thenThrow(new RuntimeException("ftp down"))
                .thenReturn(new FtpScanService.ScanRoundResult(0, false));
        ArgumentCaptor<Runnable> tasks = ArgumentCaptor.forClass(Runnable.class);

        scheduler.scheduleScanRound();
        verify(executor).execute(tasks.capture());
        tasks.getValue().run(); // 首次失败，进入 10 秒退避

        scheduler.scheduleScanRound();
        verify(executor, org.mockito.Mockito.times(1)).execute(any(Runnable.class));

        clock.advance(Duration.ofSeconds(10));
        scheduler.scheduleScanRound();
        verify(executor, org.mockito.Mockito.times(2)).execute(tasks.capture());
        tasks.getAllValues().get(1).run(); // 成功后清除退避状态

        scheduler.scheduleScanRound();
        verify(executor, org.mockito.Mockito.times(3)).execute(any(Runnable.class));
    }

    @Test
    void repeatedScanFailureUsesCappedExponentialBackoff() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-01T00:00:00Z"));
        properties.setScanFailureBackoffInitialSeconds(10);
        properties.setScanFailureBackoffMaxSeconds(90);
        scheduler = new ScanScheduler(properties, twoProfiles(true), scanService,
                drainController, executor, clock);
        doThrow(new RuntimeException("ftp down")).when(scanService)
                .scanHospital(any(HospitalProfile.class));
        List<Runnable> submitted = new ArrayList<Runnable>();
        doAnswer(invocation -> {
            submitted.add(invocation.getArgument(0));
            return null;
        }).when(executor).execute(any(Runnable.class));

        long[] delays = {10, 20, 40, 80, 90};
        for (int i = 0; i < delays.length; i++) {
            scheduler.scheduleScanRound();
            org.junit.jupiter.api.Assertions.assertEquals(i + 1, submitted.size(),
                    "第 " + (i + 1) + " 次失败应在退避到期后重新提交");
            submitted.get(i).run();

            scheduler.scheduleScanRound();
            org.junit.jupiter.api.Assertions.assertEquals(i + 1, submitted.size(),
                    "退避窗口内不应重复提交");
            clock.advance(Duration.ofSeconds(delays[i] - 1));
            scheduler.scheduleScanRound();
            org.junit.jupiter.api.Assertions.assertEquals(i + 1, submitted.size(),
                    "退避未到期前不应提前提交");
            clock.advance(Duration.ofSeconds(1));
        }
    }

    @Test
    void rejectedSubmissionReleasesGuard() {
        HospitalProfileProperties profileProperties = twoProfiles(true);
        scheduler = new ScanScheduler(properties, profileProperties, scanService,
                drainController, executor);
        doThrow(new RejectedExecutionException("pool full")).when(executor)
                .execute(any(Runnable.class));

        scheduler.scheduleScanRound();

        scheduler.scheduleScanRound();
        verify(executor, org.mockito.Mockito.times(2)).execute(any(Runnable.class));
    }

    @Test
    void beginBatchFailureReleasesGuard() {
        // beginBatch 抛异常不得永久占用在途守卫位（现实现是纯计数器抛不了，防御未来实现变化）
        HospitalProfileProperties profileProperties = twoProfiles(true);
        DrainController broken = mock(DrainController.class);
        doThrow(new RuntimeException("counter broken")).when(broken).beginBatch("scan");
        scheduler = new ScanScheduler(properties, profileProperties, scanService,
                broken, executor);
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

        scheduler.scheduleScanRound();
        verify(executor).execute(task.capture());
        try {
            task.getValue().run(); // begin 失败被吞掉，不上抛不扫描
        } catch (RuntimeException e) {
            throw new AssertionError("begin 失败必须被吞掉并释放守卫", e);
        }
        verify(scanService, never()).scanHospital(any(HospitalProfile.class));

        scheduler.scheduleScanRound();
        verify(executor, org.mockito.Mockito.times(2)).execute(any(Runnable.class)); // 守卫已释放
    }

    @Test
    void stockBackfillRunsExtraRoundsWhileFirstScanBacklogPersists() {
        // 存量持续补位（2026-09-28 提速）：首扫积压的院在 cron 刻度间由同线程
        // 连跑补位轮——原节奏 5 分钟刻度只在首轮干活；积压清零即让位
        HospitalProfileProperties profileProperties = twoProfiles(true);
        scheduler = new ScanScheduler(properties, profileProperties, scanService,
                drainController, executor);
        when(scanService.scanHospital(any(HospitalProfile.class)))
                .thenReturn(new FtpScanService.ScanRoundResult(4, true))   // cron 轮：保底 4 块、仍有积压
                .thenReturn(new FtpScanService.ScanRoundResult(4, true))   // 补位轮 1：仍有积压
                .thenReturn(new FtpScanService.ScanRoundResult(4, false)); // 补位轮 2：积压清零 → 让位
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

        scheduler.scheduleScanRound();
        verify(executor).execute(task.capture());
        task.getValue().run();

        verify(scanService, org.mockito.Mockito.times(3))
                .scanHospital(any(HospitalProfile.class));
    }

    @Test
    void stockBackfillDisabledKeepsPureCronRhythm() {
        // 关闸零行为变化：恒积压信号也只跑 cron 一轮（回到原节奏）
        HospitalProfileProperties profileProperties = twoProfiles(true);
        properties.setStockBackfillEnabled(false);
        scheduler = new ScanScheduler(properties, profileProperties, scanService,
                drainController, executor);
        when(scanService.scanHospital(any(HospitalProfile.class)))
                .thenReturn(new FtpScanService.ScanRoundResult(4, true));
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

        scheduler.scheduleScanRound();
        verify(executor).execute(task.capture());
        task.getValue().run();

        verify(scanService, org.mockito.Mockito.times(1))
                .scanHospital(any(HospitalProfile.class));
    }

    @Test
    void stockBackfillStopsAfterConsecutiveIdleRounds() {
        // 空转让位：积压信号仍在但连续 3 轮零进展（候选全在守卫窗内等）即
        // 让位等下个刻度——防止补位线程对零候选院空转占池
        HospitalProfileProperties profileProperties = twoProfiles(true);
        scheduler = new ScanScheduler(properties, profileProperties, scanService,
                drainController, executor);
        when(scanService.scanHospital(any(HospitalProfile.class)))
                .thenReturn(new FtpScanService.ScanRoundResult(0, true));
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

        scheduler.scheduleScanRound();
        verify(executor).execute(task.capture());
        task.getValue().run();

        verify(scanService, org.mockito.Mockito.times(4)) // 1 cron + 3 空转补位即止
                .scanHospital(any(HospitalProfile.class));
    }

    // ==================== 夹具 ====================

    private static HospitalProfileProperties profileProperties() {
        // 无任何覆盖配置 → 全部医院 discovery=null
        HospitalProfileProperties properties = new HospitalProfileProperties();
        properties.setHospitals(new LinkedHashMap<String, HospitalProfileProperties.Overrides>());
        return properties;
    }

    /** 医院目录：true = xxx3（契约内）开 discovery；false = 全部不开 */
    private static HospitalProfileProperties twoProfiles(boolean withDiscovery) {
        HospitalProfileProperties properties = profileProperties();
        if (!withDiscovery) {
            return properties;
        }
        HospitalProfileProperties.Overrides overrides = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery =
                new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("ftp1");
        overrides.setDiscovery(discovery);
        Map<String, HospitalProfileProperties.Overrides> hospitals =
                new LinkedHashMap<String, HospitalProfileProperties.Overrides>();
        hospitals.put("xxx3", overrides);
        properties.setHospitals(hospitals);
        return properties;
    }
}
