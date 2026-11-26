package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.application.support.LedgerStatusWriter;
import com.ykys.dicomparser.application.support.PendingArtifactSweeper;
import com.ykys.dicomparser.application.support.ProcessingTraceFactory;
import com.ykys.dicomparser.application.support.StatusMessageFormatter;
import com.ykys.dicomparser.application.verification.AvailabilityVerificationService;
import com.ykys.dicomparser.domain.model.ClaimLostException;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.PlanBuildResult;
import com.ykys.dicomparser.domain.model.RegistrationExamResult;
import com.ykys.dicomparser.domain.model.RegistrationPlan;
import com.ykys.dicomparser.domain.model.RegistrationResult;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.model.UkClaimRecord;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.port.OracleRegistrationRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.UkClaimLedgerRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 单检查注册编排（代码设计 7.1，v6）：计划预校验（全自有血缘，无 DWD）→
 * Oracle 单事务 → REGISTERING→REGISTERED 带令牌 CAS（段末交接清令牌）→
 * 注册完成点 PENDING 悬行扫尾（有则 REGISTERED→APPENDING 无缝转追加）→
 * 异步可见性验证；追加轮（registered_at 非空）加写 append.registered 事件。
 *
 * <p>v6 无负码：一切不满足都是保持 REGISTERING 等待（短消息进 message）
 * 或交还调度（fencing——CLAIM_LOST 停写不解释，租约到期同态接管重做）。
 * CAS 未命中按 CLAIM_LOST/CONCURRENT_CHANGE 让位，绝无条件覆盖状态。
 * 兜底异常只写等待消息后上抛，由调度方记录退避。
 */
@Slf4j
@Service
public class RegistrationExamService {

    /** uk 认领 no-op 完成消息（v3.67 uk 批，指纹可 grep——运维圈定与复活
     *  验收按此前缀 LIKE；文案改动须同步 runbook §7.12 观察面） */
    private static final String UK_CLAIMED_COMPLETED_MESSAGE =
            "注册完成（uk 认领：影像已在其它检查名下注册）";

    @org.springframework.beans.factory.annotation.Autowired
    private com.ykys.dicomparser.application.support.StudyPublicationGuard studyPublicationGuard;

    @org.springframework.beans.factory.annotation.Autowired
    private com.ykys.dicomparser.application.download.MultiSourceIdentityService multiSourceIdentity;

    private final RegistrationPlanFactory planFactory;
    private final OracleRegistrationTransaction oracleTransaction;
    private final LedgerStatusWriter statusWriter;
    private final AvailabilityVerificationService verificationService;
    private final SyncEventRepository eventRepository;
    private final ProcessingTraceFactory traceFactory;
    private final StatusMessageFormatter messageFormatter;
    private final PendingArtifactSweeper pendingSweeper;
    private final UkClaimLedgerRepository ukClaimLedger;
    private final OracleRegistrationRepository oracleRepository;
    private final VerifiedRegistrationCompletion verifiedCompletion;

    public RegistrationExamService(RegistrationPlanFactory planFactory,
                                   OracleRegistrationTransaction oracleTransaction,
                                   LedgerStatusWriter statusWriter,
                                   AvailabilityVerificationService verificationService,
                                   SyncEventRepository eventRepository,
                                   ProcessingTraceFactory traceFactory,
                                   StatusMessageFormatter messageFormatter,
                                   PendingArtifactSweeper pendingSweeper,
                                   UkClaimLedgerRepository ukClaimLedger,
                                   OracleRegistrationRepository oracleRepository,
                                   VerifiedRegistrationCompletion verifiedCompletion) {
        this.planFactory = planFactory;
        this.oracleTransaction = oracleTransaction;
        this.statusWriter = statusWriter;
        this.verificationService = verificationService;
        this.eventRepository = eventRepository;
        this.traceFactory = traceFactory;
        this.messageFormatter = messageFormatter;
        this.pendingSweeper = pendingSweeper;
        this.ukClaimLedger = ukClaimLedger;
        this.oracleRepository = oracleRepository;
        this.verifiedCompletion = verifiedCompletion;
    }

