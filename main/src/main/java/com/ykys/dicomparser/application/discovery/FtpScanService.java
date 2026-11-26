package com.ykys.dicomparser.application.discovery;

import com.ykys.dicomparser.application.discovery.ChunkEnumerator.ChunkRef;
import com.ykys.dicomparser.application.discovery.ChunkEnumerator.Enumeration;
import com.ykys.dicomparser.application.discovery.LedgerUpsertService.DiscoveryLedgerResult;
import com.ykys.dicomparser.application.support.FtpEndpointResolver;
import com.ykys.dicomparser.application.support.ScanProgress;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.common.RemoteScanLimitException;
import com.ykys.dicomparser.config.SyncDiscoveryProperties;
import com.ykys.dicomparser.domain.model.DiscoveryDiff;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.ScanChunk;
import com.ykys.dicomparser.domain.model.ScanCursor;
import com.ykys.dicomparser.domain.model.ScanMode;
import com.ykys.dicomparser.domain.model.StudyFileFact;
import com.ykys.dicomparser.domain.model.StudyScan;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.port.RemoteFileRepository;
import com.ykys.dicomparser.port.ScanChunkRepository;
import com.ykys.dicomparser.port.ScanCursorRepository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * FTP 直扫发现编排（代码设计 4.4，PR-V2；v6.1 分块改造）：
 * 块枚举（ChunkEnumerator，TTL 缓存 + SPLIT 下钻）→ 块分诊（新鲜日历块
 * 整块重扫 / 目录 mtime 插队 / 未知块首扫 / 超和解窗块重扫）→ 预算选择
 * （插队块硬置顶轮首 + 块耗时估算 + 优先级轮转 + 和解每轮限额 + 首扫保底
 * 槽位）→ 逐块
 * 扫描→归组→[水位过滤]→diff→落账→块成功。
 *
 * <p>块 = 发现根下第 chunkDepth 层目录（逐院冻结，硬约束 ≤ study-dir-depth：
 * 检查目录永不跨块，启动校验）。条目超限自动 SPLIT 劈子目录块（最深到检查层，
 * 检查层单块仍超限才 FAILED 等人工）。防漏三层：块级跳过只认
 * sync_scan_chunk.last_success_at（未知块永不跳过）；日历块新鲜窗内整块
 * 重扫（无水位过滤，罩住无补零月份 "9"&gt;"10" 的字典序错位）；和解队列
 * 周期性整块重扫兜底——该队列兼做存量接管（首扫锚点后的历史块 2 块/轮慢消化）。
 * sync_scan_cursor 语义不动（院级文件水位，块内已知目录的过滤用）。
 *
 * <p>失败语义（v6.1 收紧）：单块失败不炸整轮——计数进块表、事件按
 * 首次/每 50 次节流，其余块照常；医院级失败（枚举/游标/端点）仍上抛
 * 调度方告警，不动水位不落 success。
 *
 * <p>块并行（2026-09-28 提速，逐院 scan-concurrency 旋钮，缺省 1 零行为）：
 * 单轮内块由有界完成队列持续补位，各工作线程各自开 FTP 会话（会话池借还），
 * 不因一块慢而让同波其他线程空等；预算、保底块豁免与串行同口径。水位语义
 * 不受并发影响：轮内过滤读的是轮首一次性装载的游标快照（无块读中途游标），
 * 推进只在全部任务收齐后由成功块检视集合并计算（与执行顺序无关的字典序最大）；
 * 失败块被水位越过的既有形态（新鲜窗/和解车道兜底）串行下即存在，并行不放大。
 */
@Service
public class FtpScanService {

    private static final Logger log = LoggerFactory.getLogger(FtpScanService.class);

    /** 无历史条目数时的块耗时估算（毫秒）——月块量级量出来的保守缺省 */
    private static final long CHUNK_ESTIMATE_DEFAULT_MS = 30_000L;

    private static final long CHUNK_ESTIMATE_FIXED_MS = 2_000L;

    /** 9-7 首扫实测约 0.3s/LIST、条目/LIST 比≈30，取 10ms/条目留裕量 */
    private static final long CHUNK_ESTIMATE_PER_ENTRY_MS = 10L;

    /** 块连续失败告警阈值：fail_count 由块成功或劈分退役清零，10 次（守卫 600s×10≈100 分钟）
     * 持续失败=确定性故障形态（如符号链接条目整批拒绝），打一次独立告警事件 */
    private static final int CHUNK_STALL_ALERT_THRESHOLD = 10;

    /** 块并行工作池命名序号（每轮临时池，线程名供生产线程 dump 定位） */
    private static final AtomicInteger CHUNK_POOL_SEQ = new AtomicInteger();

    /** 多来源医院的来源扫描线程池序号（来源之间并行，来源内部仍由各自 scan-concurrency 控制）。 */
    private static final AtomicInteger SOURCE_POOL_SEQ = new AtomicInteger();

    private final RemoteFileRepository remoteFileRepository;
    private final FtpEndpointResolver endpointResolver;
    private final StudyDirectoryPolicy directoryPolicy;
    private final SnapshotDiffService diffService;
    private final LedgerUpsertService ledgerUpsertService;
    private final SyncJobRepository jobRepository;
    private final SyncArtifactRepository artifactRepository;
    private final SyncEventRepository eventRepository;
    private final ScanCursorRepository cursorRepository;
    private final ScanChunkRepository chunkRepository;
    private final ChunkEnumerator chunkEnumerator;
    private final SyncDiscoveryProperties properties;
    private final SyncMetrics metrics;
    private final ScanProgress scanProgress;
    private final Clock clock;

    /** scan.failed 状态变化节流闩：失败首轮打一次，扫描成功复位（可再触发） */
    private final Set<String> scanFailedAnnounced = ConcurrentHashMap.newKeySet();

    private final Map<String, FtpScanService> sourceScanners = new ConcurrentHashMap<>();
    private final Map<String, Long> sourceRetryAt = new ConcurrentHashMap<>();

    public FtpScanService(RemoteFileRepository remoteFileRepository,
                          FtpEndpointResolver endpointResolver,
                          StudyDirectoryPolicy directoryPolicy,
                          SnapshotDiffService diffService,
                          LedgerUpsertService ledgerUpsertService,
                          SyncJobRepository jobRepository,
                          SyncArtifactRepository artifactRepository,
                          SyncEventRepository eventRepository,
                          ScanCursorRepository cursorRepository,
                          ScanChunkRepository chunkRepository,
                          ChunkEnumerator chunkEnumerator,
                          SyncDiscoveryProperties properties,
                          SyncMetrics metrics,
                          ScanProgress scanProgress,
                          Clock clock) {
        this.remoteFileRepository = remoteFileRepository;
        this.endpointResolver = endpointResolver;
        this.directoryPolicy = directoryPolicy;
        this.diffService = diffService;
        this.ledgerUpsertService = ledgerUpsertService;
        this.jobRepository = jobRepository;
        this.artifactRepository = artifactRepository;
        this.eventRepository = eventRepository;
        this.cursorRepository = cursorRepository;
        this.chunkRepository = chunkRepository;
        this.chunkEnumerator = chunkEnumerator;
        this.properties = properties;
        this.metrics = metrics;
        this.scanProgress = scanProgress;
        this.clock = clock;
    }

