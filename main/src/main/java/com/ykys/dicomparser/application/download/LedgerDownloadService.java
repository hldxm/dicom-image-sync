package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.Image360PublishService;
import com.ykys.dicomparser.application.registration.OracleRegistrationTransaction;
import com.ykys.dicomparser.application.support.DispatchEligibilityRegistry;
import com.ykys.dicomparser.application.support.LedgerStatusWriter;
import com.ykys.dicomparser.application.support.ProcessingTraceFactory;
import com.ykys.dicomparser.application.support.RetryBackoffRegistry;
import com.ykys.dicomparser.application.support.StatusMessageFormatter;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.application.support.VanishedArtifactReaper;
import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.InitialFtpException;
import com.ykys.dicomparser.common.RemoteScanException;
import com.ykys.dicomparser.common.TransferVerificationException;
import com.ykys.dicomparser.domain.model.ArtifactState;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.ClaimLostException;
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.DownloadJobResult;
import com.ykys.dicomparser.domain.model.FilePublicationPlan;
import com.ykys.dicomparser.domain.model.FilePublicationResult;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.ParsedStudyMetadata;
import com.ykys.dicomparser.domain.model.ProcessingFailure;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.StudyUidBindResult;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.domain.model.UnparseableKind;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.model.TaskStagingArea;
import com.ykys.dicomparser.domain.policy.BatchStabilityPolicy;
import com.ykys.dicomparser.domain.policy.DeterministicFailurePolicy;
import com.ykys.dicomparser.domain.policy.EmptySourceReadinessPolicy;
import com.ykys.dicomparser.domain.policy.FtpFailurePolicy;
import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.domain.policy.SourceQuiescencePolicy;
import com.ykys.dicomparser.domain.policy.SourceStabilityEscalationPolicy;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.port.StagingFileRepository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * 单检查下载编排（代码设计 6.2 主流程，v6）：领取完成的台账作业（令牌已回填）
 * → 首扫 → 空源确认 → 源删悬行收容（仅 APPENDING，2026-09-23 源删对称批）
 * → 静默门禁（仅 OBSERVING）→ TRANSFERRING 批处理 →
 * Study UID 首绑 → 失败投影（UNPARSEABLE / 失败边界行 + 持久计数退避）→
 * 二扫稳定判据 → 计划 → 预检 → 文件发布 → image360 同事务段末交接
 * （主链 STAGED→PARSED、追加链 APPENDING→REGISTERING）。
 *
 * <p>状态机口径（18.3 冻结）：终态入口有 OBSERVING→EMPTY_SOURCE/FTP_BLOCKED、
 * TRANSFERRING→UNPARSEABLE/QUARANTINED、TRANSFERRING→EMPTY_SOURCE（纯附件
 * 目录无可注册影像，2026-09-28 QUAR 裁决批）、APPENDING→QUARANTINED（追加批确定性
 * 冲突，2026-09-10 审核补边）、APPENDING→EMPTY_SOURCE（追加源被清空，
 * 2026-09-11 灰度审查 P2-1 补边）、REGISTERING→QUARANTINED（注册防御，PR-V6c）
 * ——其余态遇同类证据只保持观察退避，宁可晚判不误判。非终态放弃路径按态释放：
 * TRANSFERRING 回 READY（清令牌），其余原地 releaseLease，下轮调度再领；
 * 在途态（TRANSFERRING/STAGED）遇持续空源（计数达确认阈值）先回落 OBSERVING
 * 交空源确认窗——READY↔TRANSFERRING 循环每轮重置跨度锚，终局判据在循环内
 * 不可达（2026-09-12 复审 P3）。
 * 接管（TRANSFERRING/STAGED/APPENDING）从头重跑，正确性由发布层 SHA-256
 * 复用与 image360 upsert 幂等保证；旧链已写检查走存量接管（2026-09-20
 * xxx5 切换批 + 二期三分岔，判定与台账重建见 StockAdoptionService）：
 * 整检查行集齐备且有 DICOM 行——重建台账直接落 PARSED 交注册链核/补
 * Oracle；无 DICOM 行集（纯附件/其他现网文件）直接 REGISTERED；部分文件
 * 有行（混装）文件级跳过、只余文件进暂存处理（边集 27→29）。
 * 一切台账写入经 LedgerStatusWriter（令牌围栏）；ClaimLostException 统一
 * 按 fencing 停写放弃，不做补偿写。
 */
@Service
public class LedgerDownloadService {

    private static final Logger log = LoggerFactory.getLogger(LedgerDownloadService.class);

    /** 纯附件终局消息常量（段 6.5，历史存量行判别锚）：2026-09-30 全文件口径批
     *  起纯附件目录不再落此终局（改 REGISTERED 停放），本常量只服务发现层对
     *  存量 EMPTY_SOURCE 行的复活判别——SnapshotDiffService 据此区分物理空源
     *  同名回放（复活，E03）与纯附件在场重见（不复活，防终态循环），改动文案
     *  必须同步该判别与存量翻案 SQL 的圈定口径。 */
    public static final String PURE_ATTACHMENT_TERMINAL_MESSAGE =
            "无可注册影像：源端无 DICOM 内容（纯附件目录）";

    /** 纯附件停放指纹（2026-09-30 全文件口径批）：前缀是停放态识别锚——
     *  附件已下载发布到最终路径、注册暂缓（等 360 调阅字段共识）；运维侧
     *  圈定停放面与后续放开注册的翻案 SQL 都按此前缀 LIKE，改动须同步。 */
    public static final String PURE_ATTACHMENT_HELD_MESSAGE = "纯附件目录已下载停放，注册暂缓: ";

    /** 归属冲突停放指纹（2026-10-14 下载零容忍批）：前缀是停放态识别锚——
     *  文件已下载发布到镜像最终路径、注册暂缓待归属证据（医院补推真载体/
     *  注册期 DWD/人工）；运维侧圈定停放面按此前缀 LIKE，改动须同步。 */
    public static final String ATTRIBUTION_HELD_MESSAGE = "归属冲突已下载停放，注册暂缓: ";

    /** 停放收尾（外审 R6 崩溃回补）：全部文件已停放落款且镜像在盘完好——
     *  崩溃/令牌失守落在停放落款之后、交接 CAS 之前的收尾交接消息 */
    public static final String PARKED_RECOVERY_MESSAGE = "崩溃回补已下载停放收尾，注册暂缓: ";
    public static final String PARKED_MIXED_RECOVERY_MESSAGE =
            "崩溃回补停放混合收尾（终局失败不冒充成功），注册暂缓: ";

    private final BatchSnapshotService batchSnapshotService;
    private final FileProcessingService fileProcessingService;
    private final FinalFilePublishService finalFilePublishService;
    private final Image360PublishService image360PublishService;

    private final EmptySourceReadinessPolicy emptySourceReadinessPolicy;
    private final SourceQuiescencePolicy sourceQuiescencePolicy;
    private final BatchStabilityPolicy batchStabilityPolicy;
    private final SourceStabilityEscalationPolicy sourceStabilityEscalationPolicy;
    private final FtpFailurePolicy ftpFailurePolicy;
    private final DeterministicFailurePolicy deterministicFailurePolicy;
    private final RetryBackoffRegistry retryBackoffRegistry;
    private final LedgerStatusWriter ledgerWriter;
    private final StatusMessageFormatter messageFormatter;
    private final ProcessingTraceFactory traceFactory;
    private final StagingFileRepository stagingFileRepository;
    private final SyncEventRepository eventRepository;
    private final SyncJobRepository jobRepository;
    private final SyncArtifactRepository artifactRepository;
    private final SyncSeriesRepository seriesRepository;
    private final StockAdoptionService stockAdoptionService;
    private final VanishedArtifactReaper vanishedArtifactReaper;
    private final DispatchEligibilityRegistry dispatchEligibility;
    private final Clock clock;
    private final SyncMetrics metrics;

    @org.springframework.beans.factory.annotation.Autowired
    private SharedStudyDirectoryService sharedStudyDirectories;

    public LedgerDownloadService(BatchSnapshotService batchSnapshotService,
                                 FileProcessingService fileProcessingService,
                                 FinalFilePublishService finalFilePublishService,
                                 Image360PublishService image360PublishService,
                                 EmptySourceReadinessPolicy emptySourceReadinessPolicy,
                                 SourceQuiescencePolicy sourceQuiescencePolicy,
                                 BatchStabilityPolicy batchStabilityPolicy,
                                 SourceStabilityEscalationPolicy sourceStabilityEscalationPolicy,
                                 FtpFailurePolicy ftpFailurePolicy,
                                 DeterministicFailurePolicy deterministicFailurePolicy,
                                 RetryBackoffRegistry retryBackoffRegistry,
                                 LedgerStatusWriter ledgerWriter,
                                 StatusMessageFormatter messageFormatter,
                                 ProcessingTraceFactory traceFactory,
                                 StagingFileRepository stagingFileRepository,
                                 SyncEventRepository eventRepository,
                                 SyncJobRepository jobRepository,
                                 SyncArtifactRepository artifactRepository,
                                 SyncSeriesRepository seriesRepository,
                                 StockAdoptionService stockAdoptionService,
                                 VanishedArtifactReaper vanishedArtifactReaper,
                                 DispatchEligibilityRegistry dispatchEligibility,
                                 Clock clock,
                                 SyncMetrics metrics) {
        this.batchSnapshotService = batchSnapshotService;
        this.fileProcessingService = fileProcessingService;
        this.finalFilePublishService = finalFilePublishService;
        this.image360PublishService = image360PublishService;
        this.emptySourceReadinessPolicy = emptySourceReadinessPolicy;
        this.sourceQuiescencePolicy = sourceQuiescencePolicy;
        this.batchStabilityPolicy = batchStabilityPolicy;
        this.sourceStabilityEscalationPolicy = sourceStabilityEscalationPolicy;
        this.ftpFailurePolicy = ftpFailurePolicy;
        this.deterministicFailurePolicy = deterministicFailurePolicy;
        this.retryBackoffRegistry = retryBackoffRegistry;
        this.ledgerWriter = ledgerWriter;
        this.messageFormatter = messageFormatter;
        this.traceFactory = traceFactory;
        this.stagingFileRepository = stagingFileRepository;
        this.eventRepository = eventRepository;
        this.jobRepository = jobRepository;
        this.artifactRepository = artifactRepository;
        this.seriesRepository = seriesRepository;
        this.stockAdoptionService = stockAdoptionService;
        this.vanishedArtifactReaper = vanishedArtifactReaper;
        this.dispatchEligibility = dispatchEligibility;
        this.clock = clock;
        this.metrics = metrics;
    }

    private MultiSourceIdentityService multiSourceIdentity;
    private com.ykys.dicomparser.application.support.StudyPublicationGuard studyPublicationGuard;

    @org.springframework.beans.factory.annotation.Autowired
    public void configureMultiSource(MultiSourceIdentityService identity,
            com.ykys.dicomparser.application.support.StudyPublicationGuard guard) {
        this.multiSourceIdentity = identity;
        this.studyPublicationGuard = guard;
    }

