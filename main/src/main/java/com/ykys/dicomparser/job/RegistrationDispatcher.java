package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.registration.RegistrationExamService;
import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.application.support.ExamExecutionGuard;
import com.ykys.dicomparser.application.support.HospitalConcurrencyLimiter;
import com.ykys.dicomparser.application.support.RetryBackoffRegistry;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncExecutorProperties;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.contract.FrozenHospitalCatalog;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.RegistrationExamResult;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.policy.QuietWindowPolicy;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncJobRepository.ClaimReceipt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;

/**
 * 注册分发器（代码设计 7.1 / 9.2，v6）：并发单位为医院本体——每院同一时刻
 * 的注册执行数由 sync.executor.registration-per-hospital-concurrency 控制
 * （缺省 1=批次内串行避免同院 Oracle 业务键冲突，原硬编码语义；2026-09-23
 * 注册提速批 L1 旋钮化：3 分钟轮×每院 1 的结构封顶 20/h，单笔实测仅 2~5s，
 * 并行放开后 xxx5 院组配 4 即 ~1600/h）。放大时跨执行者正确性靠数据库兜底：
 * GENERALSTUDY 唯一索引+GENERALIMAGE (SOP,STATUS) 唯一索引拦同键双插（撞
 * 约束一方回滚退避）；GENERALSERIES 无唯一索引是已知软肋（固定 UID 设备类
 * 并发交插双插双行），此类医院保持 1。使用与下载分离的有界线程池。通道拆码
 * （xxx5_ct/dr/mri）经 canonicalCode 归并到 xxx5 共享同院许可：同院跨通道
 * 各领各的并发许可会拆串行边界，跨通道同 Study 并发查后插双写 Oracle。
 * 许可 key 带 register: 前缀与下载桶隔离（限流器共享单例且首建定容量，裸
 * canonical key 会被下载上限污染同院注册并发）；组内以上次成功提交通道的
 * 后继为遍历起点、零提交轮不消耗游标——防队首通道持续积压饿死后序通道，
 * 亦防跨轮长任务与按调度轮次推进的轮转共振（复审 G1；多许可轮内多次提交
 * 时末次写者即该轮最后成功通道，游标语义不变）。
 * 可领取状态集 {PARSED, REGISTERING}：PARSED 先过静默窗口判定
 * （9.2 矩阵——窗口未到期/锚点未建：不领取、不写消息，静默让位；到期才
 * tryClaim PARSED→REGISTERING）；REGISTERING 走同态接管（崩溃恢复）。
 * 跨执行者正确性由台账令牌保证；进程内 ExamExecutionGuard 是同 JVM 二级防重；
 * 退避冷却中的作业跳过；未配置 oracle-hospital-id 的医院跳过并告警。
 * 线程池拒绝（AbortPolicy）= 容量耗尽：告警并本轮停止提交。
 */
@Component
public class RegistrationDispatcher {

    private static final Logger log = LoggerFactory.getLogger(RegistrationDispatcher.class);

    /** 可领取状态集（9.2）：PARSED 新注册 + REGISTERING 崩溃接管 */
    private static final List<SyncJobState> CLAIMABLE_STATES = Arrays.asList(
            SyncJobState.PARSED, SyncJobState.REGISTERING);

    /**
     * 注册限流命名空间前缀：HospitalConcurrencyLimiter 为下载/注册共享单例且
     * 首建定容量（computeIfAbsent，后到上限不生效）——注册若与下载共用裸
     * canonical key，下载侧先以 max-concurrent-exams 建桶会把同院注册并发
     * 钉在下载容量上（反向初始化还会把下载压到 1）。注册桶恒按 canonical
     * 医院、容量=registration-per-hospital-concurrency（缺省 1），与前缀
     * 隔离的下载通道桶互不污染。
     */
    private static final String REGISTRATION_LIMITER_PREFIX = "register:";

    /**
     * 组内轮转游标（canonical 医院 → 上次成功提交的通道 code）：下次遍历从
     * 它的后继开始；零提交轮（许可忙/空候选/退避/guard/池拒）不消耗游标——
     * 按调度轮次推进会与跨轮长任务共振：任务耗时≈通道数×轮间隔时，空闲时刻
     * 反复落回同一轮转位置，同一通道反复拿证、其余通道持续让位（复审 G1）。
     * 存 code 不存序号：配置增删通道时序号漂移、code 稳定（游标通道被删则
     * 查不到、自然回落原序）。
     */
    private final ConcurrentHashMap<String, String> lastDispatchedByCanonical = new ConcurrentHashMap<>();