    /**
     * 单院一轮扫描（调度器逐院提交；医院级异常上抛由调度方告警）。返回本轮
     * 概要（存量持续补位信号，2026-09-28 提速）：null=该院无发现配置。
     */
    public ScanRoundResult scanHospital(HospitalProfile profile) {
        if (!profile.isMultiSource()) return scanSingleSource(profile);
        List<HospitalProfile.DiscoverySettings> sources = new ArrayList<>();
        sources.add(profile.getDiscovery());
        sources.addAll(profile.getAdditionalSources());
        List<SourceScan> runnable = new ArrayList<SourceScan>();
        for (HospitalProfile.DiscoverySettings source : sources) {
            String key = profile.getHospitalCode() + "/" + source.getSourceId();
            if (sourceRetryAt.getOrDefault(key, 0L) > clock.millis()) continue;
            FtpScanService scanner = sourceScanners.computeIfAbsent(key, ignored -> new FtpScanService(
                    remoteFileRepository, endpointResolver, directoryPolicy, diffService,
                    ledgerUpsertService.forSource(source.getSourceId()),
                    jobRepository.forSource(source.getSourceId()), artifactRepository, eventRepository,
                    cursorRepository.forSource(source.getSourceId()), chunkRepository.forSource(source.getSourceId()),
                    chunkEnumerator, properties, metrics, scanProgress, clock));
            runnable.add(new SourceScan(key, source, scanner,
                    profile.forSource(source.getSourceId())));
        }
        if (runnable.isEmpty()) {
            return new ScanRoundResult(0, false);
        }

        // 多来源过去按顺序执行：主源一轮耗时会把归档源完全挡住。来源之间没有共享台账
        // 写入对象（forSource 已隔离），可并行启动；每个来源自己的块并发与水位语义不变。
        final int poolSeq = SOURCE_POOL_SEQ.incrementAndGet();
        ExecutorService sourcePool = Executors.newFixedThreadPool(runnable.size(), runnableThreadFactory(poolSeq));
        List<Future<SourceScanResult>> futures = new ArrayList<Future<SourceScanResult>>(runnable.size());
        for (final SourceScan source : runnable) {
            futures.add(sourcePool.submit(new Callable<SourceScanResult>() {
                @Override
                public SourceScanResult call() {
                    try {
                        return SourceScanResult.success(source.scanner.scanSingleSource(source.profile));
                    } catch (RuntimeException failure) {
                        return SourceScanResult.failure(failure);
                    }
                }
            }));
        }
        int started = 0;
        boolean backlog = false;
        try {
            for (int i = 0; i < futures.size(); i++) {
                SourceScan source = runnable.get(i);
                SourceScanResult result;
                try {
                    result = futures.get(i).get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("多来源扫描被中断", interrupted);
                } catch (java.util.concurrent.ExecutionException failed) {
                    Throwable cause = failed.getCause();
                    if (cause instanceof Error) {
                        throw (Error) cause;
                    }
                    result = SourceScanResult.failure(cause);
                }
                if (result.failure == null) {
                    started += result.round.getStartedChunks();
                    backlog |= result.round.isFirstScanBacklog();
                    sourceRetryAt.remove(source.key);
                } else {
                    // An unavailable archive must not prevent scanning the live FTP.
                    sourceRetryAt.put(source.key, clock.millis() + 60_000L);
                    log.warn("FTP source scan failed: hospital={} source={}; retry in 60s",
                            profile.getHospitalCode(), source.settings.getSourceId(), result.failure);
                }
            }
        } finally {
            sourcePool.shutdownNow();
        }
        return new ScanRoundResult(started, backlog);
    }

