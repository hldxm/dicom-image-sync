package com.ykys.dicomparser.job;

import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.ThrottleThroughput;
import com.ykys.dicomparser.port.DownloadThrottleMetrics;
import com.ykys.dicomparser.port.SyncEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 限速吞吐小时采样（2026-09 限速批）：整点后错峰把各限速端点自上次
 * 采样以来放行的字节清零取走，落 download.throughput 事件。窗口=两次
 * 采样的真实间隔（重启后首窗短于 1h，均值按真实窗算）。纯记账不打
 * 排空门禁（排空中零字节自然无事件）。
 */
@Component
public class ThrottleMetricsScheduler {

    private static final Logger log = LoggerFactory.getLogger(ThrottleMetricsScheduler.class);

    private final DownloadThrottleMetrics throttleMetrics;
    private final SyncEventRepository eventRepository;

    public ThrottleMetricsScheduler(DownloadThrottleMetrics throttleMetrics,
                                    SyncEventRepository eventRepository) {
        this.throttleMetrics = throttleMetrics;
        this.eventRepository = eventRepository;
    }

    @Scheduled(cron = "${sync.throttle.metrics-cron:0 41 * * * ?}")
    public void scheduleThroughputRound() {
        try {
            emitRound();
        } catch (RuntimeException e) {
            log.error("限速吞吐采样轮次异常（下轮继续）", e);
        }
    }

    private void emitRound() {
        for (ThrottleThroughput sample : throttleMetrics.drainThroughput()) {
            if (sample.getBytes() <= 0) {
                continue; // 空闲窗口不打事件
            }
            String detail = String.format(
                    "endpoint=%s bytes=%d (%.1fMB) avg=%.2fMB/s window=%.0fs tier=%s",
                    sample.getEndpointKey(), sample.getBytes(), sample.getBytes() / 1048576.0,
                    sample.getBytes() / 1048576.0 / Math.max(1L, sample.getElapsedMillis()) * 1000.0,
                    sample.getElapsedMillis() / 1000.0,
                    sample.isNightTier() ? "night" : "day");
            eventRepository.record(null, sample.getHospitalCode(),
                    SyncEventTypes.DOWNLOAD_THROUGHPUT, detail);
        }
    }
}
