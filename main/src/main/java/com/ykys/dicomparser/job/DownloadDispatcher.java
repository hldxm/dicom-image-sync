package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.download.LedgerDownloadService;
import com.ykys.dicomparser.application.support.DispatchEligibilityRegistry;
import com.ykys.dicomparser.application.support.DownloadStallWatchdog;
import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.application.support.ExamExecutionGuard;
import com.ykys.dicomparser.application.support.HospitalConcurrencyLimiter;
import com.ykys.dicomparser.application.support.ObservationRegistry;
import com.ykys.dicomparser.application.support.RetryBackoffRegistry;
import com.ykys.dicomparser.application.support.SourceObservationRegistry;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncFilesystemProperties;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.DownloadJobResult;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncJobRepository.ClaimReceipt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 下载分发器（代码设计 6.1，v6）：按线程池剩余容量超额领取（fetch =
 * min(capacity, batchLimit*2)，领取多、执行少——未领到的作业保持原状态，
 * 下轮继续，不静默丢任务）。逐院查询可领取状态集六态（DISCOVERED/
 * OBSERVING/READY/TRANSFERRING/STAGED/APPENDING——DISCOVERED/READY 走
 * tryClaim 移动式领取，停靠态走 acquireLease 同态接管），worker 内竞争
 * 领取，跨执行者正确性由台账令牌保证；进程内 ExamExecutionGuard 仍是
 * 同 JVM 二级防重。退避冷却中的作业跳过；冷却占满领取窗时按窗口翻倍
 * 深取（上限 8×）直到取到可提交作业或取空——防"满窗全冷却=本轮必空转"；
 * 每院并发租约；磁盘高水位本轮停领。
 *
 * <p>持续补位调度（2026-09-28 下载调度改造，设计主线"到期才参与调度 +
 * 完成即补位"）：①静默观察未放行的作业由编排层登记派发到期
 * （DispatchEligibilityRegistry），候选过滤跳过未到期作业，等待不挡
 * 新活——领取窗被退避冷却/未到期等待占满时同样翻倍深取；②worker 收尾
 * 立即触发一轮派发（单飞合并：cron 与完成事件并发时同一时刻只跑一个
 * 派发循环，跑不进的置 pending 由在跑轮次收尾补跑），cron 保留为漏唤醒
 * 兜底；无冷却的可重试出口（空源等待/FTP 探活观察/领取未中/令牌被接管）
 * 原先由 cron 节奏限速，补位前统一登记最短再领间隔防同一循环热重领；
 * ③观察登记清理降频为分钟级（派发轮随完成事件高频化，每轮全清
 * 变成写放大）。并发许可/领取 CAS/租约/磁盘水位/公平分配/故障退避全部
 * 原样保留。
 * 线程池拒绝（AbortPolicy）= 容量耗尽：告警并本轮停止提交。
 * 挂死加固（2026-09 旧链 8 月事故教训）：防重位/院并发许可按 claim-lease
 * 可强占回收（挂死线程永不返回 finally，进程内防线不得比 DB 租约更严）；
 * 停滞看门狗在"在途存在且持续零返回"超阈值时打独立事件——失败/异常/
 * 领取未命中都算活着，零返回才是挂死特征。强占以零返回证据为门禁
 * （guard-preempt-quiet 缺省 2h）：无证据时传 null 租约=永不强占的
 * 旧语义——占用时长区分不了健康长任务与挂死（2026-09-09 B08-0023
 * 强占-重启活锁，测试集 P0 回归）。
 */
@Component
public class DownloadDispatcher {

    private static final Logger log = LoggerFactory.getLogger(DownloadDispatcher.class);

    /** 可领取状态集（6.1）：DISCOVERED/OBSERVING 轮询、TRANSFERRING 续跑、APPENDING 追加 */
    private static final List<SyncJobState> CLAIMABLE_STATES = Arrays.asList(
            SyncJobState.DISCOVERED, SyncJobState.OBSERVING, SyncJobState.READY,
            SyncJobState.TRANSFERRING, SyncJobState.STAGED, SyncJobState.APPENDING);

