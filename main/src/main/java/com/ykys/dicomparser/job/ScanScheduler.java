package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.discovery.FtpScanService;
import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.SyncDiscoveryProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.RejectedExecutionException;

/**
 * FTP 直扫发现调度（代码设计 4.4 / 10.1，PR-V2）：逐院提交 scanExecutor，
 * 同院在途守卫（上一轮未结束不重复入队——发现层单写者前提）；排空标记
 * 停止领取。默认零行为（sync.discovery.enabled=false），影子期逐院开闸。
 * 存量持续补位（2026-09-28 提速）：首扫积压的院在 cron 刻度间由同线程
 * 连跑补位轮（空转/预算/排空即让位），短轮医院的存量消化不再受刻度间隔限速。
 */
@Component
public class ScanScheduler {

    private static final Logger log = LoggerFactory.getLogger(ScanScheduler.class);

    private final SyncDiscoveryProperties properties;
    private final HospitalProfileProperties profileProperties;
    private final FtpScanService scanService;
    private final DrainController drainController;
    private final ThreadPoolTaskExecutor scanExecutor;
    private final Clock clock;

    /** 同院在途守卫：一轮扫描未落地不重复提交（发现层每院单写者的进程内前提） */
    private final Set<String> inFlightHospitals = ConcurrentHashMap.newKeySet();

    /** 在途跳过公告闩（频控）：首次 warn、持续 info；成功重新入队即复位 */
    private final Set<String> stillInFlightAnnounced = ConcurrentHashMap.newKeySet();

    /** 医院级端点故障退避：避免登录/根目录故障每个 cron 刻度重复占用扫描资源。 */
    private final ConcurrentMap<String, ScanFailureBackoff> scanFailureBackoffs =
            new ConcurrentHashMap<String, ScanFailureBackoff>();

    /** 补位连续空转轮上限：积压仍在但连续零进展（守卫窗等）即让位等下个刻度 */
    private static final int STOCK_BACKFILL_IDLE_ROUNDS = 3;

    @Autowired
    public ScanScheduler(SyncDiscoveryProperties properties,
                         HospitalProfileProperties profileProperties,
                         FtpScanService scanService,
                         DrainController drainController,
                         @Qualifier("syncScanExecutor") ThreadPoolTaskExecutor scanExecutor,
                         Clock clock) {
        this.properties = properties;
        this.profileProperties = profileProperties;
        this.scanService = scanService;
        this.drainController = drainController;
        this.scanExecutor = scanExecutor;
        this.clock = clock;
    }

    /** 测试/兼容构造：生产由 Spring 注入统一 Clock。 */
    ScanScheduler(SyncDiscoveryProperties properties,
                  HospitalProfileProperties profileProperties,
                  FtpScanService scanService,
                  DrainController drainController,
                  @Qualifier("syncScanExecutor") ThreadPoolTaskExecutor scanExecutor) {
        this(properties, profileProperties, scanService, drainController, scanExecutor,
                Clock.systemUTC());
    }

    /** 缺省每 5 分钟、分钟位错峰（避免与其他调度器整点齐发） */
    @Scheduled(cron = "${sync.discovery.scheduler-cron:23 */5 * * * ?}")
    public void scheduleScanRound() {
        if (!properties.isEnabled() || !properties.isSchedulerEnabled()) {
            return;
        }
        if (drainController.isDraining()) {
            log.info("排空中，本轮跳过 FTP 发现扫描");
            return;
        }
        for (HospitalProfile profile : profileProperties.buildProfiles().values()) {
            if (profile.getDiscovery() == null) {
                continue; // 未开发现层的院（影子期逐院灰度）
            }
            String code = profile.getHospitalCode();
            if (isInFailureBackoff(code)) {
                continue;
            }
            if (!inFlightHospitals.add(code)) {
                // 频控（长轮医院每分钟 warn 会刷屏）：首次 warn 提示，持续
                // 在途降 info；成功重新入队即复位，下一段在途重新告警
                if (stillInFlightAnnounced.add(code)) {
                    log.warn("上轮扫描仍在途，本轮跳过: hospital={}", code);
                } else {
                    log.info("上轮扫描仍在途（持续），本轮跳过: hospital={}", code);
                }
                continue;
            }
            stillInFlightAnnounced.remove(code);
            try {
                scanExecutor.execute(() -> runOneHospital(profile));
            } catch (RejectedExecutionException e) {
                inFlightHospitals.remove(code);
                log.error("扫描池拒绝提交（本轮少扫一轮，不静默丢弃）: hospital={}", code);
            }
        }
    }