    private static ThreadFactory runnableThreadFactory(final int poolSeq) {
        final AtomicInteger threadSeq = new AtomicInteger();
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable,
                        "scan-source-" + poolSeq + "-" + threadSeq.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    private static final class SourceScan {
        final String key;
        final HospitalProfile.DiscoverySettings settings;
        final FtpScanService scanner;
        final HospitalProfile profile;

        SourceScan(String key, HospitalProfile.DiscoverySettings settings,
                   FtpScanService scanner, HospitalProfile profile) {
            this.key = key;
            this.settings = settings;
            this.scanner = scanner;
            this.profile = profile;
        }
    }

    private static final class SourceScanResult {
        final ScanRoundResult round;
        final Throwable failure;

        private SourceScanResult(ScanRoundResult round, Throwable failure) {
            this.round = round;
            this.failure = failure;
        }

        static SourceScanResult success(ScanRoundResult round) {
            return new SourceScanResult(round, null);
        }

        static SourceScanResult failure(Throwable failure) {
            return new SourceScanResult(null, failure);
        }
    }

    private ScanRoundResult scanSingleSource(HospitalProfile profile) {
        String code = profile.getHospitalCode();
        HospitalProfile.DiscoverySettings settings = profile.getDiscovery();
        if (settings == null) {
            return null; // 未开发现层的院：调度器已过滤，这里防御性返回
        }
        long startNanos = System.nanoTime();
        try {
            ScanCursor cursor = ensureCursor(code, settings.getScanMode());
            // v6.1 修复：建行后再记 attempt——原顺序在 ensureCursor 前，首轮 UPDATE 空写
            cursorRepository.markScanAttempted(code);
            FtpEndpoint endpoint = endpointResolver.resolve(settings.getFtpCode());
            String discoveryRoot = normalizeRelative(settings.getDiscoveryRoot());
            String rootAbsolute = scanRootAbsolute(endpoint, discoveryRoot);
            ScanMode hospitalMode = ScanMode.parse(cursor.getScanMode());

            Map<String, ScanChunk> chunkRows = indexChunks(chunkRepository.findByHospital(code));
            Enumeration enumeration = chunkEnumerator.enumerate(
                    code, endpoint, rootAbsolute, settings.getChunkDepth(),
                    settings.getStudyDirDepth(), splitPaths(chunkRows),
                    topDirInclude(settings));
            List<ChunkTask> candidates = triage(code, enumeration.getChunks(),
                    chunkRows, settings, hospitalMode);
            int firstScanTodo = 0;
            for (ChunkTask task : candidates) {
                if (task.getPriority() == 2) {
                    firstScanTodo++;
                }
            }
            List<ChunkTask> selected = selectChunks(candidates, chunkRows);

            RoundTally tally = new RoundTally(enumeration.getLooseFileCount());
            // 轮写围栏（外审 R3 初版布尔栅栏 → 复审 F3 世代化）：看门狗放行/
            // 中断后迟到的工作线程不得再落任何台账/块表写入——旧轮迟到结果
            // 与新轮并发落账＝旧快照覆盖、fail_count 污染。布尔检查存在
            // 「检查后取消」竞态窗（检查点到 apply 之间取消落地仍会落账），
            // 换每轮一个围栏实例（实例身份＝轮身份）：持久写入边界统一
            // commitIfActive（读锁内核 active 再落库、读锁间不互斥），
            // 取消走 invalidate（写锁、与在途提交互斥）。串行路径单线程
            // 同步退出无迟到者，恒 active 零行为变化
            ScanRoundGate roundGate = new ScanRoundGate();
            int firstScanStarted;
            int parallelism = settings.getScanConcurrency() <= 1
                    ? 1 : settings.getScanConcurrency();
            if (parallelism == 1) {
                // 缺省路径：单线程串行逐块（与 v6.1 以来行为一致）
                firstScanStarted = 0;
                int reconcileStarted = 0;
                for (ChunkTask task : selected) {
                    // 保底块豁免块间预算检查（9-15 复审 P1）：选择面的保底只保入选，
                    // 前序巨块真实耗时（非估算）顶穿预算时执行面 break 会让保底块
                    // "入选而不执行"——首扫/和解车道按各自配额豁免，配额外的块仍受
                    // 真实预算约束，轮实际时长有界
                    boolean floorTask = (task.getPriority() == 2
                            && firstScanStarted < properties.getFirstScanMinChunksPerRound())
                            || (task.getPriority() == 3
                            && reconcileStarted < properties.getReconcileChunksPerRound());
                    if (!floorTask && tally.startedChunks > 0
                            && elapsedSeconds(startNanos) >= properties.getRoundBudgetSeconds()) {
                        break; // 预算只在块间检查且不拦保底块：单块必跑完 + 两车道每轮必进展
                    }
                    if (task.getPriority() == 2) {
                        firstScanStarted++;
                    } else if (task.getPriority() == 3) {
                        reconcileStarted++;
                    }
                    tally.startedChunks++;
                    processChunk(task, profile, endpoint, discoveryRoot, rootAbsolute,
                            cursor, chunkRows, tally, roundGate, null);
                }
            } else {
                firstScanStarted = executeSelectedInWaves(selected, profile, endpoint,
                        discoveryRoot, rootAbsolute, cursor, chunkRows, tally,
                        parallelism, startNanos, roundGate);
            }
            advanceRound(code, tally);
            cursorRepository.markScanSuccess(code);
            scanFailedAnnounced.remove(code); // 成功复位：下一轮失败可再告警
            emitEvents(code, hospitalMode, enumeration, selected.size(), tally);
            emitMetrics(code, startNanos, tally);
            // 首扫积压信号：候选多于本轮已执行（保底/预算会留下一部分），调度器
            // 据此在 cron 刻度间连跑补位轮
            return new ScanRoundResult(tally.startedChunks,
                    firstScanTodo > firstScanStarted);
        } catch (RuntimeException e) {
            // 医院级失败告警（状态变化节流）：失败首轮打一次——持续失败由
            // 事件时间线与 starved 看门狗承载，这里不做每轮刷库
            if (scanFailedAnnounced.add(code)) {
                eventRepository.record(null, code, SyncEventTypes.SCAN_FAILED,
                        "source=" + settings.getSourceId() + " ftp=" + settings.getFtpCode()
                                + " reason=" + e.getClass().getSimpleName());
            }
            metrics.increment("sync_scan_total", "hospital=" + code, "outcome=failure");
            throw e;
        }
    }

    /**
     * 单轮扫描概要（存量持续补位用，2026-09-28 提速）：startedChunks=本轮
     * 实际执行块数（含各车道）；firstScanBacklog=首扫候选多于本轮已执行，
     * 存量积压信号。null=该院无发现配置
     */
    public static final class ScanRoundResult {

        private final int startedChunks;
        private final boolean firstScanBacklog;

        public ScanRoundResult(int startedChunks, boolean firstScanBacklog) {
            this.startedChunks = startedChunks;
            this.firstScanBacklog = firstScanBacklog;
        }

        public int getStartedChunks() {
            return startedChunks;
        }

        public boolean isFirstScanBacklog() {
            return firstScanBacklog;
        }
    }

    /** 首扫建行；配置模式与行内模式不一致时以行内为准（运维 updateScanMode 优先于配置） */
    private ScanCursor ensureCursor(String code, ScanMode configured) {
        Optional<ScanCursor> existing = cursorRepository.findByHospital(code);
        if (existing.isPresent()) {
            return existing.get();
        }
        cursorRepository.ensureHospitalRow(code, configured.name());
        return cursorRepository.findByHospital(code)
                .orElseThrow(() -> new IllegalStateException("扫描水位行创建失败: " + code));
    }

    // ==================== 块分诊与选择 ====================

    /**
     * 分诊（优先级 1 新鲜/插队/整轮全量，2 首扫，3 和解）：
     * FAILED 终态跳过；刚扫过/刚失败的块守卫窗内跳过（chunk-retry-guard-seconds，
     * 缺省 10 分钟；防热循环 D15-0002 教训）；
     * 近期成功且不新鲜的块跳过（块级跳过只认 last_success_at——
     * 未知块（无行）永不跳过，块级版 §21 #28 不变量）。
     * 新鲜窗外的块若目录 mtime 晚于 last_scan_at（逐院 trusted-mtime 开，
     * 9-8 双院勘察实证 mtime 跟内容分钟级联动）→ 插队车道当轮重扫。
     */
    private List<ChunkTask> triage(String code, List<ChunkRef> refs, Map<String, ScanChunk> rows,
                                   HospitalProfile.DiscoverySettings settings,
                                   ScanMode hospitalMode) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = LocalDate.now(clock);
        int freshWindow = settings.getFreshWindowDays() != null
                ? settings.getFreshWindowDays() : properties.getFreshWindowDays();
        LocalDateTime reconcileBefore = now.minusDays(properties.getReconcileWindowDays());
        LocalDateTime retryGuardBefore = now
                .minusSeconds(properties.getChunkRetryGuardSeconds());
        List<ChunkTask> tasks = new ArrayList<ChunkTask>();
        for (ChunkRef ref : refs) {
            ScanChunk row = rows.get(ref.getPath());
            if (row != null && row.isFailed()) {
                continue;
            }
            if (row != null && row.getLastScanAt() != null
                    && row.getLastScanAt().isAfter(retryGuardBefore)) {
                continue;
            }
            if (hospitalMode == ScanMode.FULL) {
                tasks.add(new ChunkTask(ref.getPath(), ref.getDepth(), 1, true,
                        lastSuccessKey(row), null));
                continue;
            }
            LocalDate chunkEnd = ChunkCalendar.chunkEndDate(ref.getPath()).orElse(null);
            if (chunkEnd != null && ChunkCalendar.isFresh(chunkEnd, today, freshWindow)) {
                tasks.add(new ChunkTask(ref.getPath(), ref.getDepth(), 1, true,
                        lastSuccessKey(row), null));
                continue;
            }
            if (isMtimeFastlane(ref, row, settings)) {
                // 插队车道（v6.1.1）：目录 mtime 晚于块表 last_scan_at = 上次扫描后
                // 目录变过（新子目录/直接落文件），当轮优先级 1 整块重扫，扫完
                // last_scan_at 更新自然解除。走到这里的块 last_scan_at 至少早
                // 守卫窗 10 分钟——顺带当 FTP 时钟偏差缓冲，偏差小于守卫窗的
                // 假变化不触发。只做加速器：往已有检查里补文件不动父目录 mtime
                // （9-8 勘察实证），正确性仍由 30 天新鲜窗与和解重扫兜底。
                // 9-9 修订：候选在这里只打标带上下文，事件挪到真扫完成后
                // （processChunk）打——分类时打会在轮内预算竞争中空响（9-9 首夜
                // 实测同块 7 小时空事件约 10 轮）；selectChunks 对打标块硬置顶。
                tasks.add(new ChunkTask(ref.getPath(), ref.getDepth(), 1, true,
                        lastSuccessKey(row), fastlaneDetail(ref, row)));
                continue;
            }
            if (row == null || row.getLastSuccessAt() == null) {
                tasks.add(new ChunkTask(ref.getPath(), ref.getDepth(), 2, false,
                        ref.getPath(), null));
                continue;
            }
            if (row.getLastSuccessAt().isBefore(reconcileBefore)) {
                tasks.add(new ChunkTask(ref.getPath(), ref.getDepth(), 3, true,
                        lastSuccessKey(row), null));
            }
        }
        return tasks;
    }

    /** 插队车道五条件收敛为：院开关开 ∧ 枚举带目录 mtime ∧ 块表有行有扫描史
     *  ∧ mtime 晚于 last_scan_at（守卫窗由上面的前置跳过天然覆盖） */
    private boolean isMtimeFastlane(ChunkRef ref, ScanChunk row,
                                    HospitalProfile.DiscoverySettings settings) {
        return settings.isTrustedMtime()
                && ref.getModifiedTime() != null
                && row != null && row.getLastScanAt() != null
                && ref.getModifiedTime().isAfter(
                        row.getLastScanAt().atZone(clock.getZone()).toInstant());
    }

    /** 插队触发上下文（分诊时点的两侧时间）——真扫完成后随事件落痕 */
    private String fastlaneDetail(ChunkRef ref, ScanChunk row) {
        return "path=" + ref.getPath()
                + " mtime=" + LocalDateTime.ofInstant(ref.getModifiedTime(), clock.getZone())
                + " lastScan=" + row.getLastScanAt();
    }

    private static String lastSuccessKey(ScanChunk row) {
        return row == null || row.getLastSuccessAt() == null
                ? "" : row.getLastSuccessAt().toString();
    }