    private final SyncJobRepository jobRepository;
    private final SyncEventRepository eventRepository;
    private final HospitalProfileProperties profileProperties;
    private final RoleOwnershipProperties roleOwnership;
    private final ExamExecutionGuard executionGuard;
    private final HospitalConcurrencyLimiter concurrencyLimiter;
    private final RetryBackoffRegistry retryBackoffRegistry;
    private final ObservationRegistry observationRegistry;
    private final SourceObservationRegistry sourceObservationRegistry;
    private final DispatchEligibilityRegistry dispatchEligibility;
    private final LedgerDownloadService downloadService;
    private final SyncFilesystemProperties filesystemProperties;
    private final SyncRetryProperties retryProperties;
    private final ThreadPoolTaskExecutor downloadExecutor;
    private final Clock clock;
    private final SyncMetrics metrics;
    private final DrainController drainController;

    /** 每次提交的防重/限流属主令牌序列（挂死加固：强占后旧令牌 exit 不误删新条目） */
    private final AtomicLong attemptSequence = new AtomicLong();

    /** 派发循环单飞闩（完成即补位）：同一时刻只跑一个派发循环，并发触发合并 */
    private final AtomicBoolean dispatchInFlight = new AtomicBoolean(false);

    /** 单飞合并的待办闩：派发循环收尾时看到即再补一轮（解锁后复检兜竞态窗） */
    private final AtomicBoolean refillPending = new AtomicBoolean(false);

    /** 观察登记清理频控基准（nanoTime；完成即补位后派发轮高频化，清理降频） */
    private volatile long lastObservationPurgeNanos;

    private static final long OBSERVATION_PURGE_INTERVAL_NANOS = Duration.ofSeconds(60).toNanos();

    /**
     * 释放节奏兜底（完成即补位）：无冷却可重试出口的最短再领间隔。这些
     * 出口（空源等待/FTP 探活观察/领取未中/令牌被接管）原先靠 cron 节奏
     * 限速，完成即补位令本轮释放即刻可被补位轮重领——不兜底会在同一循环
     * 里对同一作业反复领取热循环（空源确认窗 30m 跨度内每秒级一次 LIST）。
     * 已有退避冷却或到期登记（更晚）的出口不受影响
     */
    private static final Duration RELEASE_PACING = Duration.ofSeconds(60);

    private final DownloadStallWatchdog stallWatchdog = new DownloadStallWatchdog();

    public DownloadDispatcher(SyncJobRepository jobRepository,
                              SyncEventRepository eventRepository,
                              HospitalProfileProperties profileProperties,
                              RoleOwnershipProperties roleOwnership,
                              ExamExecutionGuard executionGuard,
                              HospitalConcurrencyLimiter concurrencyLimiter,
                              RetryBackoffRegistry retryBackoffRegistry,
                              ObservationRegistry observationRegistry,
                              SourceObservationRegistry sourceObservationRegistry,
                              DispatchEligibilityRegistry dispatchEligibility,
                              LedgerDownloadService downloadService,
                              SyncFilesystemProperties filesystemProperties,
                              SyncRetryProperties retryProperties,
                              @Qualifier("syncDownloadExecutor") ThreadPoolTaskExecutor downloadExecutor,
                              Clock clock,
                              SyncMetrics metrics,
                              DrainController drainController) {
        this.jobRepository = jobRepository;
        this.eventRepository = eventRepository;
        this.profileProperties = profileProperties;
        this.roleOwnership = roleOwnership;
        this.executionGuard = executionGuard;
        this.concurrencyLimiter = concurrencyLimiter;
        this.retryBackoffRegistry = retryBackoffRegistry;
        this.observationRegistry = observationRegistry;
        this.sourceObservationRegistry = sourceObservationRegistry;
        this.dispatchEligibility = dispatchEligibility;
        this.downloadService = downloadService;
        this.filesystemProperties = filesystemProperties;
        this.retryProperties = retryProperties;
        this.downloadExecutor = downloadExecutor;
        this.clock = clock;
        this.metrics = metrics;
        this.drainController = drainController;
    }

    public void dispatchRound() {
        if (!roleOwnership.getDownload().isEnabled()) {
            return;
        }
        // 单飞合并（完成即补位，2026-09-28）：cron 与 worker 完成事件并发触发时
        // 同一时刻只跑一个派发循环，跑不进的置 pending——在跑轮次收尾看到
        // pending 会再补一轮；解锁后复检兜住"内层检查后~解锁前"置位的补位
        // 事件（漏掉的由下一次完成事件或 cron 兜底，最坏延迟一个调度刻度）
        while (true) {
            if (!dispatchInFlight.compareAndSet(false, true)) {
                refillPending.set(true);
                return;
            }
            try {
                doDispatchRound();
                while (refillPending.getAndSet(false)) {
                    doDispatchRound();
                }
            } finally {
                dispatchInFlight.set(false);
            }
            if (!refillPending.get()) {
                return;
            }
        }
    }