    public DownloadJobResult process(SyncJob job, HospitalProfile configuredProfile) {
        HospitalProfile profile = configuredProfile.forSource(job.getSourceId());
        com.ykys.dicomparser.application.support.StudyPublicationGuard.Lease studyLease = null;
        String jobScopedKey = job.getHospitalCode() + "/" + job.getId();
        String traceId = traceFactory.create(jobScopedKey);
        TaskStagingArea area = null;
        boolean areaCleaned = false;
        try {
            log.info("开始处理台账作业: {} 态={} traceId={}", jobScopedKey,
                    job.stateEnum(), traceId);

            // 1. 首扫（before）：异常走 FTP 故障策略；成功即清持久故障计数（相反证据）
            BatchSnapshot before;
            try {
                before = batchSnapshotService.scanForDownload(job, profile);
                // Keep the legacy seam usable for lightweight test doubles and adapters
                // that do not implement the optional ledger-backed entry point.
                if (before == null) {
                    before = batchSnapshotService.scan(job, profile);
                }
            } catch (InitialFtpException | RemoteScanException e) {
                return ftpFailureOutcome(job, profile, e, traceId);
            }
            ledgerWriter.clearCounter(job, JobCounter.FTP_FAILURE);

            // 2. 空源确认：终态入口 OBSERVING/APPENDING（2026-09-11 灰度审查
            //    P2-1 补 APPENDING→EMPTY_SOURCE 边）；其余态保持观察退避。
            //    确认窗（3 次/30min 缺省）本身即界——空源不是失败，不记退避。
            if (before.fileCount() == 0) {
                int observations = ledgerWriter.incrementCounter(job,
                        JobCounter.EMPTY_OBSERVATION);
                EmptySourceReadinessPolicy.Decision decision =
                        emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(
                                job, observations, profile);
                if (decision.isConfirmedNoRegisterableImage()
                        && (job.stateEnum() == SyncJobState.OBSERVING
                        || job.stateEnum() == SyncJobState.APPENDING)) {
                    log.warn("源端空目录确认，终态 EMPTY_SOURCE: {} 入口态={} 连续{}次",
                            jobScopedKey, job.stateEnum(),
                            decision.getConsecutiveCount());
                    ledgerWriter.toTerminal(job, job.stateEnum(),
                            SyncJobState.EMPTY_SOURCE, "无可注册影像：源端目录持续为空");
                    return DownloadJobResult.businessRejected();
                }
                // 在途清空收口（2026-09-12 复审 P3）：READY↔TRANSFERRING 循环
                // 每轮推进 last_state_changed_at，空源跨度锚该列——终局判据在
                // 循环内永不可达；STAGED 原地循环卡在终局门禁外同理无界。
                // 计数达标即回落 OBSERVING：转移重置跨度锚，此后原地释放不再
                // 推进，既有确认窗（次数+跨度）正常走完终局。
                if (decision.isEnoughCount()
                        && (job.stateEnum() == SyncJobState.TRANSFERRING
                        || job.stateEnum() == SyncJobState.STAGED)) {
                    log.warn("在途作业源端持续为空，回落观察确认: {} 入口态={} 连续{}次",
                            jobScopedKey, job.stateEnum(),
                            decision.getConsecutiveCount());
                    ledgerWriter.transition(job, job.stateEnum(),
                            SyncJobState.OBSERVING, "源端为空，回落观察确认", true);
                    return DownloadJobResult.retryable();
                }
                ledgerWriter.keepAndExplain(job, "源端目录为空，等待影像上传(第"
                        + decision.getConsecutiveCount() + "次观察)");
                releaseForRetry(job, null);
                return DownloadJobResult.retryableWithBackoff(
                        decision.getObservedSpan() == null ? null
                                : decision.getObservedSpan());
            }
            ledgerWriter.clearCounter(job, JobCounter.EMPTY_OBSERVATION);
            emptySourceReadinessPolicy.onNonEmpty(jobScopedKey);

            // 2.5 源删悬行收容（2026-09-23 源删对称批）：医院侧删文件与补传
            //     对称处理——悬行（PENDING 且未进 image360）连续确认轮源端快照
            //     均无即除名（SOURCE_VANISHED），其余文件照常走完，检查能落
            //     终态。只在 APPENDING 入口做：悬行显形态——主链在途源删经
            //     注册完成点扫尾最终汇入 APPENDING，此处覆盖全路径；防抖计数
            //     与证据口径见 VanishedArtifactReaper。
            if (job.stateEnum() == SyncJobState.APPENDING) {
                vanishedArtifactReaper.reap(job, profile, before);
            }

            // 3. 静默硬门禁（只 OBSERVING 段做；接管态上轮已放行，二扫稳定兜底）
            if (job.stateEnum() == SyncJobState.OBSERVING) {
                SourceQuiescencePolicy.QuiescenceDecision quiescence =
                        sourceQuiescencePolicy.evaluate(jobScopedKey, before, profile,
                                profile.isTrustedModifiedTime(), clock.instant(),
                                job.getStableSince());
                if (quiescence == null) {
                    quiescence = sourceQuiescencePolicy.evaluate(jobScopedKey, before, profile,
                            profile.isTrustedModifiedTime(), clock.instant());
                }
                if (!quiescence.isReleased()) {
                    log.info("源端静默未放行（保持观察）: {} {}", jobScopedKey,
                            quiescence.getReason());
                    metrics.increment("sync_source_quiescence_waiting_total",
                            "hospital=" + profile.getHospitalCode());
                    ledgerWriter.keepAndExplain(job, "源端静默观察中，暂不下载");
                    releaseForRetry(job, SyncJobState.OBSERVING);
                    // 到期登记（2026-09-28 下载调度改造）：未到期不再占领取窗，
                    // 到期后由派发层重新领取走本门禁重评——观察/判稳判据零变化；
                    // 仅静默持有登记，空源/FTP 确认类仍按原节奏轮询保观察密度
                    dispatchEligibility.defer(jobScopedKey, quiescence.getEligibleAt());
                    return DownloadJobResult.retryable();
                }
                // 放行：连续段内转移（同持有者保令牌）
                ledgerWriter.transition(job, SyncJobState.OBSERVING, SyncJobState.READY,
                        null, false);
            }
            if (job.stateEnum() == SyncJobState.READY) {
                ledgerWriter.transition(job, SyncJobState.READY, SyncJobState.TRANSFERRING,
                        null, false);
            }

            // 3.5 存量接管（2026-09-20 xxx5 切换批 + 二期三分岔，设计 v3.20）：
            //    切换日实证旧链已写检查的重写成品跨链字节不一致、归属行口径
            //    不同——重下重写必撞内容冲突（DataConflict 计数终局 QUARANTINED，
            //    xxx5 首日 25 例实证）。批处理前查 image360（前缀 + 本批
            //    ftp_code 双作用域）按文件分岔：整检查行集齐备且有 DICOM 行
            //    ——介质门禁 + 本地解析重建台账后直接落 PARSED，交既有注册链
            //    按行集核/补 Oracle（ensure 幂等只增不改）；无 DICOM 证据行
            //    （纯附件/其他现网文件）注册链无可注册对象，直接 REGISTERED
            //    （v3.19 口径）；部分文件有行（混装）——有行子集免重下
            //    （文件级跳过），仅余文件进暂存处理。判定细则（完成判据按
            //    文件类别、ftp_code 作用域、失败边界行不算证据）见
            //    StockAdoptionService。
            // 身份机器活跃的院不走旧链存量接管：路径归属由身份/预留机制专管
            // （含退役最后一个附加来源后仍已建立身份的院，2026-10-08 外审 R3）
            StockAdoptionService.AdoptionOutcome adoption = multiSourceIdentity != null
                    && multiSourceIdentity.lineageActive(profile)
                    ? StockAdoptionService.AdoptionOutcome.passThrough()
                    : stockAdoptionService.tryAdopt(job, profile, before, traceId);
            if (adoption.isWholeAdopted()) {
                retryBackoffRegistry.recordSuccess(jobScopedKey);
                sourceQuiescencePolicy.onTerminal(jobScopedKey);
                return DownloadJobResult.completed();
            }
            if (adoption.isQuarantined()) {
                // 批内多 Study 证据终局（复审 F1，接管侧的段 4.5 等效门禁，
                // 终局与事件已在 StockAdoptionService 写毕）：不记成功、
                // 不清源端静默窗——终局态由调度自然出队
                return DownloadJobResult.businessRejected();
            }
            // 混装接管后的处理视图：旧链已有行文件不进暂存处理；二扫稳定
            // 判据与段 8 发布仍用原始 before/after（过滤视图进 compare 会伪造
            // "文件被删"的不稳定信号——与 skipFailedArtifacts 同理）
            BatchSnapshot processingView = adoption.getProcessingSnapshot() != null
                    ? adoption.getProcessingSnapshot() : before;

            // 4. 暂存批处理（任务私有工作区；失败工作区留给 TTL 清理器）；
            //    追加轮先剥掉已 FAILED 工件（坏文件重下是纯 FTP 浪费）
            Path hospitalLocalRoot = Paths.get(profile.getFinalRoot());
            area = stagingFileRepository.createTaskArea(hospitalLocalRoot,
                    jobScopedKey, traceId);
            // 过滤视图提为具名变量（外审 R6-1）：混装接管余文件已全终局 FAILED
            // 时该视图为空——staged 空批的分岔判据要用它区分「忽略清单过滤」
            // 与「接管空批交接」，不能只在 processAll 入参里一闪而过
            BatchSnapshot workView = skipFailedArtifacts(job, profile, processingView);
            List<StagedFileResult> staged = fileProcessingService.processAll(
                    job, area, workView, profile, traceId);

            // 4.5 批内 Study 一致性（6.8-6）：首轮门禁无台账值可比对（全放行），
            // 首绑只取第一个文件的 UID——混装目录不拦会把 B 检查的影像发布并
            // 注册到 A 名下。成功行 distinct Study 数 >1 即归属冲突终局；
            // 附件（无 dicom）与失败行不参与证据集（追加批违例走段 6 投影）。
            java.util.Set<String> batchStudies = new java.util.HashSet<>();
            // 混装接管已验证成功的 Study 并入批内证据集（外审 F4-2）：接管
            // 子集被剔出 staged，余文件全坏时 batchStudies 为空进不了部分
            // 发布分支——已重建落库的 Series 行随终局死掉永不注册。并入后
            // 单 Study 照走部分发布（接管行已在 image360，空发布子集只做
            // 失败投影与交接）；本段混装判定同样以合并视图为准
            if (adoption.getProcessingSnapshot() != null
                    && adoption.getAdoptedStudyUid() != null) {
                batchStudies.add(adoption.getAdoptedStudyUid());
            }
            for (StagedFileResult file : staged) {
                if (file.getFailure() == null && file.getDicom() != null
                        && file.getDicom().getStudyInstanceUid() != null
                        && !file.getDicom().getStudyInstanceUid().trim().isEmpty()) {
                    batchStudies.add(file.getDicom().getStudyInstanceUid().trim());
                }
            }
            boolean acceptedStudyDrift = batchStudies.size() > 1
                    && com.ykys.dicomparser.domain.policy.DirectoryStudyDriftPolicy.tolerates(profile, job, staged);
            if (acceptedStudyDrift) {
                if (job.getStudyInstanceUid() == null || job.getStudyInstanceUid().trim().isEmpty()) {
                    // 先按令牌保存整批核验过的身份，再首绑 UID；中途重试仍能核验漂移文件。
                    com.ykys.dicomparser.domain.model.ParsedStudyMetadata identity = staged.stream()
                            .filter(file -> file.getFailure() == null && file.getDicom() != null)
                            .map(StagedFileResult::getStudyTags).findFirst().get();
                    if (!jobRepository.updateStudyMetadata(job.getId(), job.getClaimToken(), identity))
                        throw new ClaimLostException(StateTransitionResult.CLAIM_LOST,
                                "首次混装目录身份写入令牌失守");
                    job.setPatientId(identity.getPatientId());
                    job.setStudyDate(identity.getStudyDate());
                    job.setAccessionNumber(identity.getAccessionNumber());
                }
                eventRepository.record(job.getId(), job.getHospitalCode(),
                        com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STUDY_UID_DRIFT_ACCEPTED,
                        "phase=batch studyCount=" + batchStudies.size());
            }
            if (batchStudies.size() > 1 && !acceptedStudyDrift) {
                log.error("批内多 Study 混装，终态 QUARANTINED: {} study数={} traceId={}",
                        jobScopedKey, batchStudies.size(), traceId);
                ledgerWriter.toTerminal(job, job.stateEnum(),
                        SyncJobState.QUARANTINED,
                        "目录归属冲突：批内含 " + batchStudies.size()
                                + " 个 Study，转人工裁决");
                eventRepository.record(job.getId(), job.getHospitalCode(),
                        com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED,
                        "quarantined: multi-study directory (" + batchStudies.size() + ")");
                return DownloadJobResult.businessRejected();
            }

            // 5. Study UID 首绑：解析成功行的文件内 UID 回填；冲突 = 目录归属证据
            // 身份机器活跃的院由 prepare（bindOwner）走身份链绑 Study（含退役
            // 最后一个附加来源后仍已建立身份的院，2026-10-08 外审 R3）
            DownloadJobResult bindOutcome = multiSourceIdentity != null
                    && multiSourceIdentity.lineageActive(profile) ? null
                    : bindStudyUidIfPresent(job, staged, profile);
            if (bindOutcome != null) {
                return bindOutcome;
            }

            // 6. 失败投影：终态类仅 TRANSFERRING 入口；其余失败边界行 + 持久计数退避。
            // 混合批例外（2026-09-10 审核批 1 缺陷 1）：单 Study 且失败全为解析类
            // （文件内容确定性问题，重试永无成功）时不再整批短路——好文件继续走
            // 二扫稳定与发布，失败子集在稳定确认后投影（段 7.5），对齐旧链逐文件
            // 语义与 C07 合格子集注册先例。归属冲突失败自 2026-09-20 xxx5 切换
            // 提速批起并入解析类（确定性归属后仅剩零候选/端点码不一致/门禁残余，
            // 均为重试不可解，留整批回退=永久退避）。传输类失败不适用：重试可自愈，
            // 放行半批等于放弃自愈窗口。批内多 Study 已在段 4.5 终局，不进本判定。
            boolean hasFailure = staged.stream().anyMatch(s -> s.getFailure() != null);
            boolean partialPublishEligible = hasFailure
                    && (batchStudies.size() == 1 || acceptedStudyDrift)
                    && staged.stream().allMatch(s -> s.getFailure() == null
                            || isParseClassFailure(s.getFailure()));
            if (hasFailure && !partialPublishEligible) {
                UnparseableKind kind =
                        deterministicFailurePolicy.classifyConfirmed(staged);
                if (kind != null && job.stateEnum() == SyncJobState.TRANSFERRING) {
                    log.warn("确定性解析非法确认，终态 UNPARSEABLE: {} {}",
                            jobScopedKey, kind);
                    ledgerWriter.toTerminal(job, SyncJobState.TRANSFERRING,
                            SyncJobState.UNPARSEABLE, kind.message());
                    return DownloadJobResult.businessRejected();
                }
                if (kind != null) {
                    // 确定性解析非法重试永无成功，终局交人工裁决，不再只
                    // log.error 人工关注（2026-09-10 审核补 APPENDING→
                    // QUARANTINED 边）。按实际入口态 CAS（期望态写死
                    // APPENDING 会把 STAGED 复处理入口打成 ClaimLost
                    // 无界循环）；追加入口保留「追加批」消息与事件变体
                    boolean appending = job.stateEnum() == SyncJobState.APPENDING;
                    log.error("{}确定性解析非法，终态 QUARANTINED: {} {} {}",
                            appending ? "追加批" : "", jobScopedKey, kind, traceId);
                    ledgerWriter.toTerminal(job, job.stateEnum(),
                            SyncJobState.QUARANTINED,
                            (appending ? "追加批" : "") + "确定性解析非法："
                                    + kind.message());
                    eventRepository.record(job.getId(), job.getHospitalCode(),
                            com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED,
                            appending ? "quarantined: appending deterministic-invalid ("
                                    + kind + ")"
                                    : "quarantined: deterministic-invalid ("
                                    + kind + ")");
                    return DownloadJobResult.businessRejected();
                }
                if ((job.stateEnum() == SyncJobState.TRANSFERRING
                        || job.stateEnum() == SyncJobState.APPENDING)
                        && isDicomAttributionConflictHoldShaped(staged)) {
                    log.warn("全批归属冲突，下载停放（注册暂缓）: {} 文件{}个 {}",
                            jobScopedKey, staged.size(), traceId);
                    DownloadJobResult held = attributionHoldOutcome(job, profile, staged,
                            area, before, jobScopedKey, traceId);
                    areaCleaned = held.getType() == DownloadJobResult.Type.COMPLETED;
                    return held;
                }
                recordFailureBoundary(profile, staged, traceId);
                int failures = ledgerWriter.incrementCounter(job, JobCounter.PARSE_FAILURE);
                Instant now = clock.instant();
                Instant nextAllowed = retryBackoffRegistry.recordFailure(jobScopedKey, now);
                // 6.5 纯附件目录确认窗（2026-09-28 QUAR 裁决批立窗，2026-09-30
                // 全文件口径批改停放）：非空目录但快照内非忽略文件全部为附件类、
                // 归属全冲突（零 DICOM→零候选，播种守卫已拦）——与空目录同属
                // "无可注册影像"，复用空源确认窗（计数沿用本段 parse_failure_count，
                // 段 2 的空目录计数每轮被非空快照清零不可用）。确认达成后不再终局
                // 丢弃：文件发布到最终路径、REGISTERED 停放（注册暂缓等 360 调阅
                // 字段共识，2026-09-30 同步口径定案——所有文件都要抽，彩超/超声
                // 类检查本身就是无 DICOM 只有附件的合法形态）。确认窗保留上传
                // 未完的观察语义：窗内医院补传 DICOM 照常走正常注册。
                // 判据收紧：任一 DICOM 分类文件在场（哪怕解析失败，可能真损坏）、
                // 传输失败混入（可自愈）或台账已绑 Study（接管降级批播种有归属，
                // 能正常发布）都不适用——保持原退避+人工口径，宁可晚判不误判。
                // 判定优先于连续失败终局：确认次数（缺省 3）先于 QUAR 阈值（5）
                // 达成；跨度长期不足时计数涨到 5 仍走原确定性失败终局兜底。
                if (job.stateEnum() == SyncJobState.TRANSFERRING
                        && isPureAttachmentAttributionConflicts(staged, job)) {
                    EmptySourceReadinessPolicy.Decision noDicom =
                            emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(
                                    job, failures, profile);
                    if (noDicom.isConfirmedNoRegisterableImage()) {
                        log.warn("纯附件目录确认达成，下载停放（注册暂缓）: {} 附件{}个 连续{}次 {}",
                                jobScopedKey, staged.size(), failures, traceId);
                        DownloadJobResult held = attachmentHoldOutcome(job, profile, staged,
                                area, before, jobScopedKey, traceId);
                        areaCleaned = held.getType() == DownloadJobResult.Type.COMPLETED;
                        return held;
                    }
                    if (!deterministicFailurePolicy.shouldQuarantine(failures)
                            || !noDicom.isPastWaitWindow()) {
                        ledgerWriter.keepAndExplain(job,
                                "纯附件目录无可注册影像，观察确认中(第"
                                        + noDicom.getConsecutiveCount() + "次) " + traceId);
                        releaseForRetry(job, SyncJobState.TRANSFERRING);
                        return DownloadJobResult.retryableWithBackoff(
                                Duration.between(now, nextAllowed));
                    }
                    // 等待窗已过而确认仍未达成（次数/跨度长期不足）：不再释放，
                    // 落到下方原终局兜底（人工出口有界）——正常节奏下确认次数
                    // （缺省 3）先于阈值（5）达成，这里只收口退避被拉长、跨度长期
                    // 凑不满的形态（2026-09-29 外审 FOUR-5：原无条件提前 return
                    // 使兜底成死码）
                }
                // 停放检查的附件追加载荷（2026-09-30 全文件口径批）：REGISTERED
                // 停放后医院补图（非 DICOM）——追加轮全目录重规划里纯附件批零
                // 候选同形态。目录已停放过（纯附件定性成立），无需再走确认窗，
                // 二扫稳定门禁后直接停放发布；已停放文件重规划走 REUSE_IDENTICAL
                // 幂等（最终路径不依赖归属，6.6 冻结契约）。APPENDING→REGISTERED
                // 沿存量接管原边。医院补传 DICOM 时不进本分支（DICOM 解析建候选，
                // 附件随之正常归属注册，停放自愈为完整注册）。
                if (job.stateEnum() == SyncJobState.APPENDING
                        && isPureAttachmentAttributionConflicts(staged, job)) {
                    log.warn("停放检查的纯附件追加载荷，下载停放（注册暂缓）: {} 附件{}个 {}",
                            jobScopedKey, staged.size(), traceId);
                    DownloadJobResult held = attachmentHoldOutcome(job, profile, staged,
                            area, before, jobScopedKey, traceId);
                    areaCleaned = held.getType() == DownloadJobResult.Type.COMPLETED;
                    return held;
                }
                if (deterministicFailurePolicy.shouldQuarantine(failures)
                        && job.stateEnum() == SyncJobState.TRANSFERRING) {
                    // 连续确定性失败终局（PR-V6c，测试集 D 族）：内容级失败重试
                    // 永无成功，只退避会 TRANSFERRING↔READY 无限振荡——交人工裁决。
                    // 追加批的确定性分类（kind 非空）已在上方终局；未分类失败的
                    // 计数终局对 APPENDING 入口沿用告警退避（保守：宁退避不误判）。
                    log.error("确定性失败连续{}次，终态 QUARANTINED: {} {}",
                            failures, jobScopedKey, traceId);
                    ledgerWriter.toTerminal(job, SyncJobState.TRANSFERRING,
                            SyncJobState.QUARANTINED,
                            "确定性失败连续" + failures + "次，转人工裁决");
                    return DownloadJobResult.businessRejected();
                }
                if (deterministicFailurePolicy.shouldAlert(failures)) {
                    log.error("确定性下载失败持续告警（仍保持可重试）: {} 第{}次 {}",
                            jobScopedKey, failures, traceId);
                }
                ledgerWriter.keepAndExplain(job,
                        messageFormatter.downloadFailure(staged, traceId));
                releaseForRetry(job, SyncJobState.TRANSFERRING);
                return DownloadJobResult.retryableWithBackoff(
                        Duration.between(now, nextAllowed));
            }
            boolean adoptedEmptyHandover = false;
            int adoptedFailedRemaining = 0;
            if (staged.isEmpty()) {
                if (adoption.getProcessingSnapshot() != null
                        && adoption.getAdoptedStudyUid() != null
                        && countNonDirectoryFiles(workView) == 0) {
                    // 混装接管余文件全终局 FAILED 的空批交接（外审 R6-1）：上轮
                    // 段 7.5 已投影失败、段末交接 CAS 丢租约（或 CAS 前崩溃）后，
                    // 重试轮接管剔好件 + skipFailedArtifacts 剔坏件，处理视图必空。
                    // 若按「忽略清单过滤」退避回环，交接 CAS 永不再试，已重建落库
                    // 的接管血缘永不进注册链。改走空发布子集受保护交接（F4-2 空批
                    // 先例）：身份复核随 tryAdopt 每轮重跑、源稳定段 7 二扫、令牌
                    // 围栏段 8 CAS。空批判据只数文件条目——filterToTodo 原样保留
                    // 目录条目，深树形态带子目录不得误判为「还有活干」
                    adoptedEmptyHandover = true;
                    adoptedFailedRemaining = countNonDirectoryFiles(processingView);
                    log.warn("存量接管余文件已全部终局失败，空批交接注册链: {} failed={} {}",
                            jobScopedKey, adoptedFailedRemaining, traceId);
                    // 消息先于段 8 交接 CAS 落（B03-0026 令牌守卫同因）；失败投影
                    // 上轮已终局（工件 FAILED / 失败边界行均幂等），本轮零重复写入
                    ledgerWriter.keepAndExplain(job,
                            "存量接管余文件已终局失败，空批交接注册链 " + traceId);
                } else if (allPresentFilesParkedIntact(job, profile, processingView)) {
                    // 停放收尾（外审 R6 崩溃回补）：处理视图非目录文件全部
                    // 「已停放落款且镜像在盘完好」——崩溃/令牌失守落在停放
                    // 落款之后、交接 CAS 之前的形态（markParked→clearCounter→
                    // transition 尾段任一点断电）。skipFailedArtifacts 已按
                    // 落款全部剔出工作视图＝空批，若按「忽略清单过滤」退避
                    // 回环，交接 CAS 永不再试、作业永卡 RETRYABLE。字节已在
                    // 镜像在盘（R5 回查通过），按停放交接同款语义直接收尾。
                    DownloadJobResult recovered = parkedRecoveryOutcome(job, profile,
                            processingView, area, jobScopedKey, traceId);
                    areaCleaned = recovered.getType() == DownloadJobResult.Type.COMPLETED;
                    return recovered;
                } else {
                    // 停放混合收尾（复审 F6）：已停放落款且镜像在盘完好 与
                    // 终局 FAILED 并存——skipFailedArtifacts 两类都剔出工作
                    // 视图＝空批，allPresentFilesParkedIntact 因 FAILED 行
                    // 非停放判 false，落「忽略清单过滤」退避则交接 CAS 永不
                    // 再试、每轮空烧 FTP。停放字节已在镜像在盘、终局失败重试
                    // 永无成功（与「部分成功＋明确失败」同语义），按停放交接
                    // 收口；FAILED 行保持 FAILED 在失败明细可见（不为收口冒充
                    // 成功），任一文件待处理/未知即不收口（不误吞待下文件）。
                    int[] mixedCoverage = parkedOrFailedCoverage(job, profile, processingView);
                    if (mixedCoverage != null) {
                        DownloadJobResult recovered = parkedMixedRecoveryOutcome(job, profile,
                                processingView, area, jobScopedKey, traceId,
                                mixedCoverage[0], mixedCoverage[1]);
                        areaCleaned = recovered.getType() == DownloadJobResult.Type.COMPLETED;
                        return recovered;
                    }
                    // 首扫有文件但全部命中忽略清单：不静默过发布，人工核实配置
                    // （配置问题大概率持续，退避封顶防 cron 原频热循环烧 FTP 流量）
                    log.warn("快照文件全部被忽略清单过滤，人工关注: {} {}", jobScopedKey, traceId);
                    ledgerWriter.keepAndExplain(job, "全部文件被忽略清单过滤，人工关注");
                    Instant ignoredNow = clock.instant();
                    Instant ignoredNext = retryBackoffRegistry.recordFailure(
                            jobScopedKey, ignoredNow);
                    releaseForRetry(job, SyncJobState.TRANSFERRING);
                    return DownloadJobResult.retryableWithBackoff(
                            Duration.between(ignoredNow, ignoredNext));
                }
            }

            // 部分发布的发布集（混合批=干净子集；正常批沿用整批）；
            // heldParkCount=归属冲突停放行数（2026-10-14 下载零容忍批，
            // 已独立发布到镜像路径、注册暂缓，进消息与事件计数）
            List<StagedFileResult> publishableSubset = staged;
            int heldParkCount = 0;

            // 7. 二扫 + 批次稳定判据：不稳定按升级策略退避（回 READY 重下，幂等）
            BatchSnapshot after;
            try {
                after = batchSnapshotService.scan(job, profile);
            } catch (InitialFtpException | RemoteScanException e) {
                return ftpFailureOutcome(job, profile, e, traceId);
            }
            BatchStabilityPolicy.StabilityDecision stability =
                    batchStabilityPolicy.compare(before, after,
                            profile.isTrustedModifiedTime());
            if (!stability.isObservedWindowStable()) {
                metrics.increment("sync_snapshot_changed_total",
                        "hospital=" + profile.getHospitalCode());
                SourceStabilityEscalationPolicy.Decision escalation =
                        sourceStabilityEscalationPolicy.onChanged(jobScopedKey, profile);
                retryBackoffRegistry.recordFailure(jobScopedKey, clock.instant());
                if (quarantineSustainedSourceChurn(job, jobScopedKey, escalation, traceId)) {
                    return DownloadJobResult.businessRejected();
                }
                String message = escalation.isRequiresManualAttention()
                        ? "源端持续变化，需核查 " + traceId
                        : "源端仍在变化，延后处理";
                ledgerWriter.keepAndExplain(job, message);
                releaseForRetry(job, SyncJobState.TRANSFERRING);
                return DownloadJobResult.retryableWithBackoff(escalation.getBackoff());
            }
            sourceStabilityEscalationPolicy.onStable(jobScopedKey);

            // 7.5 部分发布的失败投影：二扫稳定后坏文件已无翻身可能（上传完成、
            // 内容确定坏），此刻终局——失败边界行（image360）+ 工件 FAILED +
            // 台账消息。消息必须先于段 8 落：段末交接 CAS 清令牌（库+内存）后
            // 再写台账必撞令牌守卫（B03-0026 同因）。若本轮发布失败回 READY 重来，
            // 失败行与工件终局均幂等（findScoped 空才插 / state='PENDING' 才改）。
            if (partialPublishEligible) {
                // 归属冲突停放改写（2026-10-14 下载零容忍批）：混合批里的归属
                // 冲突失败行不再投影丢字节——改写为停放行先发布（镜像路径、
                // 注册暂缓待归属证据），真损坏/传输失败照旧投影。停放发布撞
                // 最终路径内容冲突时整组停放放弃、还原原失败口径（内容冲突=
                // 人工面，不越权覆写也不拖垮干净子集的发布）。
                FileProcessingService.AttributionHoldRewrite holdRewrite =
                        fileProcessingService.rewriteAttributionConflictsToHold(
                                job, profile, staged, traceId);
                if (!holdRewrite.getHeld().isEmpty()) {
                    try {
                        FilePublicationPlan holdPlan = finalFilePublishService.plan(
                                new StudyJobKey(job.getHospitalCode(),
                                        job.getRemoteStudyRoot(), job.getId()),
                                profile, holdRewrite.getHeld());
                        finalFilePublishService.publish(holdPlan);
                        // 停放落款（见 markParkedArtifacts）：发布成功即落，
                        // 撞内容冲突（catch 分支）则整组放弃、不落款
                        markParkedArtifacts(job, profile, holdRewrite.getHeld(),
                                jobScopedKey);
                        staged = holdRewrite.getRemaining();
                        heldParkCount = holdRewrite.getHeld().size();
                    } catch (DataConflictException e) {
                        log.warn("归属冲突停放发布撞内容冲突，本轮保持原失败口径: {} {} {}",
                                jobScopedKey, traceId, e.getMessage());
                    }
                }
                List<StagedFileResult> publishable = new ArrayList<StagedFileResult>();
                for (StagedFileResult file : staged) {
                    if (file.getFailure() == null) {
                        publishable.add(file);
                    }
                }
                if (heldParkCount > 0 && publishable.isEmpty()
                        && staged.stream().allMatch(file -> file.getFailure() != null
                                && file.getFailure().getKind() == ProcessingFailure.Kind.ATTRIBUTION_CONFLICT)) {
                    // 部分停放（干净子集为零、停放集非空、余集仍是归属冲突
                    // 形态＝改写路径推导失败等可重试防御形态）：余文件字节未
                    // 落镜像，不得投影 FAILED 终局，也不得空子集过 image360
                    // 交接把整作业收满。作业原地保持可领取，余文件下轮重走
                    // 改写停放自愈；已停放子集按落款＋认领证据跳过不重传。
                    // 余集混有真损坏/传输失败时仍走下方投影：确定性坏文件
                    // 当轮终局，不为可重试少数派拖整轮。
                    return partialHoldHandover(job, profile, after, area, jobScopedKey,
                            traceId, heldParkCount, staged.size());
                }
                int failedCount = staged.size() - publishable.size();
                recordFailureBoundary(profile, staged, traceId);
                markFailedArtifacts(job, profile, staged, jobScopedKey);
                ledgerWriter.keepAndExplain(job, messageFormatter.partialPublish(
                        failedCount, publishable.size(), heldParkCount, traceId));
                log.warn("混合批部分发布: {} 失败{}个已投影，停放{}个待归属，干净子集{}个继续发布 traceId={}",
                        jobScopedKey, failedCount, heldParkCount, publishable.size(), traceId);
                publishableSubset = publishable;
            }

            // 身份准备与检查租约：多源在配或已建立身份（退役最后一个附加来源后
            // 发布保护不撤，2026-10-08 外审 R3）；服务未注入=手工构造测试形态
            if (multiSourceIdentity != null && multiSourceIdentity.lineageActive(profile)) {
                if (studyPublicationGuard == null)
                    throw new IllegalStateException("Multi-source services are not configured");
                String study = batchStudies.isEmpty() ? job.getStudyInstanceUid() : batchStudies.iterator().next();
                studyLease = studyPublicationGuard.tryAcquire(job.getHospitalCode(), study);
                if (studyLease == null) {
                    ledgerWriter.keepAndExplain(job, "同一检查的其他来源正在发布或注册，稍后重试");
                    dispatchEligibility.defer(jobScopedKey, clock.instant().plusSeconds(10));
                    releaseForRetry(job, null);
                    return DownloadJobResult.retryable();
                }
                publishableSubset = multiSourceIdentity.prepare(job, profile, publishableSubset);
            }

            // 8. 计划 → 预检 → 文件发布 → 段内 STAGED → image360 同事务段末交接
            StudyJobKey key = new StudyJobKey(job.getHospitalCode(),
                    job.getRemoteStudyRoot(), job.getId());
            FilePublicationPlan plan = finalFilePublishService.plan(key, profile, publishableSubset);
            image360PublishService.preflightStableBatch(job, profile, after, plan);
            FilePublicationResult publication = finalFilePublishService.publish(plan);
            if (job.stateEnum() == SyncJobState.TRANSFERRING) {
                ledgerWriter.transition(job, SyncJobState.TRANSFERRING,
                        SyncJobState.STAGED, null, false);
            }
            image360PublishService.publishStableBatch(job, profile, after, plan, publication);

            stagingFileRepository.cleanupOwnedArea(area);
            areaCleaned = true;
            // 成功轮清零（PR-V6e）已移入 publishStableBatch 事务内（交接 CAS 前）：
            // 此处段末交接已清令牌（库+内存），再写计数必撞令牌守卫——原实现在
            // 这里清零，每作业成功轮抛一次 ContractViolation（测试集 B03-0026）。
            retryBackoffRegistry.recordSuccess(jobScopedKey);
            sourceQuiescencePolicy.onTerminal(jobScopedKey);
            if (partialPublishEligible || adoptedEmptyHandover) {
                // 事件只追加不走令牌围栏（同段 4.5 先例），段末交接清令牌后可写；
                // detail 带两侧计数，人工按事件清单核对失败文件（runbook §7）；
                // 空批交接的失败件不在 staged（上轮已投影），计数取处理视图余文件
                int failedEventCount = adoptedEmptyHandover
                        ? adoptedFailedRemaining
                        : staged.size() - publishableSubset.size();
                eventRepository.record(job.getId(), job.getHospitalCode(),
                        com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_PARTIAL_PUBLISH,
                        "failed=" + failedEventCount
                                + " published=" + publication.getFiles().size()
                                + " held=" + heldParkCount);
            }
            log.info("台账作业处理成功: {} 文件数={} 态={} traceId={}", jobScopedKey,
                    publication.getFiles().size(), job.stateEnum(), traceId);
            return DownloadJobResult.completed();
        } catch (ClaimLostException e) {
            // fencing：令牌被接管，立即停写放弃本轮；暂存留 TTL 清理器
            log.warn("令牌被接管，放弃本轮: {} {}", jobScopedKey, e.getMessage());
            return DownloadJobResult.claimLost();
        } catch (InitialFtpException | RemoteScanException e) {
            // 下载中连接级失败：同首扫口径
            return ftpFailureOutcome(job, profile, e, traceId);
        } catch (TransferVerificationException e) {
            log.warn("传输复核失败（退避重试）: {} {} {}", jobScopedKey, traceId, e.getMessage());
            retryBackoffRegistry.recordFailure(jobScopedKey, clock.instant());
            ledgerWriter.keepAndExplain(job, messageFormatter.unexpectedDownloadFailure(traceId));
            releaseForRetry(job, SyncJobState.TRANSFERRING);
            return DownloadJobResult.retryable();
        } catch (DataConflictException e) {
            // 计划/预检/发布集合校验冲突：不修复不删除，人工关注（6.9）。
            // 冲突是持久事实（final 已存在不同内容，暂存/目标双 SHA 实锤），
            // 重试永无成功——与非终态类失败同计入连续确定性失败计数，达阈值
            // 转 QUARANTINED（PR-V6c，测试集 D01/D02），否则 TRANSFERRING↔READY
            // 无限振荡。追加批（APPENDING 入口）即刻终局（2026-09-11 灰度审查
            // P1 兜底，与 bindStudyUidIfPresent 的追加冲突终局同款）：APPENDING
            // 每轮重试都是整目录重下，烧 FTP 流量不如直接交人工裁决。
            log.warn("数据冲突（人工关注）: {} {} {}", jobScopedKey, traceId, e.getMessage());
            int failures = ledgerWriter.incrementCounter(job, JobCounter.PARSE_FAILURE);
            retryBackoffRegistry.recordFailure(jobScopedKey, clock.instant());
            if (deterministicFailurePolicy.shouldQuarantine(failures)
                    && (job.stateEnum() == SyncJobState.TRANSFERRING
                            || job.stateEnum() == SyncJobState.STAGED)) {
                log.error("数据冲突连续{}次，终态 QUARANTINED: {} {} {}",
                        failures, jobScopedKey, traceId, e.getMessage());
                ledgerWriter.toTerminal(job, job.stateEnum(),
                        SyncJobState.QUARANTINED,
                        "数据冲突连续" + failures + "次，转人工裁决: "
                                + boundedConflictDetail(e.getMessage()));
                return DownloadJobResult.businessRejected();
            }
            if (job.stateEnum() == SyncJobState.APPENDING) {
                log.error("追加批数据冲突，终态 QUARANTINED: {} {} {}",
                        jobScopedKey, traceId, e.getMessage());
                ledgerWriter.toTerminal(job, SyncJobState.APPENDING,
                        SyncJobState.QUARANTINED,
                        "追加批数据冲突，转人工裁决: " + boundedConflictDetail(e.getMessage()));
                eventRepository.record(job.getId(), job.getHospitalCode(),
                        com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED,
                        "quarantined: appending data-conflict");
                return DownloadJobResult.businessRejected();
            }
            ledgerWriter.keepAndExplain(job, "数据冲突，人工关注 " + traceId);
            releaseForRetry(job, SyncJobState.TRANSFERRING);
            return DownloadJobResult.retryable();
        } catch (RuntimeException e) {
            // 兜底：写简短消息后原样上抛，由分发层记录（6.2）。
            // 未分类异常同样进退避：确定性意外（D15-0002 形态漂移逃逸即此通道，
            // 实测租约到期即重领、5 分钟级热循环刷 935 行栈）在无退避下杀伤
            // 过大；退避不改变"人工介入"语义——瞬态抖动下轮成功照常清零。
            log.error("台账作业处理异常: {} {} {}", jobScopedKey, traceId, e.getMessage(), e);
            retryBackoffRegistry.recordFailure(jobScopedKey, clock.instant());
            ledgerWriter.keepAndExplain(job, messageFormatter.unexpectedDownloadFailure(traceId));
            throw e;
        } finally {
            if (studyLease != null) studyLease.close();
            if (area != null && !areaCleaned) {
                log.debug("失败工作区保留待 TTL 清理: {}", area.getAreaPath());
            }
        }
    }