    private final SyncJobRepository jobRepository;
    private final SyncEventRepository eventRepository;
    private final HospitalProfileProperties profileProperties;
    private final RoleOwnershipProperties roleOwnership;
    private final ExamExecutionGuard executionGuard;
    private final HospitalConcurrencyLimiter concurrencyLimiter;
    private final RetryBackoffRegistry retryBackoffRegistry;
    private final RegistrationExamService registrationService;
    private final SyncRetryProperties retryProperties;
    private final ThreadPoolTaskExecutor registrationExecutor;
    private final Clock clock;
    private final SyncMetrics metrics;
    private final DrainController drainController;
    private final SyncExecutorProperties executorProperties;

    public RegistrationDispatcher(SyncJobRepository jobRepository,
                                  SyncEventRepository eventRepository,
                                  HospitalProfileProperties profileProperties,
                                  RoleOwnershipProperties roleOwnership,
                                  ExamExecutionGuard executionGuard,
                                  HospitalConcurrencyLimiter concurrencyLimiter,
                                  RetryBackoffRegistry retryBackoffRegistry,
                                  RegistrationExamService registrationService,
                                  SyncRetryProperties retryProperties,
                                  @Qualifier("syncRegistrationExecutor") ThreadPoolTaskExecutor registrationExecutor,
                                  Clock clock,
                                  SyncMetrics metrics,
                                  DrainController drainController,
                                  SyncExecutorProperties executorProperties) {
        this.jobRepository = jobRepository;
        this.eventRepository = eventRepository;
        this.profileProperties = profileProperties;
        this.roleOwnership = roleOwnership;
        this.executionGuard = executionGuard;
        this.concurrencyLimiter = concurrencyLimiter;
        this.retryBackoffRegistry = retryBackoffRegistry;
        this.registrationService = registrationService;
        this.retryProperties = retryProperties;
        this.registrationExecutor = registrationExecutor;
        this.clock = clock;
        this.metrics = metrics;
        this.drainController = drainController;
        this.executorProperties = executorProperties;
    }

    public void dispatchRound() {
        if (!roleOwnership.getRegistration().isEnabled()) {
            return;
        }
        int capacity = ExecutorCapacityProbe.remainingCapacity(registrationExecutor);
        if (capacity <= 0) {
            log.warn("注册线程池无剩余容量，本轮跳过");
            return;
        }
        Map<String, HospitalProfile> profiles = profileProperties.buildProfiles();
        // 按医院本体分组（同院通道共享注册串行许可），组内以上次成功提交
        // 通道的后继为遍历起点：固定目录顺序下队首通道持续积压（xxx5 CT
        // 存量 3.4 万）会让后序通道每轮 tryAcquire 失败即让位、长期近零
        // 注册；零提交轮不消耗游标，轮转推进绑定真实执行机会
        Map<String, List<HospitalProfile>> groups = new LinkedHashMap<String, List<HospitalProfile>>();
        for (HospitalProfile profile : profiles.values()) {
            if (!roleOwnership.getRegistration().coversHospital(profile.getHospitalCode())) {
                continue;
            }
            if (!profile.isOracleHospitalIdConfigured()) {
                // 未配置 Oracle 院内码的医院不注册（启动校验应已拒绝；此处兜底，PlanFactory 同款告警）
                log.debug("医院未配置 oracle-hospital-id，跳过注册: {}", profile.getHospitalCode());
                continue;
            }
            groups.computeIfAbsent(FrozenHospitalCatalog.canonicalCode(profile.getHospitalCode()),
                    k -> new ArrayList<HospitalProfile>()).add(profile);
        }
        for (Map.Entry<String, List<HospitalProfile>> group : groups.entrySet()) {
            if (capacity <= 0) {
                break;
            }
            List<HospitalProfile> members = group.getValue();
            if (members.size() > 1) {
                // 上次成功提交通道的后继做起点；遇忙/空候选/退避/池拒的轮次
                // 零提交、游标不动（绑定真实执行机会，防跨轮长任务共振，复审 G1）
                String lastDone = lastDispatchedByCanonical.get(group.getKey());
                if (lastDone != null) {
                    int idx = -1;
                    for (int i = 0; i < members.size(); i++) {
                        if (members.get(i).getHospitalCode().equals(lastDone)) {
                            idx = i;
                            break;
                        }
                    }
                    if (idx >= 0) {
                        int start = (idx + 1) % members.size();
                        if (start > 0) {
                            Collections.rotate(members, -start);
                        }
                    }
                    // idx<0：游标通道已从配置移除，回落原序
                }
            }
            for (HospitalProfile profile : members) {
                if (capacity <= 0) {
                    break;
                }
                capacity = dispatchHospital(profile, capacity);
            }
        }
    }