    /** 一轮完整派发（原 dispatchRound 主体；排空标记集中在此把关，覆盖完成补位入口） */
    private void doDispatchRound() {
        if (drainController.isDraining()) {
            log.info("排空中，本轮跳过下载领取");
            return;
        }
        purgeObservationRegistries();
        long nowNanos = System.nanoTime();
        stallWatchdog.noteDispatchRound(nowNanos);
        int capacity = ExecutorCapacityProbe.remainingCapacity(downloadExecutor);
        int inFlight = drainController.inFlight("download");
        announceStallIfDue(nowNanos, capacity, inFlight);
        // 强占门禁（P0 修复）：仅当看门狗给出零返回证据（在途>0 且静默超
        // guard-preempt-quiet）才把租约传给防重位/院并发启用强占；否则
        // 传 null=永不强占的旧语义，健康长任务不因占用时长被误判挂死
        boolean preemptAllowed = stallWatchdog.quietExceeded(nowNanos, inFlight,
                retryProperties.getGuardPreemptQuiet());
        if (capacity <= 0) {
            log.warn("下载线程池无剩余容量，本轮跳过");
            return;
        }
        Map<String, HospitalProfile> profiles = profileProperties.buildProfiles();
        for (Map.Entry<String, HospitalProfile> entry : profiles.entrySet()) {
            if (capacity <= 0) {
                break;
            }
            HospitalProfile profile = entry.getValue();
            if (!roleOwnership.getDownload().coversHospital(profile.getHospitalCode())) {
                continue;
            }
            if (profile.getFinalRoot() == null || profile.getFinalRoot().trim().isEmpty()) {
                // 未配置最终根的医院不可下载（暂存与发布都需要落点）
                log.debug("医院未配置 finalRoot，跳过: {}", profile.getHospitalCode());
                continue;
            }
            if (diskAboveHighWatermark(profile)) {
                log.warn("医院本地根磁盘高于水位线，本轮停止领取: {}", profile.getHospitalCode());
                continue;
            }
            capacity = dispatchHospital(profile, capacity, preemptAllowed);
        }
    }

    /**
     * 观察登记过期清理（静态分析 F-09）：内存观察注册表长期运行慢泄漏
     * （条目随检查/端点增长，成功即清但失败尾部滞留）。完成即补位后派发轮
     * 随完成事件高频化，清理降频为分钟级（登记只随真实等待产生，粒度不受
     * 派发频率影响）。RetryConditionObservationRegistry 是 ObservationRegistry
     * 的语义视图（同一单例），清 delegate 即全覆盖。保留窗口
     * observation-retention-hours 缺省 24h，远大于任何观察事实的生效窗口
     * （空源确认 30m、FTP 确认 2h），清掉的只是早已失效的残留。
     */
    private void purgeObservationRegistries() {
        long nowNanos = System.nanoTime();
        if (nowNanos - lastObservationPurgeNanos < OBSERVATION_PURGE_INTERVAL_NANOS) {
            return;
        }
        lastObservationPurgeNanos = nowNanos;
        Instant cutoff = clock.instant()
                .minus(Duration.ofHours(retryProperties.getObservationRetentionHours()));
        observationRegistry.purgeExpired(cutoff);
        sourceObservationRegistry.purgeExpired(cutoff);
        dispatchEligibility.purgeExpired(clock.instant());
    }

    /**
     * 停滞看门狗接线（挂死加固）：在途存在且静默超阈值 → 独立事件+ERROR，
     * 单次触发。在途计数用 DrainController 的角色计数——挂死线程的
     * endBatch 永不执行，泄漏的在途正是判据的一半（另一半是零返回）。
     */
    private void announceStallIfDue(long nowNanos, int capacity, int inFlight) {
        DownloadStallWatchdog.StallFacts facts = stallWatchdog.evaluate(nowNanos,
                inFlight, capacity,
                retryProperties.getDownloadStalledQuiet());
        if (facts == null) {
            return;
        }
        eventRepository.record(null, "SYSTEM",
                com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_DISPATCH_STALLED,
                "quietSeconds=" + Duration.ofNanos(facts.quietNanos()).getSeconds()
                        + " inFlight=" + facts.inFlight()
                        + " poolCapacity=" + facts.poolCapacity()
                        + " hint=suspected-hung-workers-check-finalroot-storage-then-restart");
        log.error("下载停滞：在途 {} 个作业已 {} 无任何 worker 返回（疑似挂死，典型如落盘路径/"
                        + "存储故障）。挂死线程无法回收，修复存储或调整 finalRoot 后重启进程",
                facts.inFlight(), Duration.ofNanos(facts.quietNanos()));
    }

