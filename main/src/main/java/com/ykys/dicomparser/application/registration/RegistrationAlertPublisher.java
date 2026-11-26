package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.VerificationLevel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 注册链路告警出口（代码设计 7.1 / 12 章 / 13.x，v6）：结构化日志承载，
 * 指标计数由调用方（验证服务）另记。告警字段口径（12 章）：
 * hospital/job/studyUid(短)/traceId/失败等级——不记录患者姓名、患者 ID
 * 和完整 DICOM 数据。v6 无部分序列告警（PartialSeriesPolicy 整体退役）。
 */
@Slf4j
@Component
public class RegistrationAlertPublisher {

    /** 计划/事务数据冲突：保持 REGISTERING，等待人工核查，绝不猜测修复 */
    public void dataConflict(SyncJob job, String detail) {
        log.warn("注册数据冲突，保持REGISTERING待人工核查: job={} {} {}",
                job.getId(), scoped(job), detail);
    }

    /**
     * 可见性验证失败（12 章）：不回退 REGISTERED，由交付用现有 SQL 与调阅方式核查，
     * 决定是否按审批流程人工复活重注册。备注同步落 sync_job.verify_remark。
     */
    public void availabilityVerificationFailed(SyncJob job, VerificationLevel level,
                                               String reportId, String traceId,
                                               List<String> failures) {
        log.warn("可见性验证未通过（状态保持REGISTERED，人工核查）: job={} {} studyUid={} "
                        + "level={} reportId={} traceId={} 事实数={} 首条={}",
                job.getId(), scoped(job), shortUid(job.getStudyInstanceUid()), level, reportId,
                traceId == null ? "-" : traceId, failures.size(),
                failures.isEmpty() ? "-" : failures.get(0));
    }

    /** 脱敏定位：医院 + 目录（不含患者数据） */
    private String scoped(SyncJob job) {
        return job.getHospitalCode() + "/" + job.getRemoteStudyRoot();
    }

    private String shortUid(String uid) {
        if (uid == null) {
            return "(null)";
        }
        return uid.length() <= 8 ? "***" : "..." + uid.substring(uid.length() - 8);
    }
}
