package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 注册调度器（代码设计 7.1 / 10.1 / 13.3）：固定节奏触发分发轮次，
 * 与下载调度使用不同线程池；窗口/容量/退避/防重决策全部在
 * RegistrationDispatcher。角色未启用时零行为（不查库不写库）。
 * 注册角色不支持影子模式（启动契约拦截）。排空标记存在时停止领取。
 * 异常吞掉只告警——调度线程绝不能死。
 */
@Component
public class RegistrationScheduler {

    private static final Logger log = LoggerFactory.getLogger(RegistrationScheduler.class);

    private final RoleOwnershipProperties roleOwnership;

    private final RegistrationDispatcher dispatcher;

    private final DrainController drainController;

    public RegistrationScheduler(RoleOwnershipProperties roleOwnership,
                                 RegistrationDispatcher dispatcher,
                                 DrainController drainController) {
        this.roleOwnership = roleOwnership;
        this.dispatcher = dispatcher;
        this.drainController = drainController;
    }

    @Scheduled(cron = "${sync.scheduler.registration-cron:0 0/3 * * * ?}")
    public void scheduleRegistrationRound() {
        if (!roleOwnership.getRegistration().isEnabled()) {
            return;
        }
        if (drainController.isDraining()) {
            log.info("排空中，本轮跳过注册领取");
            return;
        }
        try {
            dispatcher.dispatchRound();
        } catch (RuntimeException e) {
            log.error("注册调度轮次异常（下轮继续）", e);
        }
    }
}