    private List<ChunkTask> selectChunks(List<ChunkTask> candidates, Map<String, ScanChunk> rows) {
        candidates.sort(Comparator
                .comparingInt(ChunkTask::getPriority)
                .thenComparing(ChunkTask::getOrderKey)
                .thenComparing(ChunkTask::getPath));
        List<ChunkTask> selected = new ArrayList<ChunkTask>();
        long estimate = 0L;
        int fastlaneTaken = 0;
        @SuppressWarnings("unchecked")
        Deque<ChunkTask>[] queues = new Deque[3];
        for (int i = 0; i < queues.length; i++) {
            queues[i] = new ArrayDeque<ChunkTask>();
        }
        for (ChunkTask task : candidates) {
            if (task.isFastlane() && fastlaneTaken < properties.getFastlaneChunksPerRound()) {
                selected.add(task);
                estimate += estimateMillis(rows.get(task.getPath()));
                fastlaneTaken++;
            } else {
                queues[task.getPriority() - 1].add(task);
            }
        }
        long budgetMs = properties.getRoundBudgetSeconds() * 1000L;
        int firstScanFloor = properties.getFirstScanMinChunksPerRound();
        int firstScanTaken = 0;
        int reconcileTaken = 0;
        boolean progressed = true;
        while (progressed) {
            progressed = false;
            for (int priority = 1; priority <= 3; priority++) {
                Deque<ChunkTask> queue = queues[priority - 1];
                if (queue.isEmpty()) {
                    continue;
                }
                if (priority == 3
                        && reconcileTaken >= properties.getReconcileChunksPerRound()) {
                    continue;
                }
                boolean withinFirstScanFloor = priority == 2
                        && firstScanTaken < firstScanFloor;
                // 和解车道配额即保底（9-15 复审 P2）：配额内的块预算外仍取，
                // 饱和轮（估算被巨块顶穿）和解不再整轮零入选；估算如实计入
                boolean withinReconcileFloor = priority == 3
                        && reconcileTaken < properties.getReconcileChunksPerRound();
                if (!withinFirstScanFloor && !withinReconcileFloor
                        && !selected.isEmpty() && estimate >= budgetMs) {
                    continue;
                }
                ChunkTask task = queue.poll();
                selected.add(task);
                estimate += estimateMillis(rows.get(task.getPath()));
                if (priority == 2) {
                    firstScanTaken++;
                }
                if (priority == 3) {
                    reconcileTaken++;
                }
                progressed = true;
            }
        }
        return selected;
    }

    private static long estimateMillis(ScanChunk row) {
        if (row == null || row.getEntryCount() == null) {
            return CHUNK_ESTIMATE_DEFAULT_MS;
        }
        return CHUNK_ESTIMATE_FIXED_MS + row.getEntryCount() * CHUNK_ESTIMATE_PER_ENTRY_MS;
    }

    // ==================== 块并行执行（2026-09-28 提速）====================