    public RegistrationExamResult process(SyncJob job, HospitalProfile configuredProfile) {
        HospitalProfile profile = configuredProfile.forSource(job.getSourceId());
        com.ykys.dicomparser.application.support.StudyPublicationGuard.Lease studyLease = null;
        String traceId = traceFactory.create(
                job.getHospitalCode() + "/" + job.getId());
        try {
            // 身份机器活跃的院走检查租约与人工扣押判定（含退役最后一个附加来源
            // 后仍已建立身份的院，2026-10-08 外审 R3）；服务未注入=手工构造测试形态
            if (multiSourceIdentity != null && multiSourceIdentity.lineageActive(profile)) {
                if (studyPublicationGuard == null) throw new IllegalStateException("Study guard missing");
                studyLease = studyPublicationGuard.tryAcquire(job.getHospitalCode(), job.getStudyInstanceUid());
                if (studyLease == null) {
                    statusWriter.keepAndExplain(job, "同一检查的其他来源正在发布或注册，稍后重试");
                    return RegistrationExamResult.retryable();
                }
                if (multiSourceIdentity.isStudyHeld(job)) {
                    statusWriter.keepAndExplain(job, "主检查处于人工扣押状态，来源等待处理");
                    return RegistrationExamResult.retryable();
                }
            }
            // build 也在 try 内：构建异常（配置缺失/非法等）同样落等待消息后上抛，
            // 与 Oracle 段同一兜底口径，不让消息覆盖出现空窗
            PlanBuildResult build = planFactory.build(job, profile);
            if (!build.isReady()) {
                if (build.isTerminal()) {
                    // 防御终局（PR-V6c）：已发布但注册侧判确定性非法，交人工裁决，
                    // 不再无限等待重领（REGISTERING→QUARANTINED 合法边）
                    statusWriter.toTerminal(job, SyncJobState.REGISTERING,
                            SyncJobState.QUARANTINED, build.getShortMessage());
                    return RegistrationExamResult.businessRejected();
                }
                statusWriter.keepAndExplain(job, build.getShortMessage());
                return RegistrationExamResult.retryable();
            }
            RegistrationPlan plan = build.getPlan();
            if (plan == null) {
                if (profile.isReuseExistingOracleRegistration()) {
                    throw new ContractViolationException("认领影像必须构建完整登记计划，不能以空计划完成");
                }
                // uk 认领 no-op 完成（v3.67 uk 批＋v3.68 证据批）：影像全部被
                // image360 uk 认领跳过（挂邻号检查名下），本计划无行可写。
                // image360 对手行成功只证发布面、不证 Oracle 已注册（对手检查
                // 可能尚未走到注册段）——按认领台账 SOP 集点查 Oracle，全在场
                // 才收口（外审 R2 假完成面）；任一缺＝证据不足终局转人工
                // （工件已 UK_CLAIMED，回等待只会被同一 no-op 判定再领成
                // 死循环）。跳过 Oracle 事务与可见性验证（本检查根下 image360
                // 零行，PATH 期望源空集天然通过）；PENDING 悬行扫尾照常
                // （认领文件已终局 UK_CLAIMED，countPending 不计）。
                RegistrationExamResult claimCheck = verifyUkClaimedCompletion(job);
                if (claimCheck != null) {
                    return claimCheck;
                }
                log.warn("检查注册完成（uk 认领 no-op，跳过 Oracle 事务）: job={}", job.getId());
                statusWriter.transition(job, SyncJobState.REGISTERING, SyncJobState.REGISTERED,
                        UK_CLAIMED_COMPLETED_MESSAGE, true);
                pendingSweeper.sweepCompletedToAppending(job, profile, "注册完成");
                return RegistrationExamResult.completed();
            }

            RegistrationResult result = oracleTransaction.register(plan);
            if (!result.isComplete()) {
                statusWriter.keepAndExplain(job, "注册未完整，请查日志");
                return RegistrationExamResult.retryable();
            }
            // v3.68 uk 认领证据批：事务 claimed-elsewhere 结果补记认领台账
            //（Oracle 已提交的事实映射，与段末 CAS 先后无关；写失败只响亮
            // 告警不阻断——验证面查不到认领记录会按缺行报失败，事件面可见）
            if (!plan.isReuseExistingRegistration()) recordClaimedSops(job, plan, result);

            // 追加判定（9.1）：首次 REGISTERED CAS 自动落 registered_at；
            // 追加轮（REGISTERED→APPENDING→…→REGISTERING）该列必非空。
            // 崩溃重做首注册时行未到过 REGISTERED，仍为 null——判首注册，正确。
            boolean appending = job.getRegisteredAt() != null;

            // 段末交接：CAS REGISTERING→REGISTERED + 清令牌（发现层复活/追加
            // 通道立即可用）。消息用 REGISTERED 中文标签（与既有 transition 口径一致）。
            if (plan.isReuseExistingRegistration()) {
                String message = verifiedCompletion.complete(job, plan, result);
                job.setState(SyncJobState.REGISTERED.name());
                job.setMessage(message);
                job.setClaimToken(null);
                job.setClaimExpiresAt(null);
            } else {
                statusWriter.transition(job, SyncJobState.REGISTERING, SyncJobState.REGISTERED,
                        SyncJobState.REGISTERED.chineseLabel(), true);
            }

            pendingSweeper.sweepCompletedToAppending(job, profile, "注册完成");
            verificationService.verifyAsync(job, profile, plan, traceId);
            if (appending) {
                eventRepository.record(job.getId(), job.getHospitalCode(),
                        SyncEventTypes.APPEND_REGISTERED,
                        "追加注册完成 series=" + plan.getExpectedSeriesCount()
                                + " images=" + plan.getExpectedImageCount());
            }
            log.info("检查注册完成: job={} series={} images={} appending={}",
                    job.getId(), plan.getExpectedSeriesCount(),
                    plan.getExpectedImageCount(), appending);
            return RegistrationExamResult.completed();
        } catch (ClaimLostException e) {
            // fencing：令牌被接管/状态已流转，立即停写、本轮让位（不写任何列）
            log.warn("注册段令牌失守交还调度: job={} {}", job.getId(), e.getMessage());
            return e.getReason() == com.ykys.dicomparser.domain.model.StateTransitionResult.CLAIM_LOST
                    ? RegistrationExamResult.claimLost()
                    : RegistrationExamResult.concurrentChange();
        } catch (ContractViolationException e) {
            // Oracle 确定性数据冲突（同 UID 多行/HOSPITALID 归属不符/Series·Image
            // 归属与路径冲突）：重试永无成功，走 REGISTERING→QUARANTINED
            // （PR-V6c 边）交人工裁决；瞬态异常维持原有退避（下方兜底）
            log.error("Oracle 契约确定性冲突，终态 QUARANTINED: job={} {}",
                    job.getId(), e.getMessage());
            statusWriter.toTerminal(job, SyncJobState.REGISTERING,
                    SyncJobState.QUARANTINED, "Oracle 契约冲突，转人工裁决: "
                    + e.getMessage());
            eventRepository.record(job.getId(), job.getHospitalCode(),
                    SyncEventTypes.JOB_STATE_CHANGED,
                    "quarantined: oracle contract violation");
            return RegistrationExamResult.businessRejected();
        } catch (Exception e) {
            statusWriter.keepAndExplain(job, messageFormatter.registrationFailure(traceId));
            throw e;
        } finally {
            if (studyLease != null) studyLease.close();
        }
    }