    /** 单医院领取；返回本轮剩余容量（<=0 表示应停止全部提交） */
    private int dispatchHospital(HospitalProfile profile, int capacity) {
        int fetch = Math.min(capacity, Math.max(1, profile.getBatchLimit()));
        List<SyncJob> candidates = jobRepository.selectClaimable(
                profile.getHospitalCode(), CLAIMABLE_STATES, fetch);
        if (candidates.isEmpty()) {
            return capacity;
        }
        int submitted = 0;
        for (SyncJob job : candidates) {
            if (capacity <= 0) {
                break;
            }
            String jobScopedKey = job.getHospitalCode() + "/" + job.getId();
            if (!retryBackoffRegistry.isAllowed(jobScopedKey, clock.instant())) {
                continue;
            }
            if (!executionGuard.tryEnter(ExamExecutionGuard.Namespace.REGISTER, jobScopedKey)) {
                continue;
            }
            String canonical = FrozenHospitalCatalog.canonicalCode(profile.getHospitalCode());
            Optional<HospitalConcurrencyLimiter.Lease> leaseOpt =
                    concurrencyLimiter.tryAcquire(
                            REGISTRATION_LIMITER_PREFIX + canonical,
                            executorProperties.getRegistrationPerHospitalConcurrency());
            if (!leaseOpt.isPresent()) {
                executionGuard.exit(ExamExecutionGuard.Namespace.REGISTER, jobScopedKey);
                log.info("医院注册并发已满，本轮停止领取: {} 剩余待领={}",
                        profile.getHospitalCode(), candidates.size() - submitted);
                return capacity;
            }
            HospitalConcurrencyLimiter.Lease lease = leaseOpt.get();
            try {
                registrationExecutor.execute(() -> runOne(job, profile, lease));
            } catch (RejectedExecutionException e) {
                lease.close();
                executionGuard.exit(ExamExecutionGuard.Namespace.REGISTER, jobScopedKey);
                log.warn("注册线程池拒绝提交（容量耗尽），本轮停止: {}", profile.getHospitalCode());
                return capacity;
            }
            capacity--;
            submitted++;
            // 轮转游标推进绑定真实执行机会：仅提交成功才记（同组单许可下一轮
            // 至多一个成功提交，末次写者即该轮唯一/最后的成功通道）
            lastDispatchedByCanonical.put(canonical, profile.getHospitalCode());
        }
        if (submitted > 0) {
            log.info("医院本轮提交台账作业注册: {} 数量={}",
                    profile.getHospitalCode(), submitted);
        }
        return capacity;
    }

