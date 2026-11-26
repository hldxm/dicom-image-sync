package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.download.LedgerDownloadService;
import com.ykys.dicomparser.application.support.ExamExecutionGuard;
import com.ykys.dicomparser.application.support.HospitalConcurrencyLimiter;
import com.ykys.dicomparser.application.support.RetryBackoffRegistry;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncFilesystemProperties;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.DownloadJobResult;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncJobRepository.ClaimReceipt;
import com.ykys.dicomparser.testsupport.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 下载分发器（代码设计 6.1，v6）：台账领取、容量、退避跳过与并发租约 */
class DownloadDispatcherTest {

    private static final Instant NOW = Instant.parse("2026-08-28T01:00:00Z");

    @TempDir
    Path tempDir;

    private SyncJobRepository jobRepository;
    private SyncEventRepository eventRepository;
    private ExamExecutionGuard executionGuard;
    private HospitalConcurrencyLimiter concurrencyLimiter;
    private RetryBackoffRegistry retryBackoffRegistry;
    private com.ykys.dicomparser.application.support.ObservationRegistry observationRegistry;
    private com.ykys.dicomparser.application.support.SourceObservationRegistry sourceObservationRegistry;
    private com.ykys.dicomparser.application.support.DispatchEligibilityRegistry dispatchEligibility;
    private LedgerDownloadService downloadService;
    private HospitalProfileProperties profileProperties;
    private RoleOwnershipProperties roleOwnership;
    private SyncFilesystemProperties filesystemProperties;
    private SyncRetryProperties retryProperties;
    private com.ykys.dicomparser.application.support.DrainController drainController;
    private ThreadPoolTaskExecutor executor;
    private MutableClock clock;
    private com.ykys.dicomparser.application.support.SyncMetrics metrics =
            new com.ykys.dicomparser.application.support.SyncMetrics();
    private DownloadDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        jobRepository = Mockito.mock(SyncJobRepository.class);
        eventRepository = Mockito.mock(SyncEventRepository.class);
        executionGuard = Mockito.mock(ExamExecutionGuard.class);
        concurrencyLimiter = Mockito.mock(HospitalConcurrencyLimiter.class);
        retryBackoffRegistry = Mockito.mock(RetryBackoffRegistry.class);
        observationRegistry = new com.ykys.dicomparser.application.support.ObservationRegistry();
        sourceObservationRegistry = Mockito.mock(
                com.ykys.dicomparser.application.support.SourceObservationRegistry.class);
        // 派发到期登记用真实实例（2026-09-28 到期参与调度）：defer/isEligible 行为断言
        dispatchEligibility = new com.ykys.dicomparser.application.support.DispatchEligibilityRegistry();
        downloadService = Mockito.mock(LedgerDownloadService.class);
        profileProperties = new HospitalProfileProperties();
        roleOwnership = new RoleOwnershipProperties();
        roleOwnership.getDownload().setEnabled(true);
        filesystemProperties = new SyncFilesystemProperties();
        retryProperties = new SyncRetryProperties();
        drainController = new com.ykys.dicomparser.application.support.DrainController(
                new com.ykys.dicomparser.config.SyncDrainProperties());
        clock = new MutableClock(NOW);
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("dl-test-");
        executor.initialize();
        dispatcher = new DownloadDispatcher(jobRepository, eventRepository, profileProperties,
                roleOwnership, executionGuard, concurrencyLimiter, retryBackoffRegistry,
                observationRegistry, sourceObservationRegistry, dispatchEligibility,
                downloadService, filesystemProperties, retryProperties,
                executor, clock, metrics, drainController);
        when(retryBackoffRegistry.isAllowed(anyString(), any(Instant.class))).thenReturn(true);
        configureHospital("xxx2");
    }

    @org.junit.jupiter.api.Test
    void dispatchRoundPurgesObservationRegistries() {
        // F-09：观察登记过期清理接线——保留窗口 observation-retention-hours（缺省 72h，
        // 2026-10-19 批抬升：24h 会掐断 24h 退避帽节奏下的 SOURCE_UNSTABLE 终局累计）。
        // ObservationRegistry 是 final class 不能 mock，用真实实例做行为断言
        com.ykys.dicomparser.application.support.ObservationRegistry.Type type =
                com.ykys.dicomparser.application.support.ObservationRegistry.Type.EMPTY_SOURCE;
        observationRegistry.record(type, "stale", NOW.minus(java.time.Duration.ofHours(73)), 0);
        org.junit.jupiter.api.Assertions.assertTrue(observationRegistry.current(type, "stale").isPresent());

        dispatcher.dispatchRound();

        org.junit.jupiter.api.Assertions.assertFalse(observationRegistry.current(type, "stale").isPresent(),
                "超过保留窗口的观察应被每轮清理");
        Mockito.verify(sourceObservationRegistry).purgeExpired(NOW.minus(java.time.Duration.ofHours(72)));
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    @Test
    void roleDisabledSkipsWholeRound() {
        roleOwnership.getDownload().setEnabled(false);
        dispatcher.dispatchRound();
        verifyNoInteractions(jobRepository);
    }

    @Test
    void saturatedPoolSkipsRound() throws Exception {
        // 占满线程：4 线程全忙 + 队列先填 50 → remainingCapacity = 0
        CountDownLatch blockers = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        for (int i = 0; i < 4 + 50; i++) {
            executor.execute(() -> {
                blockers.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        assertTrue(blockers.await(5, TimeUnit.SECONDS));
        dispatcher.dispatchRound();
        verifyNoInteractions(jobRepository);
        release.countDown();
    }

    @Test
    void fetchesTwiceBatchLimitAndClaimsThenProcesses() throws Exception {
        CountDownLatch done = new CountDownLatch(2);
        when(downloadService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    done.countDown();
                    return DownloadJobResult.completed();
                });
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.ENTERED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        SyncJob first = job(1, "DISCOVERED");
        SyncJob second = job(2, "READY");
        // 完成即补位：worker 收尾会再触发一轮派发——已完成的作业在生产中
        // 已离开可领集，桩按首轮返回、补位轮空窗模拟
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(first, second), Collections.emptyList());
        stubClaim(first, "DISCOVERED");
        stubClaim(second, "READY");
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setBatchLimit(1); // fetch = max(1, 1*2) = 2
        overrides.setFinalRoot(tempDir.resolve("final").toString());
        profileProperties.getHospitals().put("xxx2", overrides);

        dispatcher.dispatchRound();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        // 领取分派：DISCOVERED→OBSERVING 移动式；READY→TRANSFERRING 移动式
        verify(jobRepository).tryClaim(eq(1L), eq(SYNC_STATE("DISCOVERED")),
                eq(SYNC_STATE("OBSERVING")), nullable(Duration.class));
        verify(jobRepository).tryClaim(eq(2L), eq(SYNC_STATE("READY")),
                eq(SYNC_STATE("TRANSFERRING")), nullable(Duration.class));
        // 领取回执令牌回填后进编排
        verify(downloadService).process(eq(first), any());
        verify(downloadService).process(eq(second), any());
        // 领取事件（13.1 job.claimed）
        verify(eventRepository, Mockito.times(2)).record(any(), anyString(),
                eq("job.claimed"), anyString());
    }

    @Test
    void movingClaimRefreshesInMemoryStateBeforeProcess() throws Exception {
        // 领取后内存态必须同步（PR-V6b）：tryClaim 已把 DB 推进到 OBSERVING/TRANSFERRING，
        // 若内存态仍是段前态，process() 状态门控全跳过，段末 CAS 撞非法转移违例
        CountDownLatch done = new CountDownLatch(2);
        Map<Long, String> seenStates = new ConcurrentHashMap<>();
        when(downloadService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    SyncJob claimed = invocation.getArgument(0);
                    seenStates.put(claimed.getId(), claimed.getState());
                    done.countDown();
                    return DownloadJobResult.completed();
                });
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.ENTERED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        SyncJob first = job(1, "DISCOVERED");
        SyncJob second = job(2, "READY");
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(first, second), Collections.emptyList());
        stubClaim(first, "DISCOVERED");
        stubClaim(second, "READY");
        configureHospital("xxx2");

        dispatcher.dispatchRound();
        assertTrue(done.await(5, TimeUnit.SECONDS));

        // 编排入口看到的必须是领取后的目标态，不是段前停靠态
        assertEquals("OBSERVING", seenStates.get(1L));
        assertEquals("TRANSFERRING", seenStates.get(2L));
    }

    @Test
    void parkedStatesAreTakenOverViaAcquireLease() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        when(downloadService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    done.countDown();
                    return DownloadJobResult.completed();
                });
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.ENTERED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        SyncJob parked = job(9, "TRANSFERRING");
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(parked), Collections.emptyList());
        when(jobRepository.acquireLease(eq(9L), eq(SYNC_STATE("TRANSFERRING")),
                nullable(Duration.class))).thenReturn(Optional.of(receipt("tok-9")));

        dispatcher.dispatchRound();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        verify(jobRepository, never()).tryClaim(any(), any(), any(), any());
        verify(jobRepository).acquireLease(eq(9L), eq(SYNC_STATE("TRANSFERRING")),
                nullable(Duration.class));
    }

    @Test
    void claimMissSkipsProcessingWithoutRetry() {
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.ENTERED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        SyncJob contested = job(1, "DISCOVERED");
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(contested));
        when(jobRepository.tryClaim(any(), any(), any(), any())).thenReturn(Optional.empty());

        dispatcher.dispatchRound();
        verifyNoInteractions(downloadService); // 未领到不编排，下轮再试
    }

    @Test
    void backoffCoolingJobIsSkippedButOthersProceed() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        SyncJob cooling = job(1, "DISCOVERED");
        SyncJob ready = job(2, "DISCOVERED");
        when(downloadService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    done.countDown();
                    return DownloadJobResult.completed();
                });
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.ENTERED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(cooling, ready), Collections.emptyList());
        stubClaim(cooling, "DISCOVERED");
        stubClaim(ready, "DISCOVERED");
        when(retryBackoffRegistry.isAllowed(eq("xxx2/1"), eq(NOW))).thenReturn(false);
        when(retryBackoffRegistry.isAllowed(eq("xxx2/2"), eq(NOW))).thenReturn(true);

        dispatcher.dispatchRound();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        verify(downloadService, never()).process(eq(cooling), any());
        verify(downloadService).process(eq(ready), any());
    }

    @Test
    void deferredQuiescenceJobIsSkippedButOthersProceed() throws Exception {
        // 到期参与调度（2026-09-28）：静默未到期的候选被跳过不挡新活——
        // 与退避冷却同过滤位（submittable），到期后自动恢复领取
        CountDownLatch done = new CountDownLatch(1);
        SyncJob waiting = job(1, "OBSERVING");
        SyncJob ready = job(2, "DISCOVERED");
        when(downloadService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    done.countDown();
                    return DownloadJobResult.completed();
                });
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.ENTERED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(waiting, ready), Collections.emptyList());
        stubClaim(waiting, "OBSERVING");
        stubClaim(ready, "DISCOVERED");
        dispatchEligibility.defer("xxx2/1", NOW.plus(Duration.ofMinutes(5)));
        // xxx2/2 无登记=可提交

        dispatcher.dispatchRound();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        verify(downloadService, never()).process(eq(waiting), any());
        verify(downloadService).process(eq(ready), any());
        assertTrue(dispatchEligibility.isEligible("xxx2/1", NOW.plus(Duration.ofMinutes(5))),
                "到期即恢复领取资格");
    }

    @Test
    void completionRefillDispatchesWithoutWaitingForCron() throws Exception {
        // 完成即补位（2026-09-28）：worker 收尾立即触发一轮派发——首个作业完成后
        // 无需等下一次 cron，空出的名额即交给下一项可执行作业（单飞合并下补位轮
        // 由收尾线程自身执行；cron 兜底仍在）
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch firstRelease = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean firstFinished =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        when(downloadService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    SyncJob claimed = invocation.getArgument(0);
                    if (claimed.getId() == 1L) {
                        firstStarted.countDown();
                        firstRelease.await(5, TimeUnit.SECONDS);
                        firstFinished.set(true);
                    } else {
                        secondDone.countDown();
                    }
                    return DownloadJobResult.completed();
                });
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.ENTERED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        SyncJob first = job(1, "DISCOVERED");
        SyncJob second = job(2, "DISCOVERED");
        // cron 首轮只有 first 在窗；first 收尾触发补位轮，此时 second 才可领，
        // 且补位后离开可领集（防 second 自身收尾的补位轮无限自哺）
        AtomicInteger secondServed = new AtomicInteger();
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt())).thenAnswer(
                invocation -> {
                    if (!firstFinished.get()) {
                        return Arrays.asList(first);
                    }
                    return secondServed.getAndIncrement() == 0
                            ? Arrays.asList(second)
                            : Collections.<SyncJob>emptyList();
                });
        stubClaim(first, "DISCOVERED");
        stubClaim(second, "DISCOVERED");

        dispatcher.dispatchRound(); // cron 轮：只提交 first
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
        firstRelease.countDown(); // first 收尾 → 补位派发轮取 second
        assertTrue(secondDone.await(5, TimeUnit.SECONDS),
                "完成补位应在不等 cron 的情况下提交下一作业");
        verify(downloadService).process(eq(second), any());
    }

    @Test
    void allCoolingWindowWidensFetchUntilSubmittableFound() throws Exception {
        // P1-4 深取：领取窗口恰被退避冷却作业占满（size==fetch 且全员冷却）
        // → 按 2× 翻倍重取，直到窗口外可提交作业被捞进来；冷却项照常跳过
        CountDownLatch done = new CountDownLatch(1);
        SyncJob cooling1 = job(1, "DISCOVERED");
        SyncJob cooling2 = job(2, "DISCOVERED");
        SyncJob allowed3 = job(3, "DISCOVERED");
        AtomicBoolean allowed3Processed = new AtomicBoolean(false);
        when(downloadService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    if (((SyncJob) invocation.getArgument(0)).getId() == 3L) {
                        allowed3Processed.set(true);
                    }
                    done.countDown();
                    return DownloadJobResult.completed();
                });
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.ENTERED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        // 深取轮内按 limit 分批；allowed3 完成后（完成即补位的补位轮）已离开可领集→空窗
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt())).thenAnswer(invocation -> {
            if (allowed3Processed.get()) {
                return Collections.emptyList();
            }
            int limit = invocation.getArgument(2);
            return limit <= 2
                    ? Arrays.asList(cooling1, cooling2)
                    : Arrays.asList(cooling1, cooling2, allowed3);
        });
        stubClaim(allowed3, "DISCOVERED");
        when(retryBackoffRegistry.isAllowed(eq("xxx2/1"), eq(NOW))).thenReturn(false);
        when(retryBackoffRegistry.isAllowed(eq("xxx2/2"), eq(NOW))).thenReturn(false);
        // xxx2/3 走 setUp 默认放行
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setBatchLimit(1); // fetch = max(1, 1*2) = 2：窗口恰被两个冷却作业占满
        overrides.setFinalRoot(tempDir.resolve("final").toString());
        profileProperties.getHospitals().put("xxx2", overrides);

        dispatcher.dispatchRound();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        verify(jobRepository).selectClaimable(eq("xxx2"), any(), eq(4));
        verify(downloadService, never()).process(eq(cooling1), any());
        verify(downloadService, never()).process(eq(cooling2), any());
        verify(downloadService).process(eq(allowed3), any());
    }

    @Test
    void deepFetchWidensBeyondEightXCapWhenClogExceedsIt() throws Exception {
        // 2026-10-19 xxx1 领取窗饿死批：8× 帽（fetch=2 → 16）被 20 行冷却
        // 回灌族（READY 无终局振荡）堵死时，32× 帽后队尾可提交作业必须被
        // 捞到——帽内永不可见即 185 万 DISCOVERED 零下载形态
        CountDownLatch done = new CountDownLatch(1);
        java.util.ArrayList<SyncJob> clog = new java.util.ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            clog.add(job(i, "READY"));
        }
        SyncJob tail = job(21, "DISCOVERED");
        when(downloadService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    done.countDown();
                    return DownloadJobResult.completed();
                });
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.ENTERED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt())).thenAnswer(invocation -> {
            int limit = invocation.getArgument(2);
            if (limit <= 16) {
                // 帽内每级都恰好被冷却行填满（size==fetch），深取被迫继续翻倍
                return new java.util.ArrayList<>(clog.subList(0, limit));
            }
            java.util.ArrayList<SyncJob> wider = new java.util.ArrayList<>(clog);
            wider.add(tail);
            return wider;
        });
        stubClaim(tail, "DISCOVERED");
        for (SyncJob cooling : clog) {
            when(retryBackoffRegistry.isAllowed(eq("xxx2/" + cooling.getId()), eq(NOW)))
                    .thenReturn(false);
        }
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setBatchLimit(1); // fetch = max(1, 1*2) = 2：8×=16 < 20 行堵死
        overrides.setFinalRoot(tempDir.resolve("final").toString());
        profileProperties.getHospitals().put("xxx2", overrides);

        dispatcher.dispatchRound();
        assertTrue(done.await(5, TimeUnit.SECONDS), "队尾作业必须被 32× 深取捞到");
        verify(jobRepository).selectClaimable(eq("xxx2"), any(), eq(32));
        verify(downloadService).process(eq(tail), any());
        for (SyncJob cooling : clog) {
            verify(downloadService, never()).process(eq(cooling), any());
        }
    }

    @Test
    void exhaustedDeepFetchFallsBackToBaseWithoutSubmission() {
        // P1-4 深取取空：全院可领集就这么大且全冷却——回落原窗口空转一轮，
        // 不无限拉大查询（32× 封顶内 wider.size()<fetch 即止）
        SyncJob cooling1 = job(1, "DISCOVERED");
        SyncJob cooling2 = job(2, "DISCOVERED");
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(cooling1, cooling2)); // 任何 limit 都只有这两个
        when(retryBackoffRegistry.isAllowed(anyString(), any(Instant.class))).thenReturn(false);
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setBatchLimit(1);
        overrides.setFinalRoot(tempDir.resolve("final").toString());
        profileProperties.getHospitals().put("xxx2", overrides);

        dispatcher.dispatchRound();
        verify(jobRepository, Mockito.times(2)).selectClaimable(eq("xxx2"), any(), anyInt());
        verifyNoInteractions(downloadService);
    }

    @Test
    void guardRejectionSkipsJobWithoutLease() {
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(job(1, "DISCOVERED")));
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.OCCUPIED);

        dispatcher.dispatchRound();
        verifyNoInteractions(downloadService);
        verifyNoInteractions(concurrencyLimiter);
    }

    @Test
    void concurrencyFullExitsGuardAndSkipsHospital() {
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(job(1, "DISCOVERED")));
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.ENTERED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.empty());

        dispatcher.dispatchRound();
        verifyNoInteractions(downloadService);
        verify(executionGuard).exit(eq(ExamExecutionGuard.Namespace.DOWNLOAD), anyString(),
                anyString());
    }

    @Test
    void guardPreemptionRecordsEventAndProceeds() throws Exception {
        // 挂死加固：零返回证据开门后才强占（租约=claim-lease 实值）→
        // job.guard-preempted 事件留痕 + 照常提交编排
        CountDownLatch done = new CountDownLatch(1);
        when(downloadService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    done.countDown();
                    return DownloadJobResult.completed();
                });
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), nullable(Duration.class)))
                .thenReturn(ExamExecutionGuard.EnterResult.PREEMPTED);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt(), anyString(), nullable(Duration.class)))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        SyncJob preempted = job(1, "DISCOVERED");
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(preempted), Collections.emptyList());
        stubClaim(preempted, "DISCOVERED");
        retryProperties.setGuardPreemptQuiet(Duration.ZERO); // 门禁阈值归零：本轮即具备零返回证据
        drainController.beginBatch("download");             // 在途>0（挂死线程的泄漏在途）

        dispatcher.dispatchRound();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        verify(executionGuard).tryEnterLeased(any(), anyString(), anyString(),
                eq(Duration.ofMinutes(30))); // 开门后传的才是 claim-lease 实值
        verify(eventRepository).record(eq(1L), eq("xxx2"), eq("job.guard-preempted"), anyString());
        verify(downloadService).process(eq(preempted), any());
    }

    @Test
    void quietGateDisablesPreemptionWithoutZeroReturnEvidence() {
        // B08-0023 活锁回归钉：在途存在但静默远未超 guard-preempt-quiet（缺省 2h）
        // ——健康长下载不得被强占：租约传 null=永不强占的旧语义，OCCUPIED 跳过、无事件
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(job(1, "DISCOVERED")));
        when(executionGuard.tryEnterLeased(any(), anyString(), anyString(), isNull()))
                .thenReturn(ExamExecutionGuard.EnterResult.OCCUPIED);
        drainController.beginBatch("download"); // 在途>0：有活干，但没有零返回证据

        dispatcher.dispatchRound();
        verify(executionGuard).tryEnterLeased(any(), anyString(), anyString(), isNull());
        verify(eventRepository, never()).record(any(), anyString(),
                eq("job.guard-preempted"), anyString());
        verifyNoInteractions(concurrencyLimiter);
        verifyNoInteractions(downloadService);
    }

    @Test
    void stalledInFlightAnnouncesEventOncePerEpisode() throws Exception {
        // 挂死加固：在途泄漏（挂死线程永不 endBatch）+ 零返回超阈值 →
        // download.dispatch-stalled 单次公告，同停滞期不刷屏
        retryProperties.setDownloadStalledQuiet(Duration.ofMillis(60));
        dispatcher.dispatchRound(); // 首轮：静默窗口基准
        drainController.beginBatch("download"); // 模拟挂死线程的泄漏在途
        Thread.sleep(100);
        dispatcher.dispatchRound(); // 超阈值 → 公告
        dispatcher.dispatchRound(); // 同一停滞期 → 不重复
        verify(eventRepository, Mockito.times(1)).record(Mockito.isNull(), eq("SYSTEM"),
                eq("download.dispatch-stalled"),
                org.mockito.ArgumentMatchers.contains("inFlight=1"));
    }

    @Test
    void idleRoundsNeverAnnounceStall() throws Exception {
        // 无在途不告警：空闲（无作业可领）不是停滞
        retryProperties.setDownloadStalledQuiet(Duration.ofMillis(60));
        dispatcher.dispatchRound(); // 首轮基准
        Thread.sleep(100);
        dispatcher.dispatchRound();
        verify(eventRepository, never()).record(any(), anyString(),
                eq("download.dispatch-stalled"), anyString());
    }

    @Test
    void diskAboveHighWatermarkSkipsHospital() {
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setFinalRoot(tempDir.toString()); // 已存在目录
        profileProperties.getHospitals().put("xxx2", overrides);
        filesystemProperties.setHighWatermarkPercent(0); // 任意使用率都视为高于水位

        dispatcher.dispatchRound();
        verifyNoInteractions(jobRepository);
        verifyNoInteractions(downloadService);
    }

    @Test
    void missingFinalRootSkipsHospital() {
        profileProperties.getHospitals().remove("xxx2"); // 无 finalRoot 覆盖

        dispatcher.dispatchRound();
        verifyNoInteractions(jobRepository);
    }

    @Test
    void hospitalNotOwnedByRoleIsSkipped() {
        roleOwnership.getDownload().getHospitals().add("xxx3"); // 只接管 xxx3

        dispatcher.dispatchRound();
        verifyNoInteractions(jobRepository);
    }

    // ==================== 夹具 ====================

    private static com.ykys.dicomparser.domain.model.SyncJobState SYNC_STATE(String name) {
        return com.ykys.dicomparser.domain.model.SyncJobState.valueOf(name);
    }

    private void stubClaim(SyncJob job, String state) {
        when(jobRepository.tryClaim(eq(job.getId()), eq(SYNC_STATE(state)), any(), any()))
                .thenReturn(Optional.of(receipt("tok-" + job.getId())));
    }

    private ClaimReceipt receipt(String token) {
        return new ClaimReceipt(token, LocalDateTime.now().plusMinutes(30));
    }

    private void configureHospital(String code) {
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setFinalRoot(tempDir.resolve("final").toString());
        profileProperties.getHospitals().put(code, overrides);
    }

    private SyncJob job(long id, String state) {
        SyncJob job = new SyncJob();
        job.setId(id);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot("st/a");
        job.setState(state);
        return job;
    }
}