    /**
     * 按院 scan-concurrency 用有界完成队列执行已选块：每块一条 FTP 会话，
     * 会话池借还；一个慢块完成前，其他工作线程可以继续领取后续块，避免固定
     * 波次的队头阻塞。预算检查发生在补位前——保底块豁免，预算穿头后停止提交
     * 新块，但已提交的块必跑完（单块必跑完不变量）。提交计数和串行路径一致，
     * 返回本轮已执行的首扫块数（积压信号输入）。
     */
    private int executeSelectedInWaves(List<ChunkTask> selected, HospitalProfile profile,
                                       FtpEndpoint endpoint, String discoveryRoot,
                                       String rootAbsolute, ScanCursor cursor,
                                       Map<String, ScanChunk> chunkRows, RoundTally tally,
                                       int parallelism, long startNanos,
                                       ScanRoundGate roundGate) {
        final int poolSeq = CHUNK_POOL_SEQ.incrementAndGet();
        final AtomicInteger threadSeq = new AtomicInteger();
        ThreadFactory threadFactory = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable,
                        "scan-chunk-" + poolSeq + "-" + threadSeq.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        };
        ExecutorService chunkPool = Executors.newFixedThreadPool(parallelism, threadFactory);
        java.util.concurrent.CompletionService<Void> completion =
                new java.util.concurrent.ExecutorCompletionService<Void>(chunkPool);
        // 进展心跳（外审 R10）：工作线程每完成一次目录列举计一笔——停滞窗
        // 从「无任务完成」收窄为「无进展（完成＋心跳都静止）」，慢而正常的
        // 大检查（唯一在途、每步推进但总耗时超帽）不再被每轮误杀从头重扫
        final LongAdder progressTicks = new LongAdder();
        try {
            int next = 0;
            int active = 0;
            int firstScanStarted = 0;
            int reconcileStarted = 0;
            boolean budgetExhausted = false;
            Throwable failure = null;
            long stallNanos = TimeUnit.SECONDS.toNanos(properties.getChunkStallTimeoutSeconds());
            long stallDeadlineNanos = System.nanoTime() + stallNanos;
            long lastTicks = 0L;
            while (next < selected.size() || active > 0) {
                while (!budgetExhausted && next < selected.size() && active < parallelism) {
                    final ChunkTask task = selected.get(next);
                    boolean floorTask = (task.getPriority() == 2
                            && firstScanStarted < properties.getFirstScanMinChunksPerRound())
                            || (task.getPriority() == 3
                            && reconcileStarted < properties.getReconcileChunksPerRound());
                    if (!floorTask && tally.startedChunks > 0
                            && elapsedSeconds(startNanos) >= properties.getRoundBudgetSeconds()) {
                        budgetExhausted = true;
                        break;
                    }
                    if (task.getPriority() == 2) {
                        firstScanStarted++;
                    } else if (task.getPriority() == 3) {
                        reconcileStarted++;
                    }
                    tally.startedChunks++;
                    next++;
                    completion.submit(new Callable<Void>() {
                        @Override
                        public Void call() {
                            processChunk(task, profile, endpoint, discoveryRoot, rootAbsolute,
                                    cursor, chunkRows, tally, roundGate, progressTicks);
                            return null;
                        }
                    });
                    active++;
                }
                if (active == 0) {
                    break;
                }
                Future<Void> finished;
                try {
                    // 10-15 xxx1 扣留根治：take() 无限等换 poll 超时帽——单块卡死
                    // （控制通道读无响应的半开连接）不再无限扣留医院守卫位；
                    // 10-16 R10：等待到停滞截止（完成或心跳任一推进即重置），
                    // getter 保证正值（<=0 回落缺省 900）
                    long waitNanos = stallDeadlineNanos - System.nanoTime();
                    finished = waitNanos <= 0 ? null
                            : completion.poll(waitNanos, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("块并行扫描轮被中断", e);
                }
                if (finished == null) {
                    long ticks = progressTicks.sum();
                    if (ticks != lastTicks) {
                        // R10 进展心跳：窗内目录列举仍在推进（慢而正常的大检查）
                        // ——重置停滞窗继续等，不误杀；「停滞」收窄为进展静止
                        lastTicks = ticks;
                        stallDeadlineNanos = System.nanoTime() + stallNanos;
                        continue;
                    }
                    // 看门狗放行本轮：停补块（异常上抛停提交）、置轮取消标志
                    // （外审 R3：迟到工作线程写栅栏）、finally 回收块池＋有界等待、
                    // 走医院级失败退避守卫释放下轮重试；卡住线程由连接 soTimeout
                    // 在读超时内自行炸出（CommonsNetFtpOperations 双保险）
                    log.error("单块扫描停滞放行本轮（停滞窗内零完成零进展）: hospital={} active={} stallTimeoutSeconds={}",
                            profile.getHospitalCode(), active,
                            properties.getChunkStallTimeoutSeconds());
                    try {
                        eventRepository.record(null, profile.getHospitalCode(),
                                SyncEventTypes.CHUNK_SCAN_WATCHDOG,
                                "active=" + active + " stallTimeoutSeconds="
                                        + properties.getChunkStallTimeoutSeconds());
                    } catch (RuntimeException eventFailure) {
                        log.warn("块卡死看门狗事件留痕失败（放行不受影响）: {}",
                                eventFailure.getMessage());
                    }
                    throw new IllegalStateException("单块扫描超时（看门狗）: hospital="
                            + profile.getHospitalCode() + " active=" + active);
                }
                active--;
                // 任务完成＝进展（R10）：与心跳同权，重置停滞窗
                stallDeadlineNanos = System.nanoTime() + stallNanos;
                lastTicks = progressTicks.sum();
                try {
                    finished.get();
                } catch (ExecutionException e) {
                    if (failure == null) {
                        failure = e.getCause() == null ? e : e.getCause();
                    }
                    // 与原波执行一致：当前已提交任务收齐后再把医院级异常上抛，
                    // 不再向队列补新块。
                    budgetExhausted = true;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("块并行扫描轮被中断", e);
                }
            }
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            if (failure instanceof RuntimeException) {
                throw (RuntimeException) failure;
            }
            if (failure != null) {
                throw new IllegalStateException("块处理失败", failure);
            }
            return firstScanStarted;
        } catch (Throwable abort) {
            // 外审 R3 写栅栏 → 复审 F3 世代化：本轮以异常收场（看门狗/中断/
            // 任意失败）——先置废围栏再上抛（写锁互斥：在途提交要么已完整
            // 落定、要么随后看到置废自行丢弃），仍在途的工作线程不再落账
            roundGate.invalidate();
            throw abort;
        } finally {
            chunkPool.shutdownNow();
            try {
                // 有界等待线程回收（外审 R3）：中断＋soTimeout 双保险下卡住线程
                // 应在读超时内炸出退出；窗内未退的已被写栅栏禁止落账，只留痕
                // （池泄漏观察信号），不再无限等
                long reapSeconds = properties.getChunkPoolReapSeconds();
                if (!chunkPool.awaitTermination(reapSeconds, TimeUnit.SECONDS)) {
                    log.warn("块池有界回收窗内仍有线程未退（写栅栏已禁止其落账）: hospital={} pool={} bound={}s",
                            profile.getHospitalCode(), poolSeq, reapSeconds);
                }
            } catch (InterruptedException reapInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ==================== 单块处理 ====================

    private void processChunk(ChunkTask task, HospitalProfile profile, FtpEndpoint endpoint,
                              String discoveryRoot, String rootAbsolute, ScanCursor cursor,
                              Map<String, ScanChunk> chunkRows, RoundTally tally,
                              ScanRoundGate roundGate,
                              LongAdder progressTicks) {
        String code = profile.getHospitalCode();
        HospitalProfile.DiscoverySettings settings = profile.getDiscovery();
        String chunkAbsolute = rootAbsolute + "/" + task.getPath();
        if (!roundGate.isActive()) {
            // 外审 R3 写栅栏：轮已取消（看门狗放行/中断）——不起扫不落账，
            // 块留待下轮重试；迟到线程的任何写入都是旧轮与新轮的竞态源
            log.warn("轮已取消，跳过未起扫块（下轮重试）: {} {}", code, task.getPath());
            metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
            return;
        }
        if (roundGate.commitIfActive(() -> {
            chunkRepository.ensureChunk(code, task.getPath(), task.getDepth());
            return Boolean.TRUE;
        }) == null) {
            // F3 写围栏：旁判后取消落地——建行也不落（ensure 幂等，下轮自补）
            log.warn("轮已取消，建块行被写围栏拦截（下轮重试）: {} {}", code, task.getPath());
            metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
            return;
        }
        // 检查层块劈无可劈：条目上限换检查层天花板（超常规上限的检查也要进
        // 台账，全文件口径；> 天花板仍 FAILED 终态）。非检查层块照旧
        // chunk-entry-limit，超限劈分语义不变
        boolean studyLevel = task.getDepth() >= settings.getStudyDirDepth();
        int entryLimit = studyLevel
                ? properties.getStudyEntryCeiling() : properties.getChunkEntryLimit();
        try {
            // 进展心跳（外审 R10）：仅并行路径提供（串行路径无看门狗不设帽）；
            // 适配器每完成一次目录列举触碰一笔——绑定必须包住扫描调用本身
            // 且收尾必解绑（块池线程每轮新建，泄漏面为零）
            ScanProgress.Signal heartbeat = progressTicks == null ? null : progressTicks::increment;
            List<RemoteFileSnapshot> scan;
            scanProgress.bind(heartbeat);
            try {
                scan = remoteFileRepository.scanTree(endpoint, chunkAbsolute, entryLimit);
            } finally {
                scanProgress.unbind();
            }
            if (!roundGate.isActive()) {
                // 外审 R3 写栅栏：列举读完轮已被取消——扫描结果属已作废的旧轮，
                // apply/markScanSuccess 都不落；不计块失败（非块自身问题），
                // 不进 tally（轮已失败），下轮重扫
                log.warn("扫描完成但轮已取消，丢弃结果不落账（下轮重扫）: {} {} entries={}",
                        code, task.getPath(), scan.size());
                metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
                return;
            }
            StudyScan grouped = directoryPolicy.group(code, discoveryRoot,
                    settings.getStudyDirDepth(), scan);
            if (task.getDepth() == settings.getStudyDirDepth()
                    && !grouped.getStudies().containsKey(task.getPath())) {
                // 块根即检查目录的平面型（chunk-depth==study-dir-depth）：扫描根
                // 自身不进条目清单，清空后零条目=归组无桶——补空桶让清空信号过
                // diff（v3.11，E13）。非平面型检查目录以目录条目建桶，不走这里；
                // 有文件时桶已存在，containsKey 挡住不覆盖
                Map<String, List<StudyFileFact>> withRoot =
                        new TreeMap<String, List<StudyFileFact>>(grouped.getStudies());
                withRoot.put(task.getPath(), new ArrayList<StudyFileFact>());
                grouped = new StudyScan(code, discoveryRoot, withRoot,
                        grouped.getLooseFileCount());
            }
            StudyScan inspected = task.isFullSemantics()
                    ? grouped
                    : filterGroupsByWatermark(code, grouped, cursor, profile,
                            task.getPath(), task.getDepth() == settings.getStudyDirDepth());
            Map<String, SyncJob> ledgerByRoot = loadLedgerTouched(code, inspected);
            Map<Long, List<SyncArtifact>> artifactsByJobId =
                    artifactRepository.findByJobIds(collectJobIds(ledgerByRoot));

            DiscoveryDiff diff = diffService.diff(inspected, ledgerByRoot,
                    artifactsByJobId, profile);

            // F3 写围栏：归组/读账/diff 在栏外（纯读＋内存），全部持久写入
            // （apply 台账落账、markScanSuccess、事件）持读锁一次提交——
            // 布尔「检查后取消」竞态窗由互斥关闭：取消要么先于提交（本栏
            // 拦截、下轮重扫），要么在提交完整落定之后（旧轮在世时的合法写）
            DiscoveryLedgerResult result = roundGate.commitIfActive(() -> {
                DiscoveryLedgerResult committed = ledgerUpsertService.apply(
                        code, diff, ledgerByRoot, properties.getAnchorBatchSize());
                chunkRepository.markScanSuccess(code, task.getPath(), scan.size());
                if (studyLevel && scan.size() > properties.getChunkEntryLimit()) {
                    // 常规上限与天花板之间放行的检查层块：留痕供巡检。大扫昂贵
                    // （分钟级），事件写库抖动不作废已落定的成功（对齐 splitChunk
                    // 事件兜底先例）
                    try {
                        eventRepository.record(null, code, SyncEventTypes.CHUNK_OVERLIMIT_SCANNED,
                                "path=" + task.getPath() + " entries=" + scan.size()
                                        + " limit=" + properties.getChunkEntryLimit()
                                        + " ceiling=" + entryLimit);
                    } catch (RuntimeException eventFailure) {
                        log.warn("检查层超限放行事件留痕失败（扫描结果不受影响）: {} {} : {}",
                                code, task.getPath(), eventFailure.getMessage());
                    }
                    log.warn("检查层块条目超常规上限按天花板放行: {} {} entries={}",
                            code, task.getPath(), scan.size());
                }
                if (task.isFastlane()) {
                    // 插队扫完留痕（9-9 从分诊挪到此处）：事件出现=该块已真扫完成
                    // （last_scan_at 已前进），附捞回证据计数；失败/劈分路径不打——
                    // 失败有 chunk.scan-failed/-stalled 事件族，劈分后子块走首扫优先级
                    eventRepository.record(null, code, SyncEventTypes.CHUNK_MTIME_FASTLANE,
                            task.getFastlaneContext()
                                    + " new=" + diff.getNewStudies().size()
                                    + " changed=" + diff.getChangedStudies().size()
                                    + " appending=" + committed.getAppending());
                }
                if (task.getPriority() == 3 && (diff.getNewStudies().size() > 0
                        || diff.getChangedStudies().size() > 0 || committed.getAppending() > 0)) {
                    // 和解块 = 7 天前完整扫过的已知地盘，本应无新东西——捞到即实时层
                    // （新鲜窗/水位）漏网的显形信号，事件打标供巡检（runbook §7）；
                    // 首扫块（优先级 2）入账是常态不打标
                    eventRepository.record(null, code, SyncEventTypes.RECONCILE_NEW_EVIDENCE,
                            "path=" + task.getPath()
                                    + " new=" + diff.getNewStudies().size()
                                    + " changed=" + diff.getChangedStudies().size()
                                    + " appending=" + committed.getAppending());
                }
                return committed;
            });
            if (result == null) {
                // F3 写围栏：提交时轮已置废——扫描结果属已作废的旧轮，不落账
                // 不计块失败（非块自身问题）、不进 tally（轮已失败），下轮重扫
                log.warn("扫描完成但轮已置废，写围栏拦截落账（下轮重扫）: {} {} entries={}",
                        code, task.getPath(), scan.size());
                metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
                return;
            }
            // tally 写点全部持锁（块并行时波内并发调用；串行路径无竞争零开销）
            synchronized (tally) {
                accumulate(tally, scan, grouped, inspected, diff, result, profile);
            }
            metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=success");
        } catch (RemoteScanLimitException e) {
            if (!roundGate.isActive()) {
                // 外审 R3 写栅栏：轮已取消，劈分/终态/失败计数都不落（下轮重试）
                log.warn("块超限处理被轮取消拦截，不落账（下轮重试）: {} {}",
                        code, task.getPath());
                metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
                return;
            }
            try {
                if (task.getDepth() < settings.getStudyDirDepth()) {
                    splitChunk(task, endpoint, chunkAbsolute, code, "entry-limit", roundGate);
                    synchronized (tally) {
                        tally.splitChunks++;
                    }
                    metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=split");
                } else {
                    if (roundGate.commitIfActive(() -> {
                        chunkRepository.markFailed(code, task.getPath());
                        eventRepository.record(null, code, SyncEventTypes.CHUNK_SCAN_FAILED,
                                "path=" + task.getPath()
                                        + " reason=entry-limit-at-study-depth"
                                        + " limit=" + entryLimit);
                        return Boolean.TRUE;
                    }) == null) {
                        // F3 写围栏：取消落地于检查层终态写入前——不落（下轮重试）
                        log.warn("检查层终态落账被轮取消拦截（下轮重试）: {} {}",
                                code, task.getPath());
                        metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
                        return;
                    }
                    synchronized (tally) {
                        tally.failedChunks++;
                    }
                    log.error("块在检查层仍超条目上限，转 FAILED 待人工复位: {} {} limit={}",
                            code, task.getPath(), entryLimit);
                    metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=failed");
                }
            } catch (RuntimeException splitFailure) {
                if (splitFailure instanceof RoundAbortedException) {
                    // F3：轮取消独立传播——劈分中止不是块失败，不进 fail_count
                    log.warn("劈分被轮取消中止，不落账（下轮重试）: {} {}: {}",
                            code, task.getPath(), splitFailure.getMessage());
                    metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
                    return;
                }
                // 劈分中途失败（子块建行/父块退役未落定，如 FTP 抖动）：按普通块
                // 失败落账，下轮重试；退役已落定后的事件失败在 splitChunk 内部
                // 消化，不会进入本分类
                if (markChunkFailure(code, task, chunkRows, splitFailure, roundGate)) {
                    synchronized (tally) {
                        tally.failedChunks++;
                    }
                    metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=failed");
                } else {
                    metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
                }
            }
        } catch (RuntimeException e) {
            if (!roundGate.isActive()) {
                // 外审 R3 写栅栏：轮已取消，劈分/失败计数/事件都不落（下轮重试）；
                // 失败若由 shutdownNow 中断引起也不是块自身问题，不污染 fail_count
                log.warn("块失败处理被轮取消拦截，不落账（下轮重试）: {} {}: {}",
                        code, task.getPath(), String.valueOf(e));
                metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
                return;
            }
            // 10-16 xxx10 巨块西西弗斯环根治：条目上限内的大块在 XXX10FTP 列举速度
            // 下看门狗帽内跑不完，每轮必杀 fc++ 永无成——连续失败达阈值且劈有
            // 可劈时改走劈分（看门狗每杀一次都变成进展），不再无脑重试；
            // 劈分失败回落普通失败路径（fc 继续走、STALLED 告警语义不变）
            if (task.getDepth() < settings.getStudyDirDepth()
                    && priorFailCount(task, chunkRows) + 1
                            >= properties.getChunkSplitAfterFailures()) {
                try {
                    splitChunk(task, endpoint, chunkAbsolute, code, "repeated-failure", roundGate);
                    synchronized (tally) {
                        tally.splitChunks++;
                    }
                    metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=split");
                    return;
                } catch (RuntimeException splitFailure) {
                    if (splitFailure instanceof RoundAbortedException) {
                        // F3：轮取消独立传播——劈分中止不是块失败，不进 fail_count
                        log.warn("劈分被轮取消中止，不落账（下轮重试）: {} {}: {}",
                                code, task.getPath(), splitFailure.getMessage());
                        metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
                        return;
                    }
                    if (markChunkFailure(code, task, chunkRows, splitFailure, roundGate)) {
                        synchronized (tally) {
                            tally.failedChunks++;
                        }
                        metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=failed");
                    } else {
                        metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
                    }
                    return;
                }
            }
            if (markChunkFailure(code, task, chunkRows, e, roundGate)) {
                synchronized (tally) {
                    tally.failedChunks++;
                }
                metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=failed");
            } else {
                metrics.increment("sync_chunk_scan_total", "hospital=" + code, "outcome=abandoned");
            }
        }
    }

    /** 自动劈分：子目录逐个建新块（更深一层），本块退役 SPLIT，事件留痕。
     *  触发源有二：条目超限（v6.1）与连续失败达阈值（10-16 巨块西西弗斯环），
     *  reason 区分留痕。markSplit 落定后的事件留痕失败只告警不上抛
     *  （2026-09-23 外审 P2）——退役父块不再进扫描集，上抛会被外层按
     *  "劈分中途失败"分类，把 fail_count 加回 SPLIT 行且永无清零路径
     *  （失败面巡检永久误报）；劈分事实以块表为准，事件缺失由本日志补位。
     *  F3 写围栏：入口旁判＋子目录列举在栏外（慢 FTP 读不占互斥）；建子
     *  块/父块退役/事件持读锁一次提交——列举中途取消不再产生半套子块。
     *  半途取消以 RoundAbortedException 独立传播（F3：取消不是块失败，
     *  外层按轮取消处置不进 fail_count；父块未退役，下轮重走） */
    private void splitChunk(ChunkTask task, FtpEndpoint endpoint, String chunkAbsolute,
                            String hospitalCode, String reason, ScanRoundGate roundGate) {
        if (!roundGate.isActive()) {
            throw new RoundAbortedException("轮已取消，劈分中止（下轮重试）: "
                    + hospitalCode + " " + task.getPath());
        }
        // 子目录列举在栏外：网络读不阻塞取消方 invalidate 的写锁
        java.util.List<RemoteFileSnapshot> entries =
                remoteFileRepository.listDirectory(endpoint, chunkAbsolute);
        Integer children = roundGate.commitIfActive(() -> {
            int created = 0;
            for (RemoteFileSnapshot entry : entries) {
                if (entry.isDirectory()) {
                    chunkRepository.ensureChunk(hospitalCode,
                            task.getPath() + "/" + lastSegment(entry), task.getDepth() + 1);
                    created++;
                }
            }
            chunkRepository.markSplit(hospitalCode, task.getPath());
            try {
                eventRepository.record(null, hospitalCode, SyncEventTypes.CHUNK_SPLIT,
                        "path=" + task.getPath() + " children=" + created
                                + " limit=" + properties.getChunkEntryLimit()
                                + " reason=" + reason);
            } catch (RuntimeException eventFailure) {
                log.error("块劈分退役已落定但事件留痕失败（劈分结果不受影响）: {} {} : {}",
                        hospitalCode, task.getPath(), eventFailure.getMessage());
            }
            return created;
        });
        if (children == null) {
            throw new RoundAbortedException("轮已取消，劈分中止（子块未建/父块未退役，下轮重试）: "
                    + hospitalCode + " " + task.getPath());
        }
        log.warn("块自动劈分（{}）: {} {} -> {} 子块", reason, hospitalCode, task.getPath(), children);
    }

    /** 轮前快照里该块已有的连续失败数（无行/无计数 = 0；本轮 +1 后再比较阈值） */
    private static int priorFailCount(ChunkTask task, Map<String, ScanChunk> chunkRows) {
        ScanChunk prior = chunkRows.get(task.getPath());
        return prior == null || prior.getFailCount() == null ? 0 : prior.getFailCount();
    }

    /** 单块失败落账：计数进块表；事件按首次/每 50 次节流防刷库。
     *  F3 写围栏：markScanFailure 与事件持读锁提交，置废后不落（取消不是
     *  块失败，不污染 fail_count）；返回是否已落账（false=被围栏拦截） */
    private boolean markChunkFailure(String code, ChunkTask task, Map<String, ScanChunk> chunkRows,
                                     RuntimeException e, ScanRoundGate roundGate) {
        final int fails = priorFailCount(task, chunkRows) + 1;
        if (roundGate.commitIfActive(() -> {
            chunkRepository.markScanFailure(code, task.getPath());
            if (fails == CHUNK_STALL_ALERT_THRESHOLD) {
                // 连续失败达阈值（瞬时值精确命中一次，不重复）：确定性故障的人工介入
                // 信号——不升 FAILED 终态，失败原因按异常类型区分不了瞬态/确定性，
                // 终态化会误伤可自愈的 FTP 抖动（详见 CHUNK_SCAN_STALLED 注释）
                eventRepository.record(null, code, SyncEventTypes.CHUNK_SCAN_STALLED,
                        "path=" + task.getPath() + " reason=" + e.getClass().getSimpleName()
                                + " failCount=" + fails);
            }
            if (fails == 1 || fails % 50 == 0) {
                eventRepository.record(null, code, SyncEventTypes.CHUNK_SCAN_FAILED,
                        "path=" + task.getPath() + " reason=" + e.getClass().getSimpleName()
                                + " failCount=" + fails);
            }
            return Boolean.TRUE;
        }) == null) {
            log.warn("块失败落账被轮取消拦截（下轮重试）: {} {}", code, task.getPath());
            return false;
        }
        log.warn("块扫描失败（其余块照常）: {} {} : {}", code, task.getPath(), e.getMessage());
        return true;
    }

    /** F3：轮取消的独立传播形态——外层「劈分中途失败」/普通失败 catch 捕获后
     *  按轮取消处置（不落账、不进 fail_count），不再被当块失败转成 fail_count */
    private static final class RoundAbortedException extends RuntimeException {
        RoundAbortedException(String message) {
            super(message);
        }
    }

    /**
     * 增量过滤（4.4 "水位外"，PR-V6a 收紧为不变量 §21 #28）：归组后按检查目录裁剪，
     * 台账不存在的目录（未知自然键）整目录放行——水位只优化已知对象的重复扫描，
     * 永远不得把未知键挡在 diff/upsert 之外，否则该目录永久漏发现。
     * 已知目录内沿用文件级双判据：路径字典序越过水位
     * （目录 + "/" + 相对路径，与水位同为相对发现根口径），或可信 mtime 晚于水位。
     * 已知键集按块前缀取（LIKE 前缀匹配、通配符字面量已转义，v6.1——
     * 避免逐轮拉全院键集）。
     */
    private StudyScan filterGroupsByWatermark(String code, StudyScan grouped, ScanCursor cursor,
                                              HospitalProfile profile, String chunkPath,
                                              boolean chunkAtStudyDepth) {
        String watermarkPath = cursor.getWatermarkPath();
        LocalDateTime watermarkMtime = cursor.getWatermarkMtime();
        Instant mtimeBound = watermarkMtime == null ? null
                : watermarkMtime.atZone(clock.getZone()).toInstant();
        boolean trustedMtime = profile.isTrustedModifiedTime();
        Set<String> knownRoots = jobRepository.selectKnownRoots(code, chunkPath + "/");
        // 平面型医院块深=检查深：键=chunkPath 本身的台账行被 LIKE 'chunkPath%'
        // 前缀匹配漏掉（前缀集只含子键），会被当未知目录整目录放行——幂等无害
        // 但每轮重扫；精确点查补判（不改仓储返回集——可变性不在契约内）
        boolean chunkRootKnown = chunkAtStudyDepth
                && (knownRoots.contains(chunkPath)
                        || jobRepository.findByHospitalRoot(code, chunkPath).isPresent());
        Map<String, List<StudyFileFact>> kept = new TreeMap<String, List<StudyFileFact>>();
        for (Map.Entry<String, List<StudyFileFact>> entry : grouped.getStudies().entrySet()) {
            String root = entry.getKey();
            boolean rootKnown = knownRoots.contains(root)
                    || (chunkRootKnown && root.equals(chunkPath));
            if (!rootKnown) {
                kept.put(root, entry.getValue()); // 未知键：必须进本轮 diff/upsert
                continue;
            }
            List<StudyFileFact> tail = new ArrayList<StudyFileFact>();
            for (StudyFileFact fact : entry.getValue()) {
                String path = root + "/" + fact.getRelativePath();
                boolean pastPath = watermarkPath == null || path.compareTo(watermarkPath) > 0;
                boolean freshMtime = trustedMtime && mtimeBound != null
                        && fact.getModifiedTime() != null
                        && fact.getModifiedTime().isAfter(mtimeBound);
                if (pastPath || freshMtime) {
                    tail.add(fact);
                }
            }
            if (!tail.isEmpty()) {
                kept.put(root, tail);
            } else if (entry.getValue().isEmpty()) {
                // 源端真空（非水位裁剪）：空桶必须过 diff——REGISTERED 目录被清空
                // 的处置信号（转 APPENDING）在增量轮不能被水位过滤吞掉（E13）；
                // 有文件但全被水位裁掉的目录维持原丢弃语义（重复扫描优化不变）
                kept.put(root, tail);
            }
        }
        return new StudyScan(grouped.getHospitalCode(), grouped.getDiscoveryRoot(),
                kept, grouped.getLooseFileCount());
    }

    /**
     * INCREMENTAL 块基准装载：只查本轮出现的目录（2026-09-28 批查提速，
     * 同日外审 SIX-1 收口——请求键→行的配对判等归还 SQL，见仓储
     * findByHospitalRoots：Map 键恒=请求拼写=扫描拼写，多个请求键命中
     * 同一行各自成键，ci 等价类〔重音折叠/尾随空格等〕与点查时代同口径，
     * 本服务不再做任何字符串判等）
     */
    private Map<String, SyncJob> loadLedgerTouched(String code, StudyScan grouped) {
        return jobRepository.findByHospitalRoots(code, grouped.getStudies().keySet());
    }

    private static List<Long> collectJobIds(Map<String, SyncJob> ledgerByRoot) {
        List<Long> ids = new ArrayList<Long>(ledgerByRoot.size());
        for (SyncJob job : ledgerByRoot.values()) {
            ids.add(job.getId());
        }
        return ids;
    }

    private void accumulate(RoundTally tally, List<RemoteFileSnapshot> scan, StudyScan grouped,
                            StudyScan inspected, DiscoveryDiff diff, DiscoveryLedgerResult result,
                            HospitalProfile profile) {
        tally.files += countFiles(scan);
        tally.loose += grouped.getLooseFileCount();
        tally.newStudies += diff.getNewStudies().size();
        tally.changedStudies += diff.getChangedStudies().size();
        tally.appending += result.getAppending();
        tally.revived += result.getRevived();
        tally.refreshed += result.getRefreshed();
        tally.anchored += result.getAnchored();
        tally.pathReuse += diff.getPathReuseCount();
        tally.held += diff.getManuallyHeldCount();
        tally.successChunks++;
        for (String root : inspected.getStudies().keySet()) {
            if (tally.maxRoot == null || root.compareTo(tally.maxRoot) > 0) {
                tally.maxRoot = root;
            }
        }
        if (profile.isTrustedModifiedTime()) {
            for (List<StudyFileFact> facts : inspected.getStudies().values()) {
                for (StudyFileFact fact : facts) {
                    if (fact.getModifiedTime() != null
                            && (tally.maxMtime == null
                            || fact.getModifiedTime().isAfter(tally.maxMtime))) {
                        tally.maxMtime = fact.getModifiedTime();
                    }
                }
            }
        }
    }

    private static String lastSegment(RemoteFileSnapshot entry) {
        String path = entry.getKey().getRemoteRelativePath();
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    // ==================== 轮收尾 ====================

    /** 轮级水位条件推进：取本轮成功块检视集的最大检查目录（严格大于才推进） */
    private void advanceRound(String code, RoundTally tally) {
        if (tally.maxRoot == null) {
            return;
        }
        LocalDateTime maxMtime = null;
        if (tally.maxMtime != null) {
            maxMtime = LocalDateTime.ofInstant(tally.maxMtime, clock.getZone());
        }
        if (cursorRepository.advanceWatermark(code, tally.maxRoot, maxMtime)) {
            eventRepository.record(null, code, SyncEventTypes.WATERMARK_ADVANCED, "chunks=true");
        }
    }

    private void emitEvents(String code, ScanMode mode, Enumeration enumeration,
                            int selectedCount, RoundTally tally) {
        if (tally.files == 0 && tally.loose == 0 && tally.failedChunks == 0
                && (selectedCount > 0 || enumeration.getChunks().isEmpty())) {
            // 本轮扫了块却零文件 / 或发现根下无任何块——发现层自身故障信号
            // （全部块近期已扫过的稳态轮不在此列：没有未扫对象≠树空了；
            //  选中块全失败的轮也不在此列：零文件是失败不是树空，已由
            //  chunk.scan-failed/stalled 事件承载，混报会误导巡检）
            eventRepository.record(null, code, SyncEventTypes.SCAN_EMPTY_DISCOVERY,
                    "mode=" + mode.name().toLowerCase());
        }
        eventRepository.record(null, code, SyncEventTypes.SCAN_COMPLETED,
                "mode=" + mode.name().toLowerCase()
                        + " chunks=" + selectedCount
                        + " ok=" + tally.successChunks
                        + " split=" + tally.splitChunks
                        + " failed=" + tally.failedChunks
                        + " files=" + tally.files
                        + " loose=" + tally.loose
                        + " new=" + tally.newStudies
                        + " changed=" + tally.changedStudies
                        + " appending=" + tally.appending
                        + " revived=" + tally.revived
                        + " refreshed=" + tally.refreshed
                        + " anchored=" + tally.anchored
                        + " reuse=" + tally.pathReuse
                        + " held=" + tally.held);
    }

    private void emitMetrics(String code, long startNanos, RoundTally tally) {
        metrics.increment("sync_scan_total", "hospital=" + code, "outcome=success");
        metrics.add("sync_scan_duration_ms",
                (System.nanoTime() - startNanos) / 1_000_000L, "hospital=" + code);
        metrics.add("sync_discovery_new_studies", tally.newStudies, "hospital=" + code);
        metrics.add("sync_discovery_appending", tally.appending, "hospital=" + code);
        metrics.add("sync_discovery_revived", tally.revived, "hospital=" + code);
        metrics.add("sync_discovery_anchored", tally.anchored, "hospital=" + code);
    }

    private static int countFiles(List<RemoteFileSnapshot> scan) {
        int files = 0;
        for (RemoteFileSnapshot entry : scan) {
            if (!entry.isDirectory()) {
                files++;
            }
        }
        return files;
    }

    private static Map<String, ScanChunk> indexChunks(List<ScanChunk> rows) {
        Map<String, ScanChunk> byPath = new HashMap<String, ScanChunk>();
        for (ScanChunk row : rows) {
            byPath.put(row.getChunkPath(), row);
        }
        return byPath;
    }

    private static Set<String> splitPaths(Map<String, ScanChunk> rows) {
        Set<String> splits = new HashSet<String>();
        for (ScanChunk row : rows.values()) {
            if (row.isSplit()) {
                splits.add(row.getChunkPath());
            }
        }
        return splits;
    }

    /** 一级目录白名单：配置层已归一化，这里只做空值防御（空集 = 全部下钻） */
    private static Set<String> topDirInclude(HospitalProfile.DiscoverySettings settings) {
        List<String> include = settings.getTopDirInclude();
        return include == null || include.isEmpty()
                ? Collections.<String>emptySet() : new HashSet<String>(include);
    }

    private static long elapsedSeconds(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000_000L;
    }

    /** 端点根整体或 endpointRoot + "/" + discoveryRoot；越界由 scanTree 拒绝 */
    private static String scanRootAbsolute(FtpEndpoint endpoint, String discoveryRoot) {
        String endpointRoot = endpoint.getRemoteRoot();
        if (discoveryRoot.isEmpty()) {
            return endpointRoot;
        }
        return "/".equals(endpointRoot) ? "/" + discoveryRoot : endpointRoot + "/" + discoveryRoot;
    }

    /** 发现根规范化：先去首尾空白（配置手误带空格时，trim 在去斜杠之后会
     * 残留前导斜杠致归组前缀全失配——整院静默零发现）、反斜杠统一、去前后
     * 斜杠；空 = 端点根整体 */
    private static String normalizeRelative(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().replace('\\', '/').replaceAll("^/+", "").replaceAll("/+$", "");
    }

    // ==================== 值对象 ====================

    /** 分诊产物：块路径/深度 + 优先级 + 是否整块重扫语义 + 类内排序键
     *  + 插队触发上下文（null = 非插队块） */
    private static final class ChunkTask {

        private final String path;
        private final int depth;
        private final int priority;
        private final boolean fullSemantics;
        private final String orderKey;
        private final String fastlaneContext;

        private ChunkTask(String path, int depth, int priority,
                          boolean fullSemantics, String orderKey, String fastlaneContext) {
            this.path = path;
            this.depth = depth;
            this.priority = priority;
            this.fullSemantics = fullSemantics;
            this.orderKey = orderKey;
            this.fastlaneContext = fastlaneContext;
        }

        private String getPath() {
            return path;
        }

        private int getDepth() {
            return depth;
        }

        private int getPriority() {
            return priority;
        }

        private boolean isFullSemantics() {
            return fullSemantics;
        }

        private String getOrderKey() {
            return orderKey;
        }

        private boolean isFastlane() {
            return fastlaneContext != null;
        }

        private String getFastlaneContext() {
            return fastlaneContext;
        }
    }

    /** 单轮累计（事件/指标/水位推进的输入） */
    private static final class RoundTally {

        private int startedChunks;
        private int successChunks;
        private int splitChunks;
        private int failedChunks;
        private int files;
        private int loose;
        private int newStudies;
        private int changedStudies;
        private int appending;
        private int revived;
        private int refreshed;
        private int anchored;
        private int pathReuse;
        private int held;
        private String maxRoot;
        private Instant maxMtime;

        private RoundTally(int enumerationLoose) {
            this.loose = enumerationLoose;
        }
    }
}
