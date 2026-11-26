package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.Map;

/**
 * 指标周期报告（代码设计 13.2 一期 / 13.3）：以现有日志体系暴露——
 * 每周期一行结构化快照（计数器 + 三个执行器水位 + 各院磁盘使用率 +
 * 排空状态）。积压数量与最老时间走 ops/sql/status-watch-queries.sql
 * 的现有表只读 SQL（不写对账表）。进程内计数重启归零，长期聚合由
 * 日志采集侧完成；sync.metrics.enabled=false 可关。
 */
@Component
public class MetricsReporter {

    private static final Logger log = LoggerFactory.getLogger(MetricsReporter.class);

    private final SyncMetrics metrics;
    private final HospitalProfileProperties profileProperties;
    private final DrainController drainController;
    private final ThreadPoolTaskExecutor downloadExecutor;
    private final ThreadPoolTaskExecutor registrationExecutor;
    private final ThreadPoolTaskExecutor verificationExecutor;
    private final boolean enabled;

    public MetricsReporter(SyncMetrics metrics,
                           HospitalProfileProperties profileProperties,
                           DrainController drainController,
                           @Qualifier("syncDownloadExecutor") ThreadPoolTaskExecutor downloadExecutor,
                           @Qualifier("syncRegistrationExecutor") ThreadPoolTaskExecutor registrationExecutor,
                           @Qualifier("syncVerificationExecutor") ThreadPoolTaskExecutor verificationExecutor,
                           @Value("${sync.metrics.enabled:true}") boolean enabled) {
        this.metrics = metrics;
        this.profileProperties = profileProperties;
        this.drainController = drainController;
        this.downloadExecutor = downloadExecutor;
        this.registrationExecutor = registrationExecutor;
        this.verificationExecutor = verificationExecutor;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${sync.metrics.report-interval-ms:300000}",
            initialDelayString = "${sync.metrics.report-initial-delay-ms:60000}")
    public void reportMetrics() {
        if (!enabled) {
            return;
        }
        try {
            log.info("同步指标快照 counters={} executors={} disks={} drain={}",
                    countersLine(), executorsLine(), disksLine(), drainLine());
        } catch (RuntimeException e) {
            log.warn("指标快照输出异常（下轮继续）: {}", e.getMessage());
        }
    }

    private String countersLine() {
        Map<String, Long> snapshot = metrics.snapshot();
        if (snapshot.isEmpty()) {
            return "无";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> entry : snapshot.entrySet()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
    }

    private String executorsLine() {
        return "download[active=" + safeActive(downloadExecutor) + ",queue="
                + safeQueue(downloadExecutor) + "] "
                + "register[active=" + safeActive(registrationExecutor) + ",queue="
                + safeQueue(registrationExecutor) + "] "
                + "verify[active=" + safeActive(verificationExecutor) + ",queue="
                + safeQueue(verificationExecutor) + "]";
    }

    private String disksLine() {
        StringBuilder sb = new StringBuilder();
        for (HospitalProfile profile : profileProperties.buildProfiles().values()) {
            if (profile.getFinalRoot() == null || profile.getFinalRoot().trim().isEmpty()) {
                continue;
            }
            File root = new File(profile.getFinalRoot());
            long total = root.getTotalSpace();
            if (total <= 0) {
                continue; // 根不存在或不可统计：跳过，不制造噪音
            }
            long usable = root.getUsableSpace();
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(profile.getHospitalCode()).append(':')
                    .append((total - usable) * 100 / total).append('%');
        }
        return sb.length() == 0 ? "无" : sb.toString();
    }

    private String drainLine() {
        String line = drainController.drainStatusLine();
        return line == null ? "正常" : line;
    }

    private static int safeActive(ThreadPoolTaskExecutor executor) {
        try {
            return executor.getActiveCount();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static int safeQueue(ThreadPoolTaskExecutor executor) {
        try {
            return executor.getThreadPoolExecutor().getQueue().size();
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