    /** 单医院领取；返回本轮剩余容量（<=0 表示应停止全部提交）。preemptAllowed=是否具备强占证据 */
    private int dispatchHospital(HospitalProfile profile, int capacity, boolean preemptAllowed) {
        int fetch = Math.min(capacity, Math.max(1, profile.getBatchLimit() * 2));
        List<SyncJob> candidates = jobRepository.selectClaimable(
                profile.getHospitalCode(), CLAIMABLE_STATES, fetch);
        candidates = fetchBeyondDeferred(profile, candidates, fetch);
        if (candidates.isEmpty()) {
            return capacity;
        }
        int submitted = 0;
        for (SyncJob job : candidates) {
            if (capacity <= 0) {
                break;
            }
            String jobScopedKey = job.getHospitalCode() + "/" + job.getId();
            if (!submittable(job, clock.instant())) {
                continue;
            }
            String attemptToken = Long.toHexString(attemptSequence.incrementAndGet());
            // 无零返回证据时传 null 租约：guard/院并发都回到"永不强占"的旧语义
            Duration guardLease = preemptAllowed ? retryProperties.getClaimLease() : null;
            ExamExecutionGuard.EnterResult enter = executionGuard.tryEnterLeased(
                    ExamExecutionGuard.Namespace.DOWNLOAD, jobScopedKey, attemptToken,
                    guardLease);
            if (enter == ExamExecutionGuard.EnterResult.OCCUPIED) {
                continue;
            }
            if (enter == ExamExecutionGuard.EnterResult.PREEMPTED) {
                // 持有超过租约=疑似挂死，接管（DB 租约同刻到期可领；原持有者若
                // 苏醒，写库即撞令牌 fencing 停写——与跨 JVM 接管同一兜底）
                eventRepository.record(job.getId(), job.getHospitalCode(),
                        com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_GUARD_PREEMPTED,
                        "download: lease=" + retryProperties.getClaimLease()
                                + " key=" + jobScopedKey);
                log.warn("防重位按租约强占（原持有者疑似挂死）: {}", jobScopedKey);
            }
            Optional<HospitalConcurrencyLimiter.Lease> leaseOpt =
                    concurrencyLimiter.tryAcquire(profile.getHospitalCode(),
                            profile.getMaxConcurrentExams(), attemptToken,
                            guardLease);
            if (!leaseOpt.isPresent()) {
                executionGuard.exit(ExamExecutionGuard.Namespace.DOWNLOAD, jobScopedKey,
                        attemptToken);
                log.info("医院并发已满，本轮停止领取: {} 剩余待领={}",
                        profile.getHospitalCode(), candidates.size() - submitted);
                return capacity;
            }
            HospitalConcurrencyLimiter.Lease lease = leaseOpt.get();
            try {
                downloadExecutor.execute(() -> runOne(job, profile, lease, attemptToken));
            } catch (RejectedExecutionException e) {
                lease.close();
                executionGuard.exit(ExamExecutionGuard.Namespace.DOWNLOAD, jobScopedKey,
                        attemptToken);
                log.warn("下载线程池拒绝提交（容量耗尽），本轮停止: {}", profile.getHospitalCode());
                return capacity;
            }
            capacity--;
            submitted++;
        }
        if (submitted > 0) {
            log.info("医院本轮提交台账作业处理: {} 数量={}",
                    profile.getHospitalCode(), submitted);
        }
        return capacity;
    }

    /** 候选可提交判据：退避冷却已过 ∧ 派发到期（静默等待未到期的跳过，不挡新活） */
    private boolean submittable(SyncJob job, Instant now) {
        String jobScopedKey = job.getHospitalCode() + "/" + job.getId();
        return retryBackoffRegistry.isAllowed(jobScopedKey, now)
                && dispatchEligibility.isEligible(jobScopedKey, now);
    }