    /** 数据冲突终局消息直写 sync_job.message VARCHAR(512)：冲突源消息可含
     * 完整 SQL/双 SHA（千字级），超长 UPDATE 报错反令终局 CAS 每轮炸成新的
     * 永卡循环（20260927 外审核验）——终局写入前统一截断保险 */
    private static String boundedConflictDetail(String detail) {
        if (detail == null || detail.length() <= 480) {
            return detail;
        }
        return detail.substring(0, 477) + "...";
    }

    /**
     * 非终态放弃路径的租约释放：TRANSFERRING 回 READY（清令牌，下轮直接重下）；
     * 其他态原地释放（状态不变，下轮重新领取）。消息已由 keepAndExplain 落过，
     * 这里不携带新消息。expected 为 null 时按 job 当前态释放。
     */
    private void releaseForRetry(SyncJob job, SyncJobState expected) {
        SyncJobState current = expected != null ? expected : job.stateEnum();
        if (current == SyncJobState.TRANSFERRING
                && job.stateEnum() == SyncJobState.TRANSFERRING) {
            ledgerWriter.transition(job, SyncJobState.TRANSFERRING, SyncJobState.READY,
                    null, true);
            return;
        }
        // 原地释放：观察未放行 / 追加批退避等（状态保持）
        jobRepository.releaseLease(job.getId(), job.stateEnum(), job.getClaimToken());
        job.setClaimToken(null);
    }

