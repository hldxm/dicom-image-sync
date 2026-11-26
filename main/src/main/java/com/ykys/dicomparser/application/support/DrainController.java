package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.config.SyncDrainProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 安全排空（代码设计 13.3）：受控标记文件实现——运维 touch 标记文件即
 * 停止领取新检查（三个调度器本轮直接返回），在途任务自然完成；
 * 线程池已配置 WaitForTasksToCompleteOnShutdown，进程收到停止信号后
 * 会等待在途结束。本组件另按角色维护在途批次计数，供报告器输出
 * "draining 且在途归零"的安全停止证据。不开放 HTTP 端点。
 */
@Component
public class DrainController {

    private static final Logger log = LoggerFactory.getLogger(DrainController.class);

    private final SyncDrainProperties properties;

    private final ConcurrentMap<String, AtomicInteger> inFlightByRole =
            new ConcurrentHashMap<String, AtomicInteger>();

    /** 排空公告闩：进入排空（或检测失败）后置位，告警只打一次 */
    private volatile boolean drainAnnounced;

    public DrainController(SyncDrainProperties properties) {
        this.properties = properties;
    }

    /** 是否处于排空中：标记文件存在即排空。检测失败按未排空处理（不阻断生产领取） */
    public boolean isDraining() {
        String location = properties.getMarkerFile();
        if (location == null || location.trim().isEmpty()) {
            return false;
        }
        try {
            boolean exists = Files.exists(Paths.get(location.trim()));
            if (exists) {
                if (!drainAnnounced) {
                    log.warn("检测到排空标记文件，各角色停止领取新任务: {}", location);
                }
                drainAnnounced = true;
            }
            return exists;
        } catch (RuntimeException e) {
            // 路径非法等：按未排空处理，只告警一次
            if (!drainAnnounced) {
                log.warn("排空标记文件检测失败（按未排空处理）: {} {}", location, e.getMessage());
                drainAnnounced = true;
            }
            return false;
        }
    }

    /** 在途批次开始/结束（角色粒度）：排空完成判定与报告的数据源 */
    public void beginBatch(String role) {
        counter(role).incrementAndGet();
    }

    public void endBatch(String role) {
        counter(role).decrementAndGet();
    }

    /** 指定角色当前在途批次数 */
    public int inFlight(String role) {
        AtomicInteger counter = inFlightByRole.get(role);
        return counter == null ? 0 : counter.get();
    }

    private AtomicInteger counter(String role) {
        AtomicInteger counter = inFlightByRole.get(role);
        if (counter != null) {
            return counter;
        }
        AtomicInteger fresh = new AtomicInteger();
        AtomicInteger existing = inFlightByRole.putIfAbsent(role, fresh);
        return existing != null ? existing : fresh;
    }

    /** 排空状态单行描述（报告器每周期调用；非排空时返回 null 不打日志） */
    public String drainStatusLine() {
        if (!isDraining()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("排空中 在途=");
        boolean any = false;
        for (String role : new String[]{"scan", "download", "register", "verify"}) {
            int count = inFlight(role);
            if (count > 0) {
                any = true;
            }
            sb.append(role).append(':').append(count).append(' ');
        }
        sb.append(any ? "（等待归零后方可安全停止）" : "（已归零，可安全停止）");
        return sb.toString();
    }

    /** 供测试与报告器确认标记路径有效（Files.exists 的受检异常包装） */
    public static boolean existsQuietly(Path path) {
        try {
            return Files.exists(path);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
