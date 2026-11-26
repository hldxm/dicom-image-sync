package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.application.verification.AvailabilityVerificationService;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncVerificationProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.VerificationResult;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * 可见性验证复核调度（代码设计 12 章 / 18.8，v6 重建于 PR-V5）：
 * 按台账 REGISTERED 抽近期样本（registered_at 回看窗口 + 样本上限受限，
 * 保护 Oracle 与 360 只读负载）幂等重验，补做"注册 CAS 成功后、立即
 * 验证前崩溃"检查的漏网验证。期望源与立即验证同血缘：sync_series
 * 台账行集 + image360 合格行。复核失败只走验证三件套（verify_remark /
 * availability.verify.failed 事件 / 告警），复核通过自愈清除既有备注；
 * 不回退状态、不领取行、不写其他业务表。默认关闭
 * （sync.verification.scheduler-enabled），且注册角色关闭时零行为——
 * 本程序没注册过，复核只会误报别的进程的结果。
 */
@Component
public class VerificationScheduler {

    private static final Logger log = LoggerFactory.getLogger(VerificationScheduler.class);

    private final SyncVerificationProperties properties;
    private final RoleOwnershipProperties roleOwnership;
    private final HospitalProfileProperties profileProperties;
    private final SyncJobRepository jobRepository;
    private final AvailabilityVerificationService verificationService;
    private final DrainController drainController;

    public VerificationScheduler(SyncVerificationProperties properties,
                                 RoleOwnershipProperties roleOwnership,
                                 HospitalProfileProperties profileProperties,
                                 SyncJobRepository jobRepository,
                                 AvailabilityVerificationService verificationService,
                                 DrainController drainController) {
        this.properties = properties;
        this.roleOwnership = roleOwnership;
        this.profileProperties = profileProperties;
        this.jobRepository = jobRepository;
        this.verificationService = verificationService;
        this.drainController = drainController;
    }

    @Scheduled(cron = "${sync.verification.scheduler-cron:0 7/30 * * * ?}")
    public void scheduleVerificationRound() {
        if (!properties.isEnabled() || !properties.isSchedulerEnabled()) {
            return;
        }
        if (!roleOwnership.getRegistration().isEnabled()) {
            return;
        }
        if (drainController.isDraining()) {
            log.info("排空中，本轮跳过验证复核");
            return;
        }
        try {
            dispatchRound();
        } catch (RuntimeException e) {
            log.error("验证复核轮次异常（下轮继续）", e);
        }
    }

    private void dispatchRound() {
        Duration lookback = Duration.ofHours(Math.max(1, properties.getRecheckWindowHours()));
        int sampleLimit = Math.max(1, properties.getSampleLimit());
        for (HospitalProfile profile : profileProperties.buildProfiles().values()) {
            // 只复核注册角色覆盖的医院（验证对象是本程序注册的检查）
            if (!roleOwnership.getRegistration().coversHospital(profile.getHospitalCode())) {
                continue;
            }
            drainController.beginBatch("verify");
            try {
                List<SyncJob> samples = jobRepository.selectRegisteredForRecheck(
                        profile.getHospitalCode(), lookback, sampleLimit);
                for (SyncJob job : samples) {
                    try {
                        VerificationResult result = verificationService.verifyRegistered(
                                job, profile, "recheck-" + job.getId());
                        if (!result.isPassed()) {
                            log.warn("复核未通过: {}/{} reportId={} 事实={}",
                                    job.getHospitalCode(), job.getId(),
                                    result.getReportId(), result.getFailures());
                        }
                    } catch (RuntimeException e) {
                        // 单检查复核异常不中断本轮（verifyRegistered 内部已把查询
                        // 异常按未通过处理，这里兜的是三件套写入之外的意外）
                        log.warn("复核单检查异常（继续）: {}/{} {}",
                                job.getHospitalCode(), job.getId(), e.getMessage());
                    }
                }
            } finally {
                drainController.endBatch("verify");
            }
        }
    }
}