    /** FTP 连接级失败：分类 → 持久计数递增 → 端点持续故障确认才 FTP_BLOCKED（仅 OBSERVING 入口） */
    /**
     * 源端持续变化达终局门（2026-10-19 xxx1 领取窗饿死批）：TRANSFERRING 入口
     * 终态 QUARANTINED 转人工裁决——只升级告警+退避封顶会让作业 READY↔
     * TRANSFERRING 无限振荡，xxx1 801 行 9-08 老池打转 41 天并堵死深取窗
     * （185 万 DISCOVERED 零下载）。APPENDING 追加入口沿用告警退避（与确定性
     * 失败终局同保守边界）；医院恢复稳定后 SQL 复位可重开（同源删 5 连击语义）。
     */
    private boolean quarantineSustainedSourceChurn(SyncJob job, String jobScopedKey,
            SourceStabilityEscalationPolicy.Decision escalation, String traceId) {
        if (!escalation.isTerminalQuarantine()
                || job.stateEnum() != SyncJobState.TRANSFERRING) {
            return false;
        }
        log.warn("源端持续变化达终局门，转人工裁决: {} 连续跨度={} {}",
                jobScopedKey, escalation.getSustainedSpan(), traceId);
        ledgerWriter.toTerminal(job, SyncJobState.TRANSFERRING,
                SyncJobState.QUARANTINED,
                "源端持续变化连续超限（跨度" + escalation.getSustainedSpan()
                        + "），终局转人工裁决");
        return true;
    }