    private void runOneHospital(HospitalProfile profile) {
        String code = profile.getHospitalCode();
        try {
            drainController.beginBatch("scan");
        } catch (RuntimeException e) {
            // begin 失败必须释放守卫位，否则该院被在途守卫永久跳过（现实现是
            // 纯计数器抛不了，防御未来实现变化）；本轮放弃，下轮再试
            inFlightHospitals.remove(code);
            log.error("扫描批次登记失败（本轮跳过）: hospital={}", code, e);
            return;
        }
        try {
            FtpScanService.ScanRoundResult result = scanService.scanHospital(profile);
            // 存量持续补位（2026-09-28 提速）：首扫积压的院在 cron 刻度间连跑
            // 补位轮——原节奏 5 分钟刻度只在首轮干活，短轮医院存量清完一个
            // 刻度只推进保底几块。积压清空/连续空转/预算尽即让位（补位不独占
            // 共享扫描池）；无积压的院零补位，行为与原节奏一致
            long backfillStartNanos = System.nanoTime();
            int idleRounds = 0;
            while (properties.isStockBackfillEnabled()
                    && result != null && result.isFirstScanBacklog()
                    && !drainController.isDraining()
                    && idleRounds < STOCK_BACKFILL_IDLE_ROUNDS
                    && System.nanoTime() - backfillStartNanos
                    < properties.getStockBackfillBudgetSeconds() * 1_000_000_000L) {
                if (result.getStartedChunks() == 0) {
                    idleRounds++;
                } else {
                    idleRounds = 0;
                }
                result = scanService.scanHospital(profile);
            }
            scanFailureBackoffs.remove(code);
        } catch (RuntimeException e) {
            recordScanFailure(code);
            log.error("医院扫描轮次失败（下轮重试）: hospital={}", code, e);
        } finally {
            drainController.endBatch("scan");
            inFlightHospitals.remove(code);
        }
    }

    private boolean isInFailureBackoff(String code) {
        ScanFailureBackoff backoff = scanFailureBackoffs.get(code);
        return backoff != null && backoff.nextAttemptAt.isAfter(clock.instant());
    }

    private void recordScanFailure(String code) {
        ScanFailureBackoff previous = scanFailureBackoffs.get(code);
        int consecutive = previous == null ? 1 : previous.consecutiveFailures + 1;
        long maxSeconds = properties.getScanFailureBackoffMaxSeconds();
        long delaySeconds = Math.min(properties.getScanFailureBackoffInitialSeconds(), maxSeconds);
        for (int i = 1; i < consecutive && delaySeconds < maxSeconds; i++) {
            delaySeconds = Math.min(maxSeconds, delaySeconds * 2L);
        }
        Instant nextAttemptAt = clock.instant().plusSeconds(delaySeconds);
        scanFailureBackoffs.put(code, new ScanFailureBackoff(consecutive, nextAttemptAt));
        log.warn("医院扫描失败进入退避: hospital={} consecutive={} retryAfterSeconds={}",
                code, consecutive, delaySeconds);
    }

    private static final class ScanFailureBackoff {

        private final int consecutiveFailures;
        private final Instant nextAttemptAt;

        private ScanFailureBackoff(int consecutiveFailures, Instant nextAttemptAt) {
            this.consecutiveFailures = consecutiveFailures;
            this.nextAttemptAt = nextAttemptAt;
        }
    }
}