    /**
     * worker：PARSED 先过静默窗口（未到期/无锚点=不领取不写消息静默让位，
     * 9.2 矩阵），到期/接管态才竞争领取；成功后交编排。
     */
    private void runOne(SyncJob job, HospitalProfile profile,
                        HospitalConcurrencyLimiter.Lease lease) {
        drainController.beginBatch("register");
        String jobScopedKey = job.getHospitalCode() + "/" + job.getId();
        try {
            SyncJobState parked = job.stateEnum();
            if (parked == SyncJobState.PARSED) {
                QuietWindowPolicy.Outcome outcome =
                        QuietWindowPolicy.evaluate(job, profile, clock.instant());
                if (outcome != QuietWindowPolicy.Outcome.EXPIRED) {
                    // 静默让位：不领取、不写消息（写消息会把"静默等待"刷进
                    // 台账造成每轮写放大）；下轮窗口到期自然进队列
                    log.debug("静默窗口未放行，本轮不领取: {} outcome={}", jobScopedKey, outcome);
                    metrics.increment("sync_job_processed_total",
                            "role=register", "hospital=" + profile.getHospitalCode(),
                            "outcome=" + (outcome == QuietWindowPolicy.Outcome.NO_ANCHOR
                                    ? "ANCHOR_HOLD" : "QUIET_WINDOW_HOLD"));
                    return;
                }
            }
            Optional<ClaimReceipt> receiptOpt = claim(job, parked);
            if (!receiptOpt.isPresent()) {
                // 状态已流转或租约被持有：本轮放弃，不静默重试
                log.debug("领取未命中，放弃本轮: {} 态={}", jobScopedKey, parked);
                metrics.increment("sync_job_processed_total",
                        "role=register", "hospital=" + profile.getHospitalCode(),
                        "outcome=CLAIM_MISS");
                return;
            }
            ClaimReceipt receipt = receiptOpt.get();
            job.setClaimToken(receipt.getClaimToken());
            job.setClaimExpiresAt(receipt.getClaimExpiresAt());
            // 移动式领取已推进 DB 态（PARSED→REGISTERING），内存态同步回写
            // （与下载侧 DownloadDispatcher 同款，PR-V6b 修复当年漏了注册侧）：
            // 编排 fencing 断言与消息写入守卫都按内存态判，陈旧 PARSED 会令
            // 计划工厂近瞬 waiting 且消息被 updateMessageIfChanged 的 state
            // 守卫拦成 0 行（静默不写），作业持活租约对调度隐形至 claim-lease
            // 过期——每笔首注册被强制罚一个租约期的排队（2026-09-28 生产定案）
            job.setState(parked == SyncJobState.PARSED ? SyncJobState.REGISTERING.name()
                    : parked.name());
            eventRepository.record(job.getId(), job.getHospitalCode(),
                    SyncEventTypes.JOB_CLAIMED, "register: " + parked.chineseLabel());
            RegistrationExamResult result = registrationService.process(job, profile);
            if (result.isCompleted()) {
                // 成功清退避（对齐下载链口径）：退避是失败证据的冷却，成功即彻底清除
                retryBackoffRegistry.recordSuccess(jobScopedKey);
            } else if (result.getType() == RegistrationExamResult.Type.RETRYABLE) {
                // not-ready/注册未完整也记退避（2026-09-11 灰度审查 P3）：waiting
                // 大多是持久事实（数据待核查/配置缺失），不记退避=isAllowed 恒真、
                // 每 3min 轮询重领空转；退避 30s→24h 封顶，状态好转即成功清零
                retryBackoffRegistry.recordFailure(jobScopedKey, clock.instant());
            }
            log.info("检查注册结束: {} 结果={}", jobScopedKey, result.getType());
            metrics.increment("sync_job_processed_total",
                    "role=register", "hospital=" + profile.getHospitalCode(),
                    "outcome=" + result.getType());
        } catch (RuntimeException e) {
            // 兜底异常已在编排层写消息后上抛；这里记录退避——编排类注释承诺的
            // "由调度方记录退避"原实现只 log 不记，isAllowed 永真，Oracle 长期
            // 不可用时每轮重领无冷却（下载链 f8e16e1 已修同型缺口）
            retryBackoffRegistry.recordFailure(jobScopedKey, clock.instant());
            log.error("检查注册兜底异常: {}", jobScopedKey, e);
            metrics.increment("sync_job_processed_total",
                    "role=register", "hospital=" + profile.getHospitalCode(),
                    "outcome=EXCEPTION");
        } finally {
            drainController.endBatch("register");
            lease.close();
            executionGuard.exit(ExamExecutionGuard.Namespace.REGISTER, jobScopedKey);
        }
    }

    /** 领取分派：PARSED 移动式领取转 REGISTERING；REGISTERING 同态接管（崩溃恢复） */
    private Optional<ClaimReceipt> claim(SyncJob job, SyncJobState state) {
        Duration lease = retryProperties.getClaimLease();
        if (state == SyncJobState.PARSED) {
            return jobRepository.tryClaim(job.getId(), SyncJobState.PARSED,
                    SyncJobState.REGISTERING, lease);
        }
        return jobRepository.acquireLease(job.getId(), SyncJobState.REGISTERING, lease);
    }
}
