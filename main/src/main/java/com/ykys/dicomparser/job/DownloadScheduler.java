package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 下载调度器（代码设计 6.1 / 10.1 / 13.3）：固定节奏触发分发轮次，
 * 窗口/容量/退避/防重/限流决策全部在 DownloadDispatcher。
 * 角色未启用时零行为（不查库不扫描）；影子模式同样经此入口，
 * 区别只在编排层零业务表写入。排空标记存在时停止领取新检查。
 * 异常吞掉只告警——调度线程绝不能死。
 */
@Component
public class DownloadScheduler {

    private static final Logger log = LoggerFactory.getLogger(DownloadScheduler.class);

    private final RoleOwnershipProperties roleOwnership;

    private final DownloadDispatcher dispatcher;

    private final DrainController drainController;

    public DownloadScheduler(RoleOwnershipProperties roleOwnership,
                             DownloadDispatcher dispatcher,
                             DrainController drainController) {
        this.roleOwnership = roleOwnership;
        this.dispatcher = dispatcher;
        this.drainController = drainController;
    }

    @Scheduled(cron = "${sync.scheduler.download-cron:0 0/2 * * * ?}")
    public void scheduleDownloadRound() {
        if (!roleOwnership.getDownload().isEnabled()) {
            return;
        }
        if (drainController.isDraining()) {
            log.info("排空中，本轮跳过下载领取");
            return;
        }
        try {
            dispatcher.dispatchRound();
        } catch (RuntimeException e) {
            log.error("下载调度轮次异常（下轮继续）", e);
        }
    }
}