    /**
     * uk 认领 no-op 完成的 Oracle 在场验证（v3.68 uk 认领证据批，外审 R2）：
     * MySQL 认领台账只证 image360 发布面对手行成功，不证 Oracle 已注册。
     * 按台账 SOP 集批查 Oracle（findImagesBySopInstanceUids 索引命中），
     * 全在场＝数据真在库，放行收口；任一缺＝证据不足，REGISTERING→
     * QUARANTINED 响亮转人工。台账空而走到 no-op 出口＝工件指纹与认领
     * 映射记账不一致（发布侧两写同事务、正常流不可能），同样转人工。
     *
     * @return null＝验证通过照常收口；非 null＝已终局 QUARANTINED 的结果。
     */
    private RegistrationExamResult verifyUkClaimedCompletion(SyncJob job) {
        List<UkClaimRecord> claims = ukClaimLedger.findByJob(job.getId());
        if (claims.isEmpty()) {
            log.error("uk 认领台账缺失（no-op 出口无认领行，记账不一致），转人工: job={}",
                    job.getId());
            statusWriter.toTerminal(job, SyncJobState.REGISTERING, SyncJobState.QUARANTINED,
                    "uk 认领台账缺失（工件已 UK_CLAIMED 而认领行不在场），人工核对");
            eventRepository.record(job.getId(), job.getHospitalCode(),
                    SyncEventTypes.JOB_STATE_CHANGED, "quarantined: uk claim ledger missing");
            return RegistrationExamResult.businessRejected();
        }
        Set<String> claimedSops = new LinkedHashSet<String>();
        for (UkClaimRecord claim : claims) {
            claimedSops.add(claim.getSopInstanceUid());
        }
        Set<String> present = new HashSet<String>();
        for (Image row : oracleRepository.findImagesBySopInstanceUids(
                new ArrayList<String>(claimedSops))) {
            present.add(row.getSopInstanceUid());
        }
        int missing = 0;
        for (String sop : claimedSops) {
            if (!present.contains(sop)) {
                missing++;
            }
        }
        if (missing > 0) {
            log.error("uk 认领 Oracle 证据不足（对手影像未注册），转人工: job={} 缺={} 认领={}",
                    job.getId(), missing, claimedSops.size());
            statusWriter.toTerminal(job, SyncJobState.REGISTERING, SyncJobState.QUARANTINED,
                    "uk 认领 Oracle 证据不足（对手影像未注册 " + missing + "/" + claimedSops.size()
                            + "），人工核对");
            eventRepository.record(job.getId(), job.getHospitalCode(),
                    SyncEventTypes.JOB_STATE_CHANGED, "quarantined: uk claim oracle absent");
            return RegistrationExamResult.businessRejected();
        }
        log.warn("uk 认领 Oracle 在场验证通过（对手影像全部在场）: job={} 认领SOP={}",
                job.getId(), claimedSops.size());
        return null;
    }