    /**
     * 满窗全被跳过时翻倍深取（2026-09-28 泛化）：领取窗口被退避冷却或
     * 静默等待未到期的作业占满时，按窗口尺寸逐次翻倍重取（2×/4×/…/32× 封顶），
     * 直到取到可提交作业或取空。被跳过作业自身仍由调用方 submittable 逐个
     * 过滤——不改退避/到期语义，只防"窗口全被等待占满=本轮必空转"（静默
     * 等待作业按 FIFO 排在最前，完成即补位后等待集常态数十——不深取会把
     * 新活全挡在后面）。
     * 32× 封顶（2026-10-19 xxx1 领取窗饿死批）：8× 帽下 96 窗=768，被
     * 801 行 READY 无终局回灌族（源端持续变化振荡）恰好堵死，队尾 185 万
     * DISCOVERED 数学上永不可见、六天零下载。帽抬到 32×（3072）覆盖该
     * 形态；等待集若再涨破 32× 仍是结构死区（根治需 SQL 侧可领性列，挂账）。
     * 【根治已落地（同日领取窗饿死根治二批）】：退避/静默到期经
     * JobEligibilityMirror 镜像到 sync_job.next_eligible_at，
     * selectClaimable 在 SQL 层过滤等待行——等待集无论多大都不占窗，
     * 深取降级为镜像写库失败时的兜底路径（SQL 可见性与内存门禁短暂
     * 不一致时，仍靠本方法翻倍捞到可提交行），语义保留、常态零成本。
     */
    private List<SyncJob> fetchBeyondDeferred(HospitalProfile profile,
                                              List<SyncJob> base, int baseFetch) {
        if (base.size() < baseFetch) {
            return base; // 未拉满窗口：窗口内必有可提交候选，无需深取
        }
        for (SyncJob job : base) {
            if (submittable(job, clock.instant())) {
                return base; // 窗口内有可提交作业
            }
        }
        int limit = baseFetch * 32;
        int fetch = baseFetch;
        while (fetch < limit) {
            fetch = Math.min(fetch * 2, limit);
            List<SyncJob> wider = jobRepository.selectClaimable(
                    profile.getHospitalCode(), CLAIMABLE_STATES, fetch);
            for (SyncJob job : wider) {
                if (submittable(job, clock.instant())) {
                    return wider;
                }
            }
            if (wider.size() < fetch) {
                break; // 取空：全院可领集就这么大，再深取也是同一批
            }
        }
        log.info("领取窗口全为退避冷却/静默等待作业，深取后无可提交: {}",
                profile.getHospitalCode());
        return base;
    }