    private DownloadJobResult ftpFailureOutcome(SyncJob job, HospitalProfile profile,
                                                Exception failure, String traceId) {
        emptySourceReadinessPolicy.onQueryFailure(
                job.getHospitalCode() + "/" + job.getId());
        String endpointId = endpointIdOf(profile);
        FtpFailurePolicy.Kind kind = ftpFailurePolicy.classify(rootCause(failure));
        int persistentCount = ledgerWriter.incrementCounter(job, JobCounter.FTP_FAILURE);
        FtpFailurePolicy.Decision decision =
                ftpFailurePolicy.onFailure(endpointId, kind, persistentCount, profile);
        if (decision.isConfirmedOutage() && job.stateEnum() == SyncJobState.OBSERVING) {
            log.warn("FTP 持续故障确认，终态 FTP_BLOCKED: {} 端点={} 连续{}次 跨度{}",
                    job.getHospitalCode() + "/" + job.getId(), endpointId,
                    decision.getConsecutiveCount(), decision.getObservedSpan());
            ledgerWriter.toTerminal(job, SyncJobState.OBSERVING,
                    SyncJobState.FTP_BLOCKED, "FTP持续故障(连续"
                    + decision.getConsecutiveCount() + "次)");
            return DownloadJobResult.sourceUnavailable();
        }
        log.warn("FTP 故障未达确认条件（保持可重试）: {} 端点={} 分类={} 连续{}次: {}",
                job.getHospitalCode() + "/" + job.getId(), endpointId, kind,
                decision.getConsecutiveCount(), failure.getMessage());
        ledgerWriter.keepAndExplain(job, "FTP连接异常，等待重试");
        if (job.stateEnum() == SyncJobState.OBSERVING) {
            // 观察态保持原节奏轮询：FTP_BLOCKED 确认（6 次/2h 缺省）靠轮询
            // 密度累计跨度，终态本身就是该循环的界；退避会拉长确认跨度
            releaseForRetry(job, null);
            return DownloadJobResult.retryable();
        }
        // 非 OBSERVING 入口（TRANSFERRING/APPENDING 二扫、READY 接管等）无
        // FTP_BLOCKED 终态出口——不退避=每调度轮重领热循环（2026-09-11 灰度
        // 审查 P2-1/P1-3c 族；目录被删 550 与权限拒绝在适配层同消息不可分，
        // 精确语义挂账，先以退避封顶探活 30s→24h 防整树 LIST 每轮重跑）
        Instant ftpNow = clock.instant();
        Instant nextAllowed = retryBackoffRegistry.recordFailure(
                job.getHospitalCode() + "/" + job.getId(), ftpNow);
        releaseForRetry(job, null);
        return DownloadJobResult.retryableWithBackoff(
                Duration.between(ftpNow, nextAllowed));
    }

    /** 失败边界行（6.9 独立短事务）：传输类与解析类分开落 image360 */
    private void recordFailureBoundary(HospitalProfile profile,
                                       List<StagedFileResult> staged, String traceId) {
        for (StagedFileResult file : staged) {
            if (file.getFailure() == null) {
                continue;
            }
            if (file.getFailure().getKind() == ProcessingFailure.Kind.TRANSFER_FAILED) {
                image360PublishService.recordTransportFailure(file, profile);
            } else {
                image360PublishService.recordParseFailure(file, profile);
            }
        }
    }

    /**
     * 解析类失败=文件内容确定性问题（解析失败/确定性非法/UID 门禁违例/
     * 归属冲突），重试永无成功——混合批部分发布的适用条件。归属冲突自
     * 2026-09-20 xxx5 切换提速批起并入：确定性归属落地后仅剩零候选/
     * 端点码不一致/门禁残余三类，均为重试不可解的事实冲突，留在整批
     * 回退=永久退避循环。传输失败（重试可自愈）不算；kind 缺失按非解析
     * 类防御处理（未知失败不放行半批，走整批退避）。
     */
    private static boolean isParseClassFailure(ProcessingFailure failure) {
        ProcessingFailure.Kind kind = failure.getKind();
        if (kind == null) {
            return false;
        }
        return kind != ProcessingFailure.Kind.TRANSFER_FAILED;
    }