    /**
     * 事务 claimed-elsewhere 认领补记台账（v3.68 uk 认领证据批）：Oracle
     * 事务返回的认领 SOP 集按计划影像换算 documentPath（台账路径口径与
     * 发布侧认领行一致）落 sync_uk_claim（ODKU 幂等）。写在 Oracle 提交
     * 之后、段末 CAS 之前——认领是已提交事实，CAS 让位不否定映射本身。
     * 写失败只告警不阻断注册收口。
     */
    private void recordClaimedSops(SyncJob job, RegistrationPlan plan, RegistrationResult result) {
        List<String> claimed = result.getClaimedSopInstanceUids();
        if (claimed.isEmpty()) {
            return;
        }
        Map<String, String> pathBySop = new HashMap<String, String>();
        for (Image image : plan.getImages()) {
            pathBySop.putIfAbsent(image.getSopInstanceUid(), image.getDocumentPath());
        }
        List<UkClaimRecord> records = new ArrayList<UkClaimRecord>(claimed.size());
        for (String sop : claimed) {
            String path = pathBySop.get(sop);
            if (path == null) {
                log.warn("认领 SOP 无计划路径，跳过补记: job={} sop尾={}",
                        job.getId(), sop == null ? "(null)" : "..." + sop.substring(Math.max(0, sop.length() - 8)));
                continue;
            }
            records.add(new UkClaimRecord(job.getId(), path, sop, null));
        }
        if (records.isEmpty()) {
            return;
        }
        try {
            ukClaimLedger.insertClaims(records);
            log.warn("事务认领补记台账（claimed-elsewhere）: job={} 认领SOP={}",
                    job.getId(), records.size());
        } catch (RuntimeException e) {
            log.error("事务认领台账补记失败（验证面将按缺行报失败，人工关注）: job={} {}",
                    job.getId(), e.getMessage(), e);
        }
    }
}