    /** worker：先竞争领取（tryClaim 移动式 / acquireLease 同态接管），成功才执行编排 */
    private void runOne(SyncJob job, HospitalProfile profile,
                        HospitalConcurrencyLimiter.Lease lease, String attemptToken) {
        drainController.beginBatch("download");
        String jobScopedKey = job.getHospitalCode() + "/" + job.getId();
        DownloadJobResult result = null;
        try {
            SyncJobState parked = job.stateEnum();
            Optional<ClaimReceipt> receiptOpt = claim(job, parked);
            if (!receiptOpt.isPresent()) {
                // 状态已流转或租约被持有：本轮放弃，不静默重试
                log.debug("领取未命中，放弃本轮: {} 态={}", jobScopedKey, parked);
                metrics.increment("sync_job_processed_total",
                        "role=download", "hospital=" + profile.getHospitalCode(),
                        "outcome=CLAIM_MISS");
                return;
            }
            ClaimReceipt receipt = receiptOpt.get();
            job.setClaimToken(receipt.getClaimToken());
            job.setClaimExpiresAt(receipt.getClaimExpiresAt());
            // 移动式领取已推进 DB 态（DISCOVERED→OBSERVING / READY→TRANSFERRING），
            // 内存态同步回写：process() 的状态门控按内存态分支，陈旧态会跳过
            // 静默观察/门禁，段末 CAS 直接撞非法转移违例（PR-V6b，测试集 A01-0009）
            job.setState(parked == SyncJobState.DISCOVERED ? SyncJobState.OBSERVING.name()
                    : parked == SyncJobState.READY ? SyncJobState.TRANSFERRING.name()
                    : parked.name());
            eventRepository.record(job.getId(), job.getHospitalCode(),
                    com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_CLAIMED,
                    "download: " + parked.chineseLabel());
            result = downloadService.process(job, profile);
            log.info("台账作业处理结束: {} 结果={}", jobScopedKey, result.getType());
            metrics.increment("sync_job_processed_total",
                    "role=download", "hospital=" + profile.getHospitalCode(),
                    "outcome=" + result.getType());
        } catch (RuntimeException e) {
            // 兜底异常已在编排层写消息后上抛；这里只记录，不影响其余作业
            log.error("台账作业处理兜底异常: {}", jobScopedKey, e);
            metrics.increment("sync_job_processed_total",
                    "role=download", "hospital=" + profile.getHospitalCode(),
                    "outcome=EXCEPTION");
        } finally {
            // finally 触达=活着：刷新停滞基准并复位公告状态（挂死线程永不至此）
            stallWatchdog.noteWorkerReturn(System.nanoTime());
            drainController.endBatch("download");
            lease.close();
            executionGuard.exit(ExamExecutionGuard.Namespace.DOWNLOAD, jobScopedKey,
                    attemptToken);
            // 释放节奏兜底（2026-09-28 完成即补位）：可重试且无任何冷却的出口
            // （空源等待/FTP 探活观察/领取未中/令牌被接管）登记最短再领间隔，
            // 防补位轮在同一循环里对同一作业反复领取热循环；已有退避冷却或
            // 到期登记（静默等待的自然到期时刻更晚）的保持原语义不动
            Instant releaseNow = clock.instant();
            if (outcomeNeedsReleasePacing(result)
                    && retryBackoffRegistry.isAllowed(jobScopedKey, releaseNow)
                    && dispatchEligibility.isEligible(jobScopedKey, releaseNow)) {
                dispatchEligibility.defer(jobScopedKey, releaseNow.plus(RELEASE_PACING));
            }
            // 完成即补位（2026-09-28）：许可与防重位已还，立即触发一轮派发把
            // 空出的名额交给下一项可执行作业，不等下一次 cron。放 finally 末位
            // ——补位轮异常不影响本 worker 的收尾语义（cron 兜底仍在）
            try {
                dispatchRound();
            } catch (RuntimeException e) {
                log.error("完成补位派发轮异常（不影响收尾，cron 兜底）: {}", jobScopedKey, e);
            }
        }
    }

    /**
     * 释放节奏兜底的适用面：编排结果为可重试/令牌被接管，或无结果（领取
     * 未中、编排兜底异常上抛）。终态类（完成/业务拒绝/源不可用）作业已
     * 离开可领集，无需兜底
     */
    private static boolean outcomeNeedsReleasePacing(DownloadJobResult result) {
        if (result == null) {
            return true;
        }
        return result.getType() == DownloadJobResult.Type.RETRYABLE
                || result.getType() == DownloadJobResult.Type.CLAIM_LOST;
    }

    /** 领取分派：停靠态走 acquireLease 同态接管（不抢活租约）；段前态走 tryClaim 移动式领取 */
    private Optional<ClaimReceipt> claim(SyncJob job, SyncJobState state) {
        java.time.Duration lease = retryProperties.getClaimLease();
        switch (state) {
            case DISCOVERED:
                return jobRepository.tryClaim(job.getId(), SyncJobState.DISCOVERED,
                        SyncJobState.OBSERVING, lease);
            case READY:
                return jobRepository.tryClaim(job.getId(), SyncJobState.READY,
                        SyncJobState.TRANSFERRING, lease);
            default:
                return jobRepository.acquireLease(job.getId(), state, lease);
        }
    }

    /** 磁盘高水位（10.5）：达到水位线的医院本轮停止领取新检查 */
    private boolean diskAboveHighWatermark(HospitalProfile profile) {
        try {
            Path root = Paths.get(profile.getFinalRoot());
            if (!Files.exists(root)) {
                return false; // 目录不存在由暂存区创建流程暴露，不算水位问题
            }
            long total = Files.getFileStore(root).getTotalSpace();
            long usable = Files.getFileStore(root).getUsableSpace();
            if (total <= 0) {
                return false;
            }
            int usedPercent = (int) ((total - usable) * 100 / total);
            return usedPercent >= filesystemProperties.getHighWatermarkPercent();
        } catch (IOException e) {
            log.warn("磁盘水位检查失败，按不高于水位处理: {} {}", profile.getHospitalCode(), e.getMessage());
            return false;
        }
    }
}