    /**
     * 纯附件目录无可注册影像判定（段 6.5 输入，2026-09-28 QUAR 裁决批）：
     * 批内全部文件为附件类（无 DICOM 可解析文件——分类是名字+策略的纯函数，
     * 跨轮稳定）、全部失败且失败全为归属冲突（零 DICOM→归属索引零候选）、
     * 台账未绑 Study UID（从未有 DICOM 首绑素材；已绑批=接管降级，播种有
     * 归属能正常发布）。成功行在场（有可注册内容）、传输失败混入（可自愈）
     * 或任一 DICOM 分类文件在场（可能真损坏）都返回 false——那些形态保持
     * 原确定性失败退避口径，不提前终局。
     */
    private static boolean isPureAttachmentAttributionConflicts(List<StagedFileResult> staged,
                                                                SyncJob job) {
        if (staged.isEmpty()) {
            return false;
        }
        if (job.getStudyInstanceUid() != null
                && !job.getStudyInstanceUid().trim().isEmpty()) {
            return false;
        }
        for (StagedFileResult file : staged) {
            if (file.getCategory().isDicomParseable()) {
                return false;
            }
            if (file.getFailure() == null
                    || file.getFailure().getKind() != ProcessingFailure.Kind.ATTRIBUTION_CONFLICT) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDicomAttributionConflictHoldShaped(List<StagedFileResult> staged) {
        if (staged.isEmpty()) {
            return false;
        }
        boolean anyDicom = false;
        for (StagedFileResult file : staged) {
            if (file.getCategory().isDicomParseable()) {
                anyDicom = true;
            }
            if (file.getFailure() == null
                    || file.getFailure().getKind() != ProcessingFailure.Kind.ATTRIBUTION_CONFLICT
                    || file.getCategory() == FileCategory.IGNORED
                    || file.getReadyPath() == null) {
                return false;
            }
        }
        return anyDicom;
    }

    /**
     * 纯附件停放发布（2026-09-30 全文件口径批；段 6.5 确认达成与 APPENDING
     * 纯附件追加载荷共用）：二扫稳定门禁（段 7 同款，上传中不得发布）→
     * 停放视图（清归属失败、补最终路径）→ 计划与文件发布（段 8 同款）→
     * 源删工件终局 → 清确认计数 → TRANSFERRING/APPENDING→REGISTERED 停放
     * （注册暂缓，沿存量接管"无 DICOM 证据行直接 REGISTERED"原边）→
     * 清理暂存区。跳过 image360 预检与发布事务——附件 series 无 DICOM 锚、
     * 注册字段待与 360 调阅系统共识后按停放指纹放开；医院补传 DICOM 时
     * 发现层照常走追加通道、正常归属注册，停放自愈为完整注册。
     */
    private DownloadJobResult attachmentHoldOutcome(SyncJob job, HospitalProfile profile,
                                                    List<StagedFileResult> staged,
                                                    TaskStagingArea area,
                                                    BatchSnapshot before, String jobScopedKey,
                                                    String traceId) {
        BatchSnapshot after;
        try {
            after = batchSnapshotService.scan(job, profile);
        } catch (InitialFtpException | RemoteScanException e) {
            return ftpFailureOutcome(job, profile, e, traceId);
        }
        BatchStabilityPolicy.StabilityDecision stability =
                batchStabilityPolicy.compare(before, after,
                        profile.isTrustedModifiedTime());
        if (!stability.isObservedWindowStable()) {
            metrics.increment("sync_snapshot_changed_total",
                    "hospital=" + profile.getHospitalCode());
            SourceStabilityEscalationPolicy.Decision escalation =
                    sourceStabilityEscalationPolicy.onChanged(jobScopedKey, profile);
            retryBackoffRegistry.recordFailure(jobScopedKey, clock.instant());
            if (quarantineSustainedSourceChurn(job, jobScopedKey, escalation, traceId)) {
                return DownloadJobResult.businessRejected();
            }
            String message = escalation.isRequiresManualAttention()
                    ? "纯附件目录源端持续变化，需核查 " + traceId
                    : "纯附件目录源端仍在变化，延后处理";
            ledgerWriter.keepAndExplain(job, message);
            releaseForRetry(job, null);
            return DownloadJobResult.retryableWithBackoff(escalation.getBackoff());
        }
        sourceStabilityEscalationPolicy.onStable(jobScopedKey);

        List<StagedFileResult> held = fileProcessingService.toAttachmentHoldView(
                job, profile, staged, traceId);
        if (held.isEmpty()) {
            // 防御：视图构造放弃（DICOM 混入/成品缺失）——退回原退避口径
            log.warn("纯附件停放视图为空，退回退避口径: {} {}", jobScopedKey, traceId);
            ledgerWriter.keepAndExplain(job,
                    "纯附件停放视图构造放弃，按原口径重试 " + traceId);
            releaseForRetry(job, null);
            return DownloadJobResult.retryable();
        }
        StudyJobKey key = new StudyJobKey(job.getHospitalCode(),
                job.getRemoteStudyRoot(), job.getId());
        FilePublicationPlan plan = finalFilePublishService.plan(key, profile, held);
        FilePublicationResult publication = finalFilePublishService.publish(plan);

        // 停放时源删工件终局（见 markVanishedAtPark）：必须在停放交接前落
        markVanishedAtPark(job, profile, after, jobScopedKey);

        // 停放落款（见 markParkedArtifacts）：必须在停放交接 CAS 前落
        markParkedArtifacts(job, profile, held, jobScopedKey);

        // 清确认计数（令牌围栏内、停放交接 CAS 前——B03-0026 同因）
        ledgerWriter.clearCounter(job, JobCounter.PARSE_FAILURE);
        SyncJobState entryState = job.stateEnum();
        ledgerWriter.transition(job, entryState, SyncJobState.REGISTERED,
                PURE_ATTACHMENT_HELD_MESSAGE + "附件" + held.size() + "个", true);
        eventRepository.record(job.getId(), job.getHospitalCode(),
                com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED,
                (entryState == SyncJobState.APPENDING ? "appending-" : "")
                        + "attachment-held: pure-attachment parked (files="
                        + publication.getFiles().size() + ")");
        stagingFileRepository.cleanupOwnedArea(area);
        retryBackoffRegistry.recordSuccess(jobScopedKey);
        sourceQuiescencePolicy.onTerminal(jobScopedKey);
        log.info("纯附件目录下载停放: {} 文件数={} 态={} traceId={}", jobScopedKey,
                publication.getFiles().size(), job.stateEnum(), traceId);
        return DownloadJobResult.completed();
    }

    private DownloadJobResult attributionHoldOutcome(SyncJob job, HospitalProfile profile,
                                                     List<StagedFileResult> staged,
                                                     TaskStagingArea area,
                                                     BatchSnapshot before, String jobScopedKey,
                                                     String traceId) {
        BatchSnapshot after;
        try {
            after = batchSnapshotService.scan(job, profile);
        } catch (InitialFtpException | RemoteScanException e) {
            return ftpFailureOutcome(job, profile, e, traceId);
        }
        BatchStabilityPolicy.StabilityDecision stability =
                batchStabilityPolicy.compare(before, after,
                        profile.isTrustedModifiedTime());
        if (!stability.isObservedWindowStable()) {
            metrics.increment("sync_snapshot_changed_total",
                    "hospital=" + profile.getHospitalCode());
            SourceStabilityEscalationPolicy.Decision escalation =
                    sourceStabilityEscalationPolicy.onChanged(jobScopedKey, profile);
            retryBackoffRegistry.recordFailure(jobScopedKey, clock.instant());
            if (quarantineSustainedSourceChurn(job, jobScopedKey, escalation, traceId)) {
                return DownloadJobResult.businessRejected();
            }
            String message = escalation.isRequiresManualAttention()
                    ? "归属冲突目录源端持续变化，需核查 " + traceId
                    : "归属冲突目录源端仍在变化，延后处理";
            ledgerWriter.keepAndExplain(job, message);
            releaseForRetry(job, null);
            return DownloadJobResult.retryableWithBackoff(escalation.getBackoff());
        }
        sourceStabilityEscalationPolicy.onStable(jobScopedKey);

        FileProcessingService.AttributionHoldRewrite rewrite =
                fileProcessingService.rewriteAttributionConflictsToHold(
                        job, profile, staged, traceId);
        if (rewrite.getHeld().isEmpty()) {
            // 防御：改写放弃（路径推导失败等）——退回原退避口径
            log.warn("归属冲突停放改写为空，退回退避口径: {} {}", jobScopedKey, traceId);
            ledgerWriter.keepAndExplain(job,
                    "归属冲突停放改写放弃，按原口径重试 " + traceId);
            releaseForRetry(job, null);
            return DownloadJobResult.retryable();
        }
        StudyJobKey key = new StudyJobKey(job.getHospitalCode(),
                job.getRemoteStudyRoot(), job.getId());
        FilePublicationPlan plan = finalFilePublishService.plan(key, profile,
                rewrite.getHeld());
        FilePublicationResult publication = finalFilePublishService.publish(plan);

        // 停放时源删工件终局（同纯附件停放）：必须在停放交接前落
        markVanishedAtPark(job, profile, after, jobScopedKey);

        // 停放落款（见 markParkedArtifacts）：必须在停放交接 CAS 前落
        markParkedArtifacts(job, profile, rewrite.getHeld(), jobScopedKey);

        if (!rewrite.getRemaining().isEmpty()) {
            // 部分停放：改写只收了子集（路径推导失败等防御形态），余文件
            // 字节未落镜像（重试可再走改写停放）——不得整作业收满、也不
            // 投影 FAILED；作业原地保持可领取，余文件下轮重走改写停放自愈
            return partialHoldHandover(job, profile, after, area, jobScopedKey,
                    traceId, rewrite.getHeld().size(), rewrite.getRemaining().size());
        }

        // 清失败计数（令牌围栏内、停放交接 CAS 前——B03-0026 同因）
        ledgerWriter.clearCounter(job, JobCounter.PARSE_FAILURE);
        SyncJobState entryState = job.stateEnum();
        ledgerWriter.transition(job, entryState, SyncJobState.REGISTERED,
                ATTRIBUTION_HELD_MESSAGE + "文件" + publication.getFiles().size() + "个", true);
        eventRepository.record(job.getId(), job.getHospitalCode(),
                com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED,
                (entryState == SyncJobState.APPENDING ? "appending-" : "")
                        + "attribution-held: attribution-conflict parked (files="
                        + publication.getFiles().size() + ")");
        stagingFileRepository.cleanupOwnedArea(area);
        retryBackoffRegistry.recordSuccess(jobScopedKey);
        sourceQuiescencePolicy.onTerminal(jobScopedKey);
        log.info("归属冲突目录下载停放: {} 文件数={} 态={} traceId={}", jobScopedKey,
                publication.getFiles().size(), job.stateEnum(), traceId);
        return DownloadJobResult.completed();
    }

    /**
     * 部分停放收尾：归属冲突改写只收了子集时的余文件处置。已停放子集落款
     * ＋认领在案；余文件字节未落镜像（路径推导失败等可重试防御形态，重试
     * 可再走改写停放），不得投影 FAILED、也不得空子集过 image360 交接把整
     * 作业收满。作业不得转 REGISTERED——下载领取集不含该态、注册链也不领
     * 取它（只领 PARSED/REGISTERING），余文件将悬死无任何调度入口（改写
     * 子集的道路自己堵死自己）。处置＝原地保持可领取态释放租约：TRANSFERRING
     * 回 READY、APPENDING 原地，余文件下轮由下载调度重走（已停放子集由
     * skipFailedArtifacts 按落款＋认领证据跳过，不重复传输），收敛到全批
     * 停放整批交接。计一次失败退避：路径推导失败形态确定性偏强，防 cron
     * 原频热循环重下余文件烧 FTP 流量；暂存区不清理，与未保存文件重试
     * 方案一致（TTL 清理器兜底）。
     */
    private DownloadJobResult partialHoldHandover(SyncJob job, HospitalProfile profile,
                                                  BatchSnapshot after, TaskStagingArea area,
                                                  String jobScopedKey, String traceId,
                                                  int heldParkCount, int remainingCount) {
        log.warn("混合批部分停放: {} 停放{}个 余{}个保持可领取下轮重走 {}",
                jobScopedKey, heldParkCount, remainingCount, traceId);
        // 停放时源删工件终局（同停放交接，幂等）
        markVanishedAtPark(job, profile, after, jobScopedKey);
        // 清失败计数（令牌围栏内、释放租约前——B03-0026 同因）
        ledgerWriter.clearCounter(job, JobCounter.PARSE_FAILURE);
        ledgerWriter.keepAndExplain(job, ATTRIBUTION_HELD_MESSAGE + "文件" + heldParkCount
                + "个，余" + remainingCount + "个下轮重走");
        SyncJobState entryState = job.stateEnum();
        eventRepository.record(job.getId(), job.getHospitalCode(),
                com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_PARTIAL_PUBLISH,
                (entryState == SyncJobState.APPENDING ? "appending-" : "")
                        + "attribution-held: partial park (held=" + heldParkCount
                        + ", remaining=" + remainingCount + ", requeued-in-place)");
        // 原地释放：TRANSFERRING→READY / APPENDING 原地——仍在下载领取集
        releaseForRetry(job, null);
        Instant now = clock.instant();
        Instant next = retryBackoffRegistry.recordFailure(jobScopedKey, now);
        return DownloadJobResult.retryableWithBackoff(Duration.between(now, next));
    }

    /**
     * 停放收尾（外审 R6 崩溃回补，2026-10-16 审核批）：全部文件已停放落款
     * 且镜像在盘完好（allPresentFilesParkedIntact 判据）——崩溃/令牌失守
     * 落在停放落款之后、交接 CAS 之前的形态。字节已在镜像在盘，无需再扫
     * 再传：源删终局（幂等）→清计数→REGISTERED 停放交接→事件→清理暂存区，
     * 与归属停放同款尾段，只是载荷早已发布。
     */
    private DownloadJobResult parkedRecoveryOutcome(SyncJob job, HospitalProfile profile,
                                                    BatchSnapshot snapshot, TaskStagingArea area,
                                                    String jobScopedKey, String traceId) {
        int parkedCount = countNonDirectoryFiles(snapshot);
        log.warn("崩溃回补停放收尾: {} 已停放在盘文件{}个 {}",
                jobScopedKey, parkedCount, traceId);
        // 停放时源删工件终局（同停放交接，幂等）：必须在交接 CAS 前落
        markVanishedAtPark(job, profile, snapshot, jobScopedKey);
        ledgerWriter.clearCounter(job, JobCounter.PARSE_FAILURE);
        SyncJobState entryState = job.stateEnum();
        ledgerWriter.transition(job, entryState, SyncJobState.REGISTERED,
                PARKED_RECOVERY_MESSAGE + "文件" + parkedCount + "个 " + traceId, true);
        eventRepository.record(job.getId(), job.getHospitalCode(),
                com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED,
                (entryState == SyncJobState.APPENDING ? "appending-" : "")
                        + "parked-recovery: crash-after-park handover (files=" + parkedCount + ")");
        stagingFileRepository.cleanupOwnedArea(area);
        retryBackoffRegistry.recordSuccess(jobScopedKey);
        sourceQuiescencePolicy.onTerminal(jobScopedKey);
        return DownloadJobResult.completed();
    }

    /**
     * 停放混合收尾（复审 F6，2026-10-17 批C）：已停放落款且镜像在盘完好与
     * 终局 FAILED 并存的崩溃回补形态（parkedOrFailedCoverage 判据）——停放
     * 子集按停放交接同款语义收尾，终局失败子集保持 FAILED（失败明细可见，
     * 不为收口冒充成功），与「部分成功＋明确失败」的既有业务语义一致。
     * 尾段与 parkedRecoveryOutcome 同构：源删终局（幂等）→清计数→REGISTERED
     * 停放交接→事件→清理暂存区。
     */
    private DownloadJobResult parkedMixedRecoveryOutcome(SyncJob job, HospitalProfile profile,
                                                         BatchSnapshot snapshot, TaskStagingArea area,
                                                         String jobScopedKey, String traceId,
                                                         int parkedCount, int failedCount) {
        log.warn("崩溃回补停放混合收尾: {} 已停放在盘文件{}个 终局失败文件{}个 {}",
                jobScopedKey, parkedCount, failedCount, traceId);
        markVanishedAtPark(job, profile, snapshot, jobScopedKey);
        ledgerWriter.clearCounter(job, JobCounter.PARSE_FAILURE);
        SyncJobState entryState = job.stateEnum();
        ledgerWriter.transition(job, entryState, SyncJobState.REGISTERED,
                PARKED_MIXED_RECOVERY_MESSAGE + "停放" + parkedCount
                        + "个 终局失败" + failedCount + "个 " + traceId, true);
        eventRepository.record(job.getId(), job.getHospitalCode(),
                com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED,
                (entryState == SyncJobState.APPENDING ? "appending-" : "")
                        + "parked-mixed-recovery: crash-after-park handover (parked="
                        + parkedCount + ", failed=" + failedCount + ")");
        stagingFileRepository.cleanupOwnedArea(area);
        retryBackoffRegistry.recordSuccess(jobScopedKey);
        sourceQuiescencePolicy.onTerminal(jobScopedKey);
        return DownloadJobResult.completed();
    }

    /**
     * 停放收尾判据（外审 R6）：处理视图非目录文件全部映射到停放落款行
     * （PENDING 且 final_path 非空）且镜像在盘完好（存在+长度与快照一致）。
     * 任一文件非停放（PENDING 无落款/无台账行）即不成立——保持既有
     * 「忽略清单过滤」退避口径，不误收尾；镜像失真的行已被 skipFailedArtifacts
     * 摘除落款重回工作视图（processAll 必非空批），此处再校验只是防御。
     */
    private boolean allPresentFilesParkedIntact(SyncJob job, HospitalProfile profile,
                                                BatchSnapshot processingView) {
        int fileCount = countNonDirectoryFiles(processingView);
        if (fileCount == 0) {
            return false; // 真空目录走既有空源/空批分岔，不进停放收尾
        }
        List<SyncArtifact> artifacts = artifactRepository.findByJobIds(
                Collections.singletonList(job.getId())).get(job.getId());
        if (artifacts == null || artifacts.isEmpty()) {
            return false;
        }
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        String endpointRoot = StudyDirectoryPolicy.prependDiscoveryRoot(
                discovery == null ? null : discovery.getDiscoveryRoot(),
                job.getRemoteStudyRoot());
        String prefix = endpointRoot.endsWith("/") ? endpointRoot : endpointRoot + "/";
        Map<String, SyncArtifact> parkedByFullPath = new HashMap<String, SyncArtifact>();
        for (SyncArtifact artifact : artifacts) {
            if (artifact.getRemotePath() != null
                    && artifact.stateEnum() == ArtifactState.PENDING
                    && artifact.getFinalPath() != null) {
                parkedByFullPath.put(prefix + artifact.getRemotePath(), artifact);
            }
        }
        if (parkedByFullPath.isEmpty()) {
            return false;
        }
        Map<String, com.ykys.dicomparser.domain.model.ParkedPathClaim> claimsByFinalPath =
                artifactRepository.findParkedClaimsByJob(job.getId());
        if (claimsByFinalPath == null) {
            claimsByFinalPath = java.util.Collections.emptyMap();
        }
        for (RemoteFileSnapshot file : processingView.getFiles().values()) {
            if (file.isDirectory()) {
                continue;
            }
            SyncArtifact parked = parkedByFullPath.get(
                    file.getKey().getRemoteRelativePath());
            if (parked == null
                    || !parkedMirrorIntact(job.getId(), parked,
                            claimsByFinalPath.get(parked.getFinalPath()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 停放混合收尾判据（复审 F6）：逐文件覆盖分类，不以「全部文件属于同一
     * 子状态」整批定性——每个在场非目录文件须「已停放落款且镜像在盘完好」
     * 或「终局 FAILED（坏文件，重试永无成功）」。源删名回归行（FAILED/
     * SOURCE_VANISHED 且快照在场）不算覆盖：skipFailedArtifacts 已复位其
     * PENDING 重走下载，收口即漏下载。任一文件待处理（PENDING 无落款）、
     * 无台账行（未知）或源删名回归即返回 null，保持既有「忽略清单过滤」
     * 退避口径，不误收口。纯 FAILED 批（零停放行）也不是本形态——无停放
     * 交接可补，不进停放收尾。成立时返回 {停放数, 终局失败数}。
     */
    private int[] parkedOrFailedCoverage(SyncJob job, HospitalProfile profile,
                                         BatchSnapshot processingView) {
        if (countNonDirectoryFiles(processingView) == 0) {
            return null; // 真空目录走既有空源/空批分岔，不进停放收尾
        }
        List<SyncArtifact> artifacts = artifactRepository.findByJobIds(
                Collections.singletonList(job.getId())).get(job.getId());
        if (artifacts == null || artifacts.isEmpty()) {
            return null;
        }
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        String endpointRoot = StudyDirectoryPolicy.prependDiscoveryRoot(
                discovery == null ? null : discovery.getDiscoveryRoot(),
                job.getRemoteStudyRoot());
        String prefix = endpointRoot.endsWith("/") ? endpointRoot : endpointRoot + "/";
        Map<String, SyncArtifact> parkedByFullPath = new HashMap<String, SyncArtifact>();
        Map<String, SyncArtifact> artifactsByFullPath = new HashMap<String, SyncArtifact>();
        for (SyncArtifact artifact : artifacts) {
            if (artifact.getRemotePath() == null) {
                continue;
            }
            String fullPath = prefix + artifact.getRemotePath();
            artifactsByFullPath.put(fullPath, artifact);
            if (artifact.stateEnum() == ArtifactState.PENDING
                    && artifact.getFinalPath() != null) {
                parkedByFullPath.put(fullPath, artifact);
            }
        }
        if (parkedByFullPath.isEmpty()) {
            return null; // 零停放行：纯 FAILED 批无停放交接可补，不走本收尾
        }
        Map<String, com.ykys.dicomparser.domain.model.ParkedPathClaim> claimsByFinalPath =
                artifactRepository.findParkedClaimsByJob(job.getId());
        if (claimsByFinalPath == null) {
            claimsByFinalPath = java.util.Collections.emptyMap();
        }
        int parkedCount = 0;
        int failedCount = 0;
        for (RemoteFileSnapshot file : processingView.getFiles().values()) {
            if (file.isDirectory()) {
                continue;
            }
            String fullPath = file.getKey().getRemoteRelativePath();
            SyncArtifact parked = parkedByFullPath.get(fullPath);
            if (parked != null
                    && parkedMirrorIntact(job.getId(), parked,
                            claimsByFinalPath.get(parked.getFinalPath()))) {
                parkedCount++;
                continue;
            }
            SyncArtifact artifact = artifactsByFullPath.get(fullPath);
            if (artifact != null
                    && artifact.stateEnum() == ArtifactState.FAILED
                    && !VanishedArtifactReaper.ERROR_CLASS.equals(artifact.getErrorClass())) {
                failedCount++;
                continue;
            }
            return null; // 待处理/未知/源删名回归——不误收口
        }
        if (parkedCount == 0) {
            return null; // 在场文件全终局失败且零停放：非停放收尾形态
        }
        return new int[]{parkedCount, failedCount};
    }

    /**
     * 停放时源删工件终局（2026-09-30 全文件口径批）：停放即离开领取集，
     * 快照不在场的 PENDING 工件没有任何后续轮可再判定——按源删对称批口径
     * 标 FAILED/SOURCE_VANISHED（文件回来时发现层按该落款走复位追加载荷，
     * 与 skipFailedArtifacts 轮内复位同源）。只动 PENDING：已 FAILED 不重写；
     * 在场工件保持 PENDING（正常完成链的工件状态本就不推进，除 FAILED 外）。
     */
    private void markVanishedAtPark(SyncJob job, HospitalProfile profile,
                                    BatchSnapshot snapshot, String jobScopedKey) {
        List<SyncArtifact> artifacts = artifactRepository.findByJobIds(
                Collections.singletonList(job.getId())).get(job.getId());
        if (artifacts == null || artifacts.isEmpty()) {
            return;
        }
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        String endpointRoot = StudyDirectoryPolicy.prependDiscoveryRoot(
                discovery == null ? null : discovery.getDiscoveryRoot(),
                job.getRemoteStudyRoot());
        String prefix = endpointRoot.endsWith("/") ? endpointRoot : endpointRoot + "/";
        Set<String> presentPaths = new HashSet<String>();
        for (RemoteFileSnapshot file : snapshot.getFiles().values()) {
            if (!file.isDirectory()) {
                presentPaths.add(file.getKey().getRemoteRelativePath());
            }
        }
        List<String> vanished = new ArrayList<String>();
        for (SyncArtifact artifact : artifacts) {
            if (artifact.stateEnum() != ArtifactState.PENDING
                    || artifact.getRemotePath() == null) {
                continue;
            }
            if (!presentPaths.contains(prefix + artifact.getRemotePath())) {
                vanished.add(artifact.getRemotePath());
            }
        }
        if (!vanished.isEmpty()) {
            artifactRepository.markFailed(job.getId(), vanished,
                    VanishedArtifactReaper.ERROR_CLASS);
            log.info("停放时源删工件终局: {} 个数={}", jobScopedKey, vanished.size());
        }
    }

    private BatchSnapshot skipFailedArtifacts(SyncJob job, HospitalProfile profile,
                                              BatchSnapshot before) {
        List<SyncArtifact> artifacts = artifactRepository.findByJobIds(
                Collections.singletonList(job.getId())).get(job.getId());
        if (artifacts == null || artifacts.isEmpty()) {
            return before;
        }
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        String endpointRoot = StudyDirectoryPolicy.prependDiscoveryRoot(
                discovery == null ? null : discovery.getDiscoveryRoot(),
                job.getRemoteStudyRoot());
        String prefix = endpointRoot.endsWith("/") ? endpointRoot : endpointRoot + "/";
        Map<String, Long> presentSizes = new HashMap<String, Long>();
        for (RemoteFileSnapshot file : before.getFiles().values()) {
            if (!file.isDirectory()) {
                presentSizes.put(file.getKey().getRemoteRelativePath(), file.getSize());
            }
        }
        Set<String> failedFullPaths = new HashSet<String>();
        Set<String> parkedFullPaths = new HashSet<String>();
        List<String> vanishedReappeared = new ArrayList<String>();
        List<String> markerLostPaths = new ArrayList<String>();
        List<String> markerLostFinalPaths = new ArrayList<String>();
        boolean hasParkedRows = false;
        for (SyncArtifact artifact : artifacts) {
            if (artifact.getRemotePath() == null) {
                continue;
            }
            if (artifact.stateEnum() == ArtifactState.PENDING
                    && artifact.getFinalPath() != null) {
                hasParkedRows = true;
                break;
            }
        }
        // 停放认领证据（v6h）：成品字节数在认领行上——源快照字节数与归一化
        // 成品常态不等长，先前拿源比对成品，完好落款被摘＝每轮重下空烧＋
        // 防删认领一并误撤销
        Map<String, com.ykys.dicomparser.domain.model.ParkedPathClaim> claimsByFinalPath =
                hasParkedRows ? artifactRepository.findParkedClaimsByJob(job.getId())
                        : java.util.Collections.<String, com.ykys.dicomparser.domain.model.ParkedPathClaim>emptyMap();
        if (claimsByFinalPath == null) {
            claimsByFinalPath = java.util.Collections.emptyMap();
        }
        for (SyncArtifact artifact : artifacts) {
            if (artifact.getRemotePath() == null) {
                continue;
            }
            if (artifact.stateEnum() == ArtifactState.PENDING
                    && artifact.getFinalPath() != null) {
                String fullPath = prefix + artifact.getRemotePath();
                if (presentSizes.containsKey(fullPath)
                        && !parkedMirrorIntact(job.getId(), artifact,
                                claimsByFinalPath.get(artifact.getFinalPath()))) {
                    // 停放落款失真（外审 R5 停放证据回查）：镜像文件缺失/成品
                    // 长度与认领证据不符（R7 删除链事后形态、盘侧截断等）——
                    // 落款不再可信，摘除后文件重回下载视图本轮重下补齐（下载
                    // 零容忍）；复位失败只告警，本轮照停（下轮重试复位），不
                    // 连累干净子集的处理视图。快照不在场的停放行不动（源删
                    // 处置另走 markVanishedAtPark 口径）
                    markerLostPaths.add(artifact.getRemotePath());
                    markerLostFinalPaths.add(artifact.getFinalPath());
                    continue;
                }
                parkedFullPaths.add(fullPath);
                continue;
            }
            if (artifact.stateEnum() != ArtifactState.FAILED) {
                continue;
            }
            String fullPath = prefix + artifact.getRemotePath();
            // 源删除名工件同名回归（2026-09-23 源删对称批）：文件重现在源端
            // 即复位 PENDING 重走下载——除名不是单行道；复位失败只告警，
            // 本轮照剥（该文件下轮重试复位），不连累干净子集的处理视图
            if (VanishedArtifactReaper.ERROR_CLASS.equals(artifact.getErrorClass())
                    && presentSizes.containsKey(fullPath)) {
                vanishedReappeared.add(artifact.getRemotePath());
                continue;
            }
            failedFullPaths.add(fullPath);
        }
        if (!vanishedReappeared.isEmpty()) {
            try {
                artifactRepository.resetSourceVanished(job.getId(), vanishedReappeared);
                log.info("源删除名工件同名回归，复位重走下载: job={} 个数={}",
                        job.getId(), vanishedReappeared.size());
            } catch (Exception e) {
                log.error("源删除名复位失败（本轮照剥，下轮重试）: job={} 个数={}",
                        job.getId(), vanishedReappeared.size(), e);
                for (String remotePath : vanishedReappeared) {
                    failedFullPaths.add(prefix + remotePath);
                }
            }
        }
        if (!markerLostPaths.isEmpty()) {
            try {
                artifactRepository.clearParkedMarker(job.getId(), markerLostPaths);
                log.warn("停放镜像缺失/长度不符，摘除落款重回下载补齐: job={} 个数={}",
                        job.getId(), markerLostPaths.size());
                eventRepository.record(job.getId(), job.getHospitalCode(),
                        com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_PARKED_MIRROR_MISSING,
                        "cleared=" + markerLostPaths.size());
                // 摘牌配套清认领（v6h）：失真落款的防删认领一并撤销，残骸
                // 吸收恢复无主判定；清理失败留下陈旧认领只产生多保护（安全
                // 向），不连累摘牌结果
                try {
                    artifactRepository.clearParkedClaims(job.getId(), markerLostFinalPaths);
                } catch (Exception claimEx) {
                    log.warn("停放认领清理失败（陈旧认领＝多保护，安全向）: job={} 个数={}",
                            job.getId(), markerLostFinalPaths.size(), claimEx);
                }
            } catch (Exception e) {
                log.error("停放落款摘除失败（本轮照停，下轮重试）: job={} 个数={}",
                        job.getId(), markerLostPaths.size(), e);
                for (String remotePath : markerLostPaths) {
                    parkedFullPaths.add(prefix + remotePath);
                }
            }
        }
        if (!parkedFullPaths.isEmpty()) {
            log.info("跳过已停放工件（final_path 已落盘）: job={} 个数={}",
                    job.getId(), parkedFullPaths.size());
        }
        if (failedFullPaths.isEmpty() && parkedFullPaths.isEmpty()) {
            return before;
        }
        log.info("跳过已终局 FAILED 工件: job={} 个数={}", job.getId(),
                failedFullPaths.size());
        SortedMap<RemoteFileKey, RemoteFileSnapshot> filtered = new TreeMap<>(
                java.util.Comparator.comparing(RemoteFileKey::toString));
        for (Map.Entry<RemoteFileKey, RemoteFileSnapshot> entry
                : before.getFiles().entrySet()) {
            RemoteFileSnapshot file = entry.getValue();
            if (!file.isDirectory() && (failedFullPaths.contains(
                    file.getKey().getRemoteRelativePath())
                    || parkedFullPaths.contains(
                            file.getKey().getRemoteRelativePath()))) {
                continue;
            }
            filtered.put(entry.getKey(), file);
        }
        return new BatchSnapshot(before.getJobKey(), before.getRemoteStudyRoot(),
                filtered, before.getObservedAt());
    }

    /**
     * 快照内非目录条目数。filterToTodo 与 skipFailedArtifacts 都原样保留
     * 目录条目，空批判据与失败计数必须只数文件——深树形态子目录在场不得
     * 误判为「还有活干」（外审 R6-1 接管空批交接判据）。
     */
    private static int countNonDirectoryFiles(BatchSnapshot snapshot) {
        int files = 0;
        for (RemoteFileSnapshot file : snapshot.getFiles().values()) {
            if (!file.isDirectory()) {
                files++;
            }
        }
        return files;
    }

    /**
     * 停放镜像完好性（成品证据口径，v6h）：落款指向的镜像文件在盘且字节数
     * 与认领行取证的发布成品一致。先前拿 FTP 源快照字节数比对本地成品——
     * 归一化/解压成品与源常态不等长，完好落款被误判失真（重复下载空烧＋
     * 防删认领误撤销）。认领证据缺失（存量回填行 product_size 为 NULL）时
     * 受控补证：发布链落盘时已校验内容，此刻在盘字节数即基线，记一次证据
     * 后按证据校验；补证失败只告警按完好处理（不阻塞收尾、不清落款）。
     * 认领行整体缺失（不变量破口，理论不可达＝迁移窗或漂移）按同口径在盘
     * 补证兜底，顺带把认领补回。读不了/路径非法一律按失真处理（宁可重下，
     * 不放过失真落款——下载零容忍）。
     */
    private boolean parkedMirrorIntact(Long jobId, SyncArtifact parkedArtifact,
                                       com.ykys.dicomparser.domain.model.ParkedPathClaim claim) {
        String finalPath = parkedArtifact.getFinalPath();
        try {
            Path mirror = Paths.get(finalPath);
            if (!java.nio.file.Files.isRegularFile(mirror)) {
                return false;
            }
            long actualSize = java.nio.file.Files.size(mirror);
            if (claim != null && claim.getProductSize() != null) {
                return actualSize == claim.getProductSize();
            }
            // 无成品证据＝存量回填行：受控补证（在盘字节数记基线）
            try {
                artifactRepository.recordParkedClaimEvidence(jobId,
                        parkedArtifact.getRemotePath(), finalPath, actualSize);
                log.warn("存量停放认领受控补证（在盘字节数记基线）: job={} path={} bytes={}",
                        jobId, parkedArtifact.getRemotePath(), actualSize);
            } catch (Exception e) {
                log.warn("存量停放认领补证失败（按在盘完好处理，下轮再试）: job={} path={}",
                        jobId, parkedArtifact.getRemotePath(), e);
            }
            return true;
        } catch (RuntimeException | java.io.IOException e) {
            return false;
        }
    }

    /**
     * 混合批部分发布的工件终局：失败文件按（job, 检查根相对路径）标 FAILED。
     * 暂存键是端点根相对路径，台账 remote_path 相对检查根——用
     * prependDiscoveryRoot 拼回端点根口径后剥前缀，与 countPending 谓词、
     * BatchSnapshot 扫描根同一换算。前缀不符的防御分支只告警不抛：
     * 坐标换算是纯字符串运算，抛异常会连累干净子集的发布；跳过的行
     * 保持 PENDING，注册完成点扫尾时按悬行显形。
     */
    private void markFailedArtifacts(SyncJob job, HospitalProfile profile,
                                     List<StagedFileResult> staged, String jobScopedKey) {
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        String endpointRoot = StudyDirectoryPolicy.prependDiscoveryRoot(
                discovery == null ? null : discovery.getDiscoveryRoot(),
                job.getRemoteStudyRoot());
        String prefix = endpointRoot.endsWith("/") ? endpointRoot : endpointRoot + "/";
        Map<String, List<String>> pathsByErrorClass = new LinkedHashMap<String, List<String>>();
        for (StagedFileResult file : staged) {
            if (file.getFailure() == null) {
                continue;
            }
            String relative = file.getSource().getKey().getRemoteRelativePath();
            if (!relative.startsWith(prefix)) {
                log.warn("失败文件路径不含检查根前缀，跳过工件终局: {} path={} prefix={}",
                        jobScopedKey, relative, prefix);
                continue;
            }
            String errorClass = errorClassOf(profile, file);
            List<String> bucket = pathsByErrorClass.get(errorClass);
            if (bucket == null) {
                bucket = new ArrayList<String>();
                pathsByErrorClass.put(errorClass, bucket);
            }
            bucket.add(relative.substring(prefix.length()));
        }
        for (Map.Entry<String, List<String>> entry : pathsByErrorClass.entrySet()) {
            artifactRepository.markFailed(job.getId(), entry.getValue(), entry.getKey());
        }
    }

    private void markParkedArtifacts(SyncJob job, HospitalProfile profile,
                                     List<StagedFileResult> held, String jobScopedKey) {
        if (held == null || held.isEmpty()) {
            return;
        }
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        String endpointRoot = StudyDirectoryPolicy.prependDiscoveryRoot(
                discovery == null ? null : discovery.getDiscoveryRoot(),
                job.getRemoteStudyRoot());
        String prefix = endpointRoot.endsWith("/") ? endpointRoot : endpointRoot + "/";
        Map<String, String> finalPathByRemotePath = new LinkedHashMap<String, String>();
        List<com.ykys.dicomparser.domain.model.ParkedPathClaim> claims =
                new ArrayList<com.ykys.dicomparser.domain.model.ParkedPathClaim>();
        for (StagedFileResult file : held) {
            String relative = file.getSource().getKey().getRemoteRelativePath();
            if (file.getIntendedFinalPath() == null) {
                log.warn("停放行缺镜像最终路径，跳过落款: {} path={}", jobScopedKey, relative);
                continue;
            }
            if (!relative.startsWith(prefix)) {
                log.warn("停放行路径不含检查根前缀，跳过落款: {} path={} prefix={}",
                        jobScopedKey, relative, prefix);
                continue;
            }
            String finalPath = file.getIntendedFinalPath().toString();
            finalPathByRemotePath.put(relative.substring(prefix.length()), finalPath);
            // 成品证据（v6h）：staged 字节数/摘要即发布成品（归一化/解压后
            // 对象），回查按「成品对成品」校验——源快照字节数与成品常态
            // 不等长，先前拿源比对成品会把完好落款误判失真
            claims.add(new com.ykys.dicomparser.domain.model.ParkedPathClaim(
                    job.getId(), relative.substring(prefix.length()), finalPath, null,
                    file.getStagedSize(), file.getStagedSha256()));
        }
        if (!finalPathByRemotePath.isEmpty()) {
            // 先认领后落款（次序不变量）：两步之间崩溃只留陈旧认领（残骸
            // 按真冲突保留＝多保护），不产生「落款在场认领缺失」的漏保护
            artifactRepository.upsertParkedClaims(claims);
            artifactRepository.backfillParkedPaths(job.getId(), finalPathByRemotePath);
            log.info("停放落款: {} 个数={}", jobScopedKey, finalPathByRemotePath.size());
        }
    }

    /**
     * 失败文件工件终局类（归属冲突证据分拆，2026-10-13）：其余类原样投影
     * kind 名；归属冲突按域内 SOP 在库成功行分拆——有成功行＝影像已在别
     * 检查名下发布（有主，纯登记侧指纹，监控失败面剔除口径只对该形态成立）；
     * 无成功行（含无 sop 的附件零候选、门禁违例无头形态）＝文件本体可能
     * 未同步，改写 UNATTRIBUTED 进监控失败面显形（真文件侧缺口，下载
     * 零容忍口径下不可隐藏）。
     */
    private String errorClassOf(HospitalProfile profile, StagedFileResult file) {
        ProcessingFailure.Kind kind = file.getFailure().getKind();
        if (kind == null) {
            return "UNKNOWN";
        }
        if (kind != ProcessingFailure.Kind.ATTRIBUTION_CONFLICT) {
            return kind.name();
        }
        String sop = file.getDicom() == null ? null : file.getDicom().getSopInstanceUid();
        if (sop != null && !sop.trim().isEmpty()
                && image360PublishService.hasSuccessRowForSop(
                        profile.getDomainId(), sop.trim())) {
            return kind.name();
        }
        return "UNATTRIBUTED";
    }

    /**
     * Study UID 首绑（6.3）：任一解析成功行的文件内 Study UID 与台账行绑定。
     * 冲突 = 目录归属变更证据 → 按实际入口态终局 QUARANTINED（TRANSFERRING/
     * STAGED/APPENDING，追加入口用「追加文件」消息变体）+ 同步事件。
     */
    private DownloadJobResult bindStudyUidIfPresent(SyncJob job,
                                                    List<StagedFileResult> staged,
                                                    HospitalProfile profile) {
        String fileStudyUid = null;
        for (StagedFileResult file : staged) {
            if (file.getFailure() == null && file.getDicom() != null
                    && file.getDicom().getStudyInstanceUid() != null
                    && !file.getDicom().getStudyInstanceUid().trim().isEmpty()) {
                fileStudyUid = file.getDicom().getStudyInstanceUid().trim();
                break;
            }
        }
        if (fileStudyUid == null) {
            return null; // 全附件批或解析全失败：无首绑素材
        }
        StudyUidBindResult bind = bindViaWriter(job, fileStudyUid);
        if (bind == StudyUidBindResult.CROSS_JOB_CONFLICT && sharedStudyDirectories != null
                && profile.isAllowSharedStudyDirectories()) {
            List<com.ykys.dicomparser.domain.model.ParsedStudyMetadata> metadata = new ArrayList<>();
            for (StagedFileResult file : staged) {
                if (file.getFailure() == null && file.getDicom() != null)
                    metadata.add(file.getStudyTags());
            }
            if (sharedStudyDirectories.tryLink(job, profile, fileStudyUid, metadata)) return null;
        }
        boolean ownershipConflict = bind == StudyUidBindResult.CONFLICT
                || bind == StudyUidBindResult.CROSS_JOB_CONFLICT;
        if (ownershipConflict) {
            if (bind == StudyUidBindResult.CONFLICT
                    && com.ykys.dicomparser.domain.policy.DirectoryStudyDriftPolicy.tolerates(profile, job, staged)) {
                eventRepository.record(job.getId(), job.getHospitalCode(),
                        com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STUDY_UID_DRIFT_ACCEPTED,
                        "phase=bind retainedDirectoryStudy=true");
                log.warn("允许目录 Study 标识漂移，旧登记沿用原绑定: job={}", job.getId());
                return null;
            }
            // 绑定冲突分层容忍（v3.67 uk 批，1175891 形态；v3.68 证据批改
            // 联合通道，外审 R1）：plain CONFLICT（文件内 Study 与已绑不一致）
            // 且差异落段 3 之外＝设备重发 Study UID——形态等价∨系列连续性∨
            // （无点分∧患者同一性）成立即容忍跳过绑定继续发布；
            // CROSS_JOB_CONFLICT 只有上方显式开启且同患者的共享目录可关联；
            // 未通过共享目录证据的冲突仍照旧终局。
            if (bind == StudyUidBindResult.CONFLICT
                    && bindingTolerable(job, staged, fileStudyUid, profile)) {
                log.warn("Study UID 绑定冲突容忍（分层证据过，跳过绑定继续发布）: job={} 已绑={} 文件头={}",
                        job.getId(), job.getStudyInstanceUid(), fileStudyUid);
                return null;
            }
            // 确定性冲突（目录归属变更证据）：重试永无成功且每轮重下整目录
            // 烧 FTP 流量（外源 UID 文件按路径序排首时首绑即撞 CONFLICT，
            // 2026-09-10 审核归因修正）——按实际入口态 CAS 终局：期望态
            // 写死会把 STAGED 复处理入口打成 ClaimLost 无界循环（终局
            // 永不落库、每轮重下），与段 4.5/接管侧 job.stateEnum() 出发
            // 同款；追加入口用「追加文件」消息变体（STAGED 非追加轮）
            boolean appending = job.stateEnum() == SyncJobState.APPENDING;
            String reason = (appending ? "追加文件目录归属冲突：" : "目录归属冲突：")
                    + (bind == StudyUidBindResult.CROSS_JOB_CONFLICT
                            ? "同院另一目录已绑定该 Study"
                            : "文件内Study UID与已绑定不一致");
            log.error("{}Study UID 首绑冲突，终态 QUARANTINED: job={} {}",
                    appending ? "追加批 " : "", job.getId(), reason);
            ledgerWriter.toTerminal(job, job.stateEnum(),
                    SyncJobState.QUARANTINED, reason);
            eventRepository.record(job.getId(), job.getHospitalCode(),
                    com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED,
                    appending ? "quarantined: appending study-uid bind conflict"
                              : "quarantined: study-uid bind conflict");
            return DownloadJobResult.businessRejected();
        }
        if (bind == StudyUidBindResult.BOUND) {
            job.setStudyInstanceUid(fileStudyUid);
        }
        return null;
    }

    /**
     * Study UID 绑定冲突分层容忍判据（v3.67 uk 批，1175891 形态；v3.68
     * 证据批改联合通道；v3.69 外审 R2 补日期窗）：接管已绑 Study X 与
     * 文件头 Study Y 不一致且差异落段 3 之外（formEquivalentStudyUid 恒
     * false）＝设备重发 Study UID，单一判据救不了——容忍判据（X≠Y 但
     * 影像同检查）：
     * (1) 形态等价：formEquivalentStudyUid（相等∨点分≥4 段仅段 3 异）；
     * (3) 系列连续性：任一 staged 文件头/归属系列键或其变换值落本 job
     *     的 sync_series 键集（行集归属既证——发布事务落的是本检查解析
     *     产物，文件系列在本检查＝同检查铁证）；
     * (2)∧(4)∧(5) 联合辅助通道：文件头 Study 无点分（窄通道，归属证据
     *     交行集）∧同一 staged 行上患者同一性（姓名 trim 相等∧出生日期
     *     毫秒相等）∧检查日期同窗（job 与 staged 头 studyDate 双侧非空
     *     且相差 ≤1 天——窗口非相等，跨午夜检查不误伤）∧ Accession 不
     *     冲突（双侧非空时相等，单侧空不阻断——技师漏敲是常态形态）。
     *     同一行绑定全部辅助条件：患者/日期/编号证据不得跨行拼凑。
     * (2) 与 (4) 单独都不足（反例 1/2，2026-10-10 外审 R1）；交集仍不足
     * （同患者隔 60 天异检查反例，2026-10-12 外审 R2）——补检查日期窗，
     * 拦相隔检查重发；残余=同名同生日同日±1 且系列无连续的真异检查，
     * 概率极低且误容忍后果有台账可追（与旧邻号形态同构）。
     */
    private boolean bindingTolerable(SyncJob job, List<StagedFileResult> staged,
                                     String fileStudyUid, HospitalProfile profile) {
        if (OracleRegistrationTransaction.formEquivalentStudyUid(
                job.getStudyInstanceUid(), fileStudyUid)) {
            return true;
        }
        boolean narrowChannel = OracleRegistrationTransaction.narrowChannelApplicable(fileStudyUid);
        if (narrowChannel && auxiliaryIdentityMatches(job, staged)) {
            return true;
        }
        Set<String> seriesKeys = new HashSet<String>();
        for (ParsedSeriesMetadata series : seriesRepository.findByJob(job.getId())) {
            seriesKeys.add(series.getSeriesInstanceUid());
        }
        if (!seriesKeys.isEmpty()) {
            OracleWriteTransform transform = OracleWriteTransform.from(profile);
            for (StagedFileResult file : staged) {
                String seriesUid = file.getAttributedSeries() != null
                        ? file.getAttributedSeries().getSeriesInstanceUid()
                        : (file.getDicom() != null
                                ? file.getDicom().getSeriesInstanceUid() : null);
                if (seriesUid == null) {
                    continue;
                }
                if (seriesKeys.contains(seriesUid)
                        || (transform != null
                                && seriesKeys.contains(transform.applySeriesUid(seriesUid)))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 联合辅助通道组成件（v3.68 证据批；v3.69 外审 R2 收紧）：存在同一
     *  staged 行同时满足患者同一性（姓名 trim 相等∧出生日期毫秒相等）、
     *  检查日期同窗（双侧非空∧相差 ≤1 天，窗口口径防跨午夜误伤）、
     *  Accession 不冲突（双侧非空时相等）。job 侧任一组成件缺失（检查级
     *  元数据未落）＝通道不成立，保守回 QUAR 不误放 */
    private static boolean auxiliaryIdentityMatches(SyncJob job, List<StagedFileResult> staged) {
        if (job.getPatientName() == null || job.getPatientBirthDate() == null
                || job.getStudyDate() == null) {
            return false;
        }
        for (StagedFileResult file : staged) {
            ParsedStudyMetadata tags = file.getStudyTags();
            if (tags == null || tags.getPatientName() == null
                    || tags.getPatientBirthDate() == null || tags.getStudyDate() == null) {
                continue;
            }
            if (!job.getPatientName().trim().equals(tags.getPatientName().trim())
                    || job.getPatientBirthDate().getTime()
                            != tags.getPatientBirthDate().getTime()) {
                continue;
            }
            long dayMillis = 24L * 60L * 60L * 1000L;
            long dateGap = Math.abs(job.getStudyDate().getTime()
                    - tags.getStudyDate().getTime());
            if (dateGap > dayMillis) {
                continue;
            }
            if (job.getAccessionNumber() != null && tags.getAccessionNumber() != null
                    && !job.getAccessionNumber().trim()
                            .equals(tags.getAccessionNumber().trim())) {
                continue;
            }
            return true;
        }
        return false;
    }

    private StudyUidBindResult bindViaWriter(SyncJob job, String studyInstanceUid) {
        // bindStudyUid 是无令牌竞争写入（SQL 只允许原值为空时写入），不走 CAS 收口
        return jobRepository.bindStudyUid(job.getId(), studyInstanceUid);
    }

    private String endpointIdOf(HospitalProfile profile) {
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        if (discovery != null && discovery.getFtpCode() != null
                && !discovery.getFtpCode().trim().isEmpty()) {
            return discovery.getFtpCode().trim();
        }
        return "unknown-endpoint";
    }

    private Throwable rootCause(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }
}
