package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.registration.RegistrationExamService;
import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.application.support.ExamExecutionGuard;
import com.ykys.dicomparser.application.support.HospitalConcurrencyLimiter;
import com.ykys.dicomparser.application.support.RetryBackoffRegistry;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncDrainProperties;
import com.ykys.dicomparser.config.SyncExecutorProperties;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.RegistrationExamResult;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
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
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 注册分发器（代码设计 7.1 / 9.2，v6）：{PARSED, REGISTERING} 领取、
 * 静默窗口未放行不领取不写消息、院内码门禁、退避与防重跳过、
 * 并发满停院、异常不断批、容量耗尽停轮。
 */
class RegistrationDispatcherTest {

    private static final Instant NOW = Instant.parse("2026-08-26T01:00:00Z");

    @TempDir
    Path tempDir;

    private SyncJobRepository jobRepository;
    private SyncEventRepository eventRepository;
    private ExamExecutionGuard executionGuard;
    private HospitalConcurrencyLimiter concurrencyLimiter;
    private RetryBackoffRegistry retryBackoffRegistry;
    private RegistrationExamService registrationService;
    private HospitalProfileProperties profileProperties;
    private RoleOwnershipProperties roleOwnership;
    private ThreadPoolTaskExecutor executor;
    private SyncExecutorProperties executorProperties;
    private MutableClock clock;
    private SyncMetrics metrics = new SyncMetrics();
    private RegistrationDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        jobRepository = Mockito.mock(SyncJobRepository.class);
        eventRepository = Mockito.mock(SyncEventRepository.class);
        executionGuard = Mockito.mock(ExamExecutionGuard.class);
        concurrencyLimiter = Mockito.mock(HospitalConcurrencyLimiter.class);
        retryBackoffRegistry = Mockito.mock(RetryBackoffRegistry.class);
        registrationService = Mockito.mock(RegistrationExamService.class);
        profileProperties = new HospitalProfileProperties();
        roleOwnership = new RoleOwnershipProperties();
        roleOwnership.getRegistration().setEnabled(true);
        clock = new MutableClock(NOW);
        executorProperties = new SyncExecutorProperties();
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("reg-test-");
        executor.initialize();
        dispatcher = new RegistrationDispatcher(jobRepository, eventRepository,
                profileProperties, roleOwnership, executionGuard, concurrencyLimiter,
                retryBackoffRegistry, registrationService, new SyncRetryProperties(),
                executor, clock, metrics, new DrainController(new SyncDrainProperties()),
                executorProperties);
        when(retryBackoffRegistry.isAllowed(anyString(), any(Instant.class))).thenReturn(true);
        when(executionGuard.tryEnter(any(), anyString())).thenReturn(true);
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt()))
                .thenReturn(Optional.of(Mockito.mock(HospitalConcurrencyLimiter.Lease.class)));
        configureHospital();
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    @Test
    void roleDisabledSkipsWholeRound() {
        roleOwnership.getRegistration().setEnabled(false);
        dispatcher.dispatchRound();
        verifyNoInteractions(jobRepository);
    }

    @Test
    void hospitalWithoutOracleIdIsSkipped() {
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        profileProperties.getHospitals().put("xxx2", overrides);
        dispatcher.dispatchRound();
        verifyNoInteractions(jobRepository);
    }

    @Test
    void hospitalOutsideRoleCoverageIsSkipped() {
        roleOwnership.getRegistration().getHospitals().add("xxx3");
        dispatcher.dispatchRound();
        verifyNoInteractions(jobRepository);
    }

    @Test
    void parsedJobWithinQuietWindowIsNotClaimedAndStaysSilent() throws Exception {
        SyncJob waiting = job(1, "PARSED");
        waiting.setStableSince(anchorSecondsAgo(30)); // 默认 1 分钟窗口内
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(waiting));

        dispatcher.dispatchRound();
        awaitQuiescence();

        // 9.2 矩阵：窗口未到期 = 不领取、不写消息、不进编排
        verify(jobRepository, never()).tryClaim(anyLong(), any(SyncJobState.class),
                any(SyncJobState.class), any(Duration.class));
        verify(registrationService, never()).process(any(SyncJob.class), any());
        verify(eventRepository, never()).record(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void parsedJobWithoutAnchorIsNotClaimed() throws Exception {
        SyncJob noAnchor = job(1, "PARSED");
        noAnchor.setStableSince(null); // 锚点未建：等锚定轮
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(noAnchor));

        dispatcher.dispatchRound();
        awaitQuiescence();

        verify(jobRepository, never()).tryClaim(anyLong(), any(SyncJobState.class),
                any(SyncJobState.class), any(Duration.class));
        verify(registrationService, never()).process(any(SyncJob.class), any());
    }

    @Test
    void expiredQuietWindowClaimsParsedJobAndProcesses() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    done.countDown();
                    return RegistrationExamResult.completed();
                });
        SyncJob ready = job(1, "PARSED");
        ready.setStableSince(anchorMinutesAgo(5));
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(ready));
        HospitalProfileProperties.Overrides overrides = hospitalOverrides();
        overrides.setQuietWindow(Duration.ofMinutes(1)); // 5 分钟前锚点已过期
        profileProperties.getHospitals().put("xxx2", overrides);
        stubParsedClaim(ready);

        dispatcher.dispatchRound();
        assertTrue(done.await(30, TimeUnit.SECONDS));
        verify(jobRepository).tryClaim(eq(1L), eq(SyncJobState.PARSED),
                eq(SyncJobState.REGISTERING), any(Duration.class));
        verify(eventRepository).record(eq(1L), eq("xxx2"),
                eq(SyncEventTypes.JOB_CLAIMED), contains("register"));
    }

    @Test
    void registeringJobIsTakenOverByLease() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    done.countDown();
                    return RegistrationExamResult.completed();
                });
        SyncJob crashed = job(9, "REGISTERING"); // 崩溃恢复：同态接管
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(crashed));
        when(jobRepository.acquireLease(eq(9L), eq(SyncJobState.REGISTERING),
                any(Duration.class))).thenReturn(Optional.of(receipt("tok-9")));

        dispatcher.dispatchRound();
        assertTrue(done.await(30, TimeUnit.SECONDS));
        verify(jobRepository).acquireLease(eq(9L), eq(SyncJobState.REGISTERING),
                any(Duration.class));
        verify(jobRepository, never()).tryClaim(anyLong(), any(SyncJobState.class),
                any(SyncJobState.class), any(Duration.class));
    }

    @Test
    void claimedParsedJobEntersProcessWithRegisteringInMemoryState() throws Exception {
        // 2026-09-28 生产定案回归：移动式领取只回填令牌不回写内存态时，编排
        // fencing 断言按陈旧 PARSED 近瞬 waiting 且消息写入被 updateMessageIfChanged
        // 的 state 守卫拦成 0 行——作业持活租约对调度隐形至 claim-lease 过期，
        // 每笔首注册被罚一个租约期的排队。领取成功后必须同步回写内存态
        // （下载侧 DownloadDispatcher PR-V6b 同款，当年漏了注册侧）
        AtomicReference<String> stateSeenByProcess = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    stateSeenByProcess.set(((SyncJob) invocation.getArgument(0)).getState());
                    done.countDown();
                    return RegistrationExamResult.completed();
                });
        SyncJob ready = job(1, "PARSED");
        ready.setStableSince(anchorMinutesAgo(5));
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(ready));
        HospitalProfileProperties.Overrides overrides = hospitalOverrides();
        overrides.setQuietWindow(Duration.ofMinutes(1));
        profileProperties.getHospitals().put("xxx2", overrides);
        stubParsedClaim(ready);

        dispatcher.dispatchRound();
        assertTrue(done.await(30, TimeUnit.SECONDS));
        assertEquals(SyncJobState.REGISTERING.name(), stateSeenByProcess.get());
    }

    @Test
    void claimMissAbortsSilently() throws Exception {
        SyncJob raced = job(1, "PARSED");
        raced.setStableSince(anchorMinutesAgo(30));
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(raced));
        when(jobRepository.tryClaim(eq(1L), eq(SyncJobState.PARSED),
                eq(SyncJobState.REGISTERING), any(Duration.class)))
                .thenReturn(Optional.empty()); // 领取竞争失败

        dispatcher.dispatchRound();
        awaitQuiescence();
        verify(registrationService, never()).process(any(SyncJob.class), any());
    }

    @Test
    void backoffCoolingJobIsSkippedButOthersProceed() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    done.countDown();
                    return RegistrationExamResult.completed();
                });
        SyncJob cooling = expiredParsedJob(1);
        SyncJob ready = expiredParsedJob(2);
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(cooling, ready));
        when(retryBackoffRegistry.isAllowed(eq("xxx2/1"), eq(NOW))).thenReturn(false);
        when(retryBackoffRegistry.isAllowed(eq("xxx2/2"), eq(NOW))).thenReturn(true);
        stubParsedClaim(ready);

        dispatcher.dispatchRound();
        assertTrue(done.await(30, TimeUnit.SECONDS));
        verify(registrationService, never()).process(eq(cooling), any());
        verify(registrationService).process(eq(ready), any());
    }

    @Test
    void guardRejectionSkipsJob() throws Exception {
        SyncJob busy = expiredParsedJob(1);
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(busy));
        when(executionGuard.tryEnter(any(), anyString())).thenReturn(false);

        dispatcher.dispatchRound();
        awaitQuiescence();
        verify(registrationService, never()).process(any(SyncJob.class), any());
    }

    @Test
    void concurrencyFullStopsHospitalRound() throws Exception {
        SyncJob first = expiredParsedJob(1);
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(first));
        when(concurrencyLimiter.tryAcquire(anyString(), anyInt()))
                .thenReturn(Optional.empty()); // 每院并发恒 1：已满

        dispatcher.dispatchRound();
        awaitQuiescence();
        verify(registrationService, never()).process(any(SyncJob.class), any());
    }

    @Test
    void channelCodesShareParentHospitalRegistrationPermit() throws Exception {
        // 同院通道拆码共享医院本体并发许可（20260918 审核 R2）：xxx5 本体许可
        // 满时 xxx5_ct/xxx5_dr 都必须让位——否则同院跨通道并发查后插会双写 Oracle
        profileProperties.getHospitals().put("xxx5_ct", hospitalOverrides());
        profileProperties.getHospitals().put("xxx5_dr", hospitalOverrides());
        SyncJob ctJob = expiredParsedJob(1);
        ctJob.setHospitalCode("xxx5_ct");
        SyncJob drJob = expiredParsedJob(2);
        drJob.setHospitalCode("xxx5_dr");
        when(jobRepository.selectClaimable(eq("xxx5_ct"), any(), anyInt()))
                .thenReturn(Collections.singletonList(ctJob));
        when(jobRepository.selectClaimable(eq("xxx5_dr"), any(), anyInt()))
                .thenReturn(Collections.singletonList(drJob));
        when(concurrencyLimiter.tryAcquire(eq("register:xxx5"), anyInt()))
                .thenReturn(Optional.empty()); // 本体码许可已满

        dispatcher.dispatchRound();
        awaitQuiescence();

        // 限流 key 必须是命名空间+归并后的医院本体码（两通道各尝试一次，均让位）
        verify(concurrencyLimiter, times(2)).tryAcquire(eq("register:xxx5"), anyInt());
        verify(registrationService, never()).process(any(SyncJob.class), any());
    }

    @Test
    void downloadInitializedBucketDoesNotWidenRegistrationConcurrency() throws Exception {
        // 复审 F1（20260918）：限流器为下载/注册共享单例且首建定容量——下载侧先以
        // 上限 2 建过 xxx5 桶后，同院注册并发仍必须恒 1；共用裸 canonical key 时
        // 该容量 2 的桶会让两通道同时持证。反向（注册先建桶）不得把下载压到 1
        HospitalConcurrencyLimiter realLimiter = new HospitalConcurrencyLimiter();
        // 下载先初始化：裸通道 key、容量 2，取后即还（桶容量留存）
        realLimiter.tryAcquire("xxx5", 2).orElseThrow(AssertionError::new).close();
        RegistrationDispatcher real = dispatcherWith(realLimiter);

        profileProperties.getHospitals().put("xxx5_ct", hospitalOverrides());
        profileProperties.getHospitals().put("xxx5_dr", hospitalOverrides());
        SyncJob ctJob = expiredParsedJob(101);
        ctJob.setHospitalCode("xxx5_ct");
        SyncJob drJob = expiredParsedJob(102);
        drJob.setHospitalCode("xxx5_dr");
        when(jobRepository.selectClaimable(eq("xxx5_ct"), any(), anyInt()))
                .thenReturn(Collections.singletonList(ctJob));
        when(jobRepository.selectClaimable(eq("xxx5_dr"), any(), anyInt()))
                .thenReturn(Collections.singletonList(drJob));
        stubParsedClaim(ctJob);
        stubParsedClaim(drJob);
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    started.incrementAndGet();
                    inFlight.countDown();
                    release.await(10, TimeUnit.SECONDS); // 持证阻塞：本轮证不还
                    return RegistrationExamResult.completed();
                });

        real.dispatchRound();
        assertTrue(inFlight.await(30, TimeUnit.SECONDS), "队首通道作业应开始执行");
        assertEquals(1, started.get(), "同院注册并发恒 1：下载初始化的桶不得放宽注册");
        release.countDown();
        awaitQuiescence();

        // 反向顺序：注册桶（register:xxx5 容量 1）已建，不得污染下载通道桶——
        // xxx5 下载仍可两证并发（裸 key 独立建桶容量 2）
        HospitalConcurrencyLimiter.Lease d1 =
                realLimiter.tryAcquire("xxx5", 2).orElseThrow(AssertionError::new);
        assertTrue(realLimiter.tryAcquire("xxx5", 2).isPresent(),
                "注册先建桶不得压低下载上限");
        d1.close();
    }

    @Test
    void rotatingStartPreventsChannelStarvationUnderSustainedBacklog() throws Exception {
        // 复审 F2（20260918）：同院共享单许可下固定目录顺序会让队首通道（xxx5 CT
        // 存量 3.4 万）每轮先抢唯一许可、后序通道每轮 tryAcquire 失败即让位长期
        // 近零注册——组内轮转起点保证有积压的通道最迟 N 轮（N=通道数）必得队首；
        // 全程同院并发恒 1
        HospitalConcurrencyLimiter realLimiter = new HospitalConcurrencyLimiter();
        RegistrationDispatcher real = dispatcherWith(realLimiter);
        AtomicLong ids = new AtomicLong(200);
        for (String code : Arrays.asList("xxx5_ct", "xxx5_dr", "xxx5_mri")) {
            profileProperties.getHospitals().put(code, hospitalOverrides());
            when(jobRepository.selectClaimable(eq(code), any(), anyInt()))
                    .thenAnswer(invocation -> {
                        SyncJob job = expiredParsedJob(ids.incrementAndGet());
                        job.setHospitalCode(code);
                        stubParsedClaim(job);
                        return Collections.singletonList(job);
                    });
        }
        Set<String> executed = ConcurrentHashMap.newKeySet();
        AtomicInteger inFlightNow = new AtomicInteger();
        AtomicInteger inFlightMax = new AtomicInteger();

        int rounds = 6; // 3 通道 × 2 个完整轮转周期
        for (int round = 1; round <= rounds; round++) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            when(registrationService.process(any(SyncJob.class), any()))
                    .thenAnswer(invocation -> {
                        SyncJob job = invocation.getArgument(0);
                        executed.add(job.getHospitalCode());
                        int now = inFlightNow.incrementAndGet();
                        inFlightMax.accumulateAndGet(now, Math::max);
                        started.countDown();
                        release.await(10, TimeUnit.SECONDS);
                        inFlightNow.decrementAndGet();
                        return RegistrationExamResult.completed();
                    });
            real.dispatchRound();
            assertTrue(started.await(30, TimeUnit.SECONDS), "第 " + round + " 轮应有通道执行");
            release.countDown();
            awaitPermitRelease(realLimiter); // 上轮租约还清再进下一轮
        }

        assertTrue(executed.contains("xxx5_ct") && executed.contains("xxx5_dr")
                && executed.contains("xxx5_mri"), "每通道至少获得一次执行: " + executed);
        assertEquals(1, inFlightMax.get(), "同院注册并发恒 1");
    }

    @Test
    void busyRoundsDoNotAdvanceRotationCursor() throws Exception {
        // 复审 G1（20260918 三轮）：轮转位置按调度轮次推进而非按成功执行推进——
        // 任务耗时≈通道数×轮间隔时（注册 3min/轮、任务 6-9min 即触发），占证
        // 期间忙碌轮照推位置、空闲时刻反复落回同一轮转 offset，同一通道反复
        // 拿证、其余通道持续让位（探针实证 9 轮 counts={ct=0, dr=3, mri=0}）。
        // 修复语义：游标=上次成功提交的通道，零提交轮不消耗——忙碌轮跑满后，
        // 下一次真正可执行的必须是上次成功通道的后继
        HospitalConcurrencyLimiter realLimiter = new HospitalConcurrencyLimiter();
        RegistrationDispatcher real = dispatcherWith(realLimiter);
        List<String> channels = Arrays.asList("xxx5_ct", "xxx5_dr", "xxx5_mri");
        AtomicLong ids = new AtomicLong(300);
        for (String code : channels) {
            profileProperties.getHospitals().put(code, hospitalOverrides());
            when(jobRepository.selectClaimable(eq(code), any(), anyInt()))
                    .thenAnswer(invocation -> {
                        SyncJob job = expiredParsedJob(ids.incrementAndGet());
                        job.setHospitalCode(code);
                        stubParsedClaim(job);
                        return Collections.singletonList(job);
                    });
        }
        AtomicInteger started = new AtomicInteger();
        AtomicReference<String> firstExecuted = new AtomicReference<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    SyncJob job = invocation.getArgument(0);
                    started.incrementAndGet();
                    firstExecuted.compareAndSet(null, job.getHospitalCode());
                    firstStarted.countDown();
                    release.await(10, TimeUnit.SECONDS); // 跨轮持证：占证期间跑忙碌轮
                    return RegistrationExamResult.completed();
                });

        real.dispatchRound();
        assertTrue(firstStarted.await(30, TimeUnit.SECONDS), "首通道应开始执行");
        real.dispatchRound(); // 忙碌轮：许可被跨轮任务持有
        real.dispatchRound();
        assertEquals(1, started.get(), "忙碌轮必须零新提交（同院许可被持有）");
        release.countDown();
        awaitPermitRelease(realLimiter);

        // 许可归还后的首个调度轮：执行者=上次成功通道的后继；共振形态下
        // （按轮次推进）此处会再次落回首通道
        AtomicReference<String> nextExecuted = new AtomicReference<>();
        CountDownLatch nextStarted = new CountDownLatch(1);
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    SyncJob job = invocation.getArgument(0);
                    // 只记首个执行者：单许可允许同轮串行多个快任务，无条件 set
                    // 会被后续执行者覆盖造成误失败（四轮复审 T1）
                    nextExecuted.compareAndSet(null, job.getHospitalCode());
                    nextStarted.countDown();
                    return RegistrationExamResult.completed();
                });
        real.dispatchRound();
        assertTrue(nextStarted.await(30, TimeUnit.SECONDS), "许可空闲后应有通道执行");
        String expectedNext = channels.get(
                (channels.indexOf(firstExecuted.get()) + 1) % channels.size());
        assertEquals(expectedNext, nextExecuted.get(),
                "忙碌轮不得消耗轮转游标：下次执行=上次成功通道的后继");
        awaitPermitRelease(realLimiter);
    }

    @Test
    void crossRoundTasksStillRotateAcrossAllChannels() throws Exception {
        // 复审 G1（20260918 三轮）回归面：三通道持续有积压、每个任务跨 3 个
        // 调度轮（执行轮+2 忙碌轮）才结束——多周期后三通道都获得真实执行机会
        // （共振形态下恒同一通道）；同院并发全程恒 1，修复不得扩大注册并发
        HospitalConcurrencyLimiter realLimiter = new HospitalConcurrencyLimiter();
        RegistrationDispatcher real = dispatcherWith(realLimiter);
        AtomicLong ids = new AtomicLong(400);
        for (String code : Arrays.asList("xxx5_ct", "xxx5_dr", "xxx5_mri")) {
            profileProperties.getHospitals().put(code, hospitalOverrides());
            when(jobRepository.selectClaimable(eq(code), any(), anyInt()))
                    .thenAnswer(invocation -> {
                        SyncJob job = expiredParsedJob(ids.incrementAndGet());
                        job.setHospitalCode(code);
                        stubParsedClaim(job);
                        return Collections.singletonList(job);
                    });
        }
        Set<String> executed = ConcurrentHashMap.newKeySet();
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger inFlightNow = new AtomicInteger();
        AtomicInteger inFlightMax = new AtomicInteger();

        int cycles = 6; // 每周期 1 次执行 + 2 个忙碌轮（任务跨 3 调度轮）
        for (int cycle = 1; cycle <= cycles; cycle++) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            when(registrationService.process(any(SyncJob.class), any()))
                    .thenAnswer(invocation -> {
                        SyncJob job = invocation.getArgument(0);
                        executed.add(job.getHospitalCode());
                        executions.incrementAndGet();
                        int now = inFlightNow.incrementAndGet();
                        inFlightMax.accumulateAndGet(now, Math::max);
                        started.countDown();
                        release.await(10, TimeUnit.SECONDS);
                        inFlightNow.decrementAndGet();
                        return RegistrationExamResult.completed();
                    });
            real.dispatchRound();
            assertTrue(started.await(30, TimeUnit.SECONDS),
                    "第 " + cycle + " 周期应有通道执行");
            real.dispatchRound(); // 忙碌轮：跨轮任务持证
            real.dispatchRound();
            assertEquals(cycle, executions.get(),
                    "忙碌轮零新提交：第 " + cycle + " 周期执行数不得增长");
            release.countDown();
            awaitPermitRelease(realLimiter);
        }

        assertEquals(3, executed.size(), "三通道都获得执行机会: " + executed);
        assertEquals(1, inFlightMax.get(), "同院注册并发恒 1");
    }

    @Test
    void perHospitalConcurrencyFourParallelizesAndFifthYieldsUntilNextRound() throws Exception {
        // L1（2026-09-23 注册提速批）：registration-per-hospital-concurrency=4——同院
        // 一轮 4 笔并行执行、第 5 笔让位（许可满=本轮停止领取非失败），许可归还后
        // 下轮照常领取。缺省（=1）语义由 F1/F2/G1 族既有断言覆盖，本用例钉旋钮
        // 放大形态：并行真发生（in-flight 同时 4）且让位不丢作业
        executorProperties.setRegistrationPerHospitalConcurrency(4);
        executor.shutdown(); // 2 线程池装不下 4 笔并行，换大池（tearDown 统一关新池）
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("reg-l1-");
        executor.initialize();
        HospitalConcurrencyLimiter realLimiter = new HospitalConcurrencyLimiter();
        RegistrationDispatcher real = dispatcherWith(realLimiter);
        List<SyncJob> jobs = new ArrayList<>();
        for (long id = 1; id <= 5; id++) {
            jobs.add(expiredParsedJob(id));
        }
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt())).thenReturn(jobs);
        for (SyncJob job : jobs) {
            stubParsedClaim(job);
        }
        CountDownLatch fourInFlight = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    started.incrementAndGet();
                    fourInFlight.countDown();
                    release.await(30, TimeUnit.SECONDS); // 4 笔持证阻塞：许可全部占用
                    return RegistrationExamResult.completed();
                });

        real.dispatchRound();
        assertTrue(fourInFlight.await(30, TimeUnit.SECONDS), "同院前 4 笔应并行执行");
        assertEquals(4, started.get(), "第 5 笔让位：许可满本轮停止领取");
        verify(jobRepository, never()).tryClaim(eq(5L), any(SyncJobState.class),
                any(SyncJobState.class), any(Duration.class));
        release.countDown();
        awaitPermitRelease(realLimiter, "register:xxx2");

        // 第 5 笔下轮被领取执行：让位不是失败，同院积压不丢（领取在 worker
        // 线程异步发生，verify 前须等执行证据，勿裸 verify 竞速）
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(jobs.get(4)));
        CountDownLatch fifthDone = new CountDownLatch(1);
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    fifthDone.countDown();
                    return RegistrationExamResult.completed();
                });
        real.dispatchRound();
        assertTrue(fifthDone.await(30, TimeUnit.SECONDS), "第 5 笔下轮应被领取执行");
        verify(jobRepository).tryClaim(eq(5L), eq(SyncJobState.PARSED),
                eq(SyncJobState.REGISTERING), any(Duration.class));
    }

    @Test
    void perHospitalConcurrencySpansChannelsByCanonicalGroup() throws Exception {
        // L1（2026-09-23）：并发许可以 canonical 院组为界——xxx5 四通道共享同一
        // 容量 4 的桶（组内任意混合并行 4），不是每通道各自建桶（拆码分裂会把
        // 同院组并发放大到 4×通道数，撞并发双插软肋）。8 作业钉组内全局上限
        executorProperties.setRegistrationPerHospitalConcurrency(4);
        executor.shutdown();
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(10);
        executor.setMaxPoolSize(10);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("reg-l1ch-");
        executor.initialize();
        HospitalConcurrencyLimiter realLimiter = new HospitalConcurrencyLimiter();
        RegistrationDispatcher real = dispatcherWith(realLimiter);
        Map<String, List<SyncJob>> byChannel = new LinkedHashMap<>();
        AtomicLong ids = new AtomicLong(500);
        for (String code : Arrays.asList("xxx5", "xxx5_ct", "xxx5_dr", "xxx5_mri")) {
            profileProperties.getHospitals().put(code, hospitalOverrides());
            List<SyncJob> channelJobs = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                SyncJob job = expiredParsedJob(ids.incrementAndGet());
                job.setHospitalCode(code);
                stubParsedClaim(job);
                channelJobs.add(job);
            }
            byChannel.put(code, channelJobs);
        }
        for (Map.Entry<String, List<SyncJob>> entry : byChannel.entrySet()) {
            when(jobRepository.selectClaimable(eq(entry.getKey()), any(), anyInt()))
                    .thenReturn(entry.getValue());
        }
        CountDownLatch fourInFlight = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        AtomicInteger inFlightNow = new AtomicInteger();
        AtomicInteger inFlightMax = new AtomicInteger();
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    started.incrementAndGet();
                    int now = inFlightNow.incrementAndGet();
                    inFlightMax.accumulateAndGet(now, Math::max);
                    fourInFlight.countDown();
                    release.await(30, TimeUnit.SECONDS);
                    inFlightNow.decrementAndGet();
                    return RegistrationExamResult.completed();
                });

        real.dispatchRound();
        assertTrue(fourInFlight.await(30, TimeUnit.SECONDS), "院组内应有 4 笔并行执行");
        assertEquals(4, started.get(), "第 5 笔起让位：组内全局并发=4（跨通道共享桶）");
        release.countDown();
        awaitPermitRelease(realLimiter); // register:xxx5 桶
    }

    @Test
    void unexpectedJobFailureDoesNotKillBatch() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(registrationService.process(any(SyncJob.class), any()))
                .thenAnswer(invocation -> {
                    if (calls.incrementAndGet() == 1) {
                        throw new RuntimeException("oracle 断连");
                    }
                    done.countDown();
                    return RegistrationExamResult.completed();
                });
        SyncJob first = expiredParsedJob(1);
        SyncJob second = expiredParsedJob(2);
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Arrays.asList(first, second));
        stubParsedClaim(first);
        stubParsedClaim(second);

        dispatcher.dispatchRound();
        assertTrue(done.await(30, TimeUnit.SECONDS), "首作业异常不得中断同批其余作业");
    }

    @Test
    void completedRegistrationClearsBackoff() throws Exception {
        // 成功清退避：瞬态失败后的成功彻底清零（对齐下载链 f8e16e1 口径）
        when(registrationService.process(any(SyncJob.class), any()))
                .thenReturn(RegistrationExamResult.completed());
        SyncJob ready = expiredParsedJob(1);
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(ready));
        stubParsedClaim(ready);

        dispatcher.dispatchRound();
        awaitQuiescence();
        verify(retryBackoffRegistry).recordSuccess(eq("xxx2/1"));
    }

    @Test
    void retryableWaitingResultRecordsBackoff() throws Exception {
        // not-ready/注册未完整也记退避（2026-09-11 灰度审查 P3）：waiting 大多
        // 是持久事实（防御行/文件待核查），不记退避=isAllowed 恒真、每 3min
        // 轮询重领空转；退避 30s→24h 封顶，状态好转成功即清零
        when(registrationService.process(any(SyncJob.class), any()))
                .thenReturn(RegistrationExamResult.retryable());
        SyncJob waiting = expiredParsedJob(1);
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(waiting));
        stubParsedClaim(waiting);

        dispatcher.dispatchRound();
        awaitQuiescence();

        verify(retryBackoffRegistry).recordFailure(eq("xxx2/1"), eq(NOW));
        verify(retryBackoffRegistry, never()).recordSuccess(anyString());
    }

    @Test
    void unexpectedFailureRecordsBackoffForRetry() throws Exception {
        // 兜底异常必须进退避：原实现只 log 不记，isAllowed 永真，Oracle 长期
        // 不可用时每轮重领无冷却（注册链对称缺口，下载链已修同型）
        when(registrationService.process(any(SyncJob.class), any()))
                .thenThrow(new RuntimeException("oracle 断连"));
        SyncJob doomed = expiredParsedJob(1);
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(doomed));
        stubParsedClaim(doomed);

        dispatcher.dispatchRound();
        awaitQuiescence();
        verify(retryBackoffRegistry).recordFailure(eq("xxx2/1"), eq(NOW));
        verify(retryBackoffRegistry, never()).recordSuccess(anyString());
    }

    @Test
    void claimMissRecordsNeitherSuccessNorFailure() throws Exception {
        // fencing/领取竞争让位不是成功也不是失败：不污染退避注册表
        SyncJob raced = expiredParsedJob(1);
        when(jobRepository.selectClaimable(eq("xxx2"), any(), anyInt()))
                .thenReturn(Collections.singletonList(raced));
        when(jobRepository.tryClaim(eq(1L), eq(SyncJobState.PARSED),
                eq(SyncJobState.REGISTERING), any(Duration.class)))
                .thenReturn(Optional.empty());

        dispatcher.dispatchRound();
        awaitQuiescence();
        verify(retryBackoffRegistry, never()).recordSuccess(anyString());
        verify(retryBackoffRegistry, never()).recordFailure(anyString(), any(Instant.class));
    }

    @Test
    void saturatedPoolSkipsRound() throws Exception {
        CountDownLatch blockers = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        for (int i = 0; i < 2 + 20; i++) {
            executor.execute(() -> {
                blockers.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        assertTrue(blockers.await(30, TimeUnit.SECONDS));
        dispatcher.dispatchRound();
        verifyNoInteractions(jobRepository);
        release.countDown();
    }

    // ==================== 夹具 ====================

    private void configureHospital() {
        profileProperties.getHospitals().put("xxx2", hospitalOverrides());
    }

    private HospitalProfileProperties.Overrides hospitalOverrides() {
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setOracleHospitalId("5");
        return overrides;
    }

    /** 静默窗口已过期的 PARSED 作业（默认 10 分钟窗口，锚点 30 分钟前） */
    private SyncJob expiredParsedJob(long id) {
        SyncJob job = job(id, "PARSED");
        job.setStableSince(anchorMinutesAgo(30));
        return job;
    }

    private void stubParsedClaim(SyncJob job) {
        when(jobRepository.tryClaim(eq(job.getId()), eq(SyncJobState.PARSED),
                eq(SyncJobState.REGISTERING), any(Duration.class)))
                .thenReturn(Optional.of(receipt("tok-" + job.getId())));
    }

    /** 以应用钟换算本地时区锚点（QuietWindowPolicy 用系统时区做 Instant 比较） */
    private LocalDateTime anchorMinutesAgo(long minutes) {
        return NOW.atZone(ZoneId.systemDefault()).toLocalDateTime()
                .minusMinutes(minutes);
    }

    private LocalDateTime anchorSecondsAgo(long seconds) {
        return NOW.atZone(ZoneId.systemDefault()).toLocalDateTime()
                .minusSeconds(seconds);
    }

    private SyncJob job(long id, String state) {
        SyncJob job = new SyncJob();
        job.setId(id);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot("st/a");
        job.setState(state);
        return job;
    }

    private ClaimReceipt receipt(String token) {
        return new ClaimReceipt(token, LocalDateTime.now().plusMinutes(30));
    }

    /** 换真实限流器的分发器（F1/F2 回归：mock 限流器证明不了桶容量污染与轮转公平性） */
    private RegistrationDispatcher dispatcherWith(HospitalConcurrencyLimiter limiter) {
        return new RegistrationDispatcher(jobRepository, eventRepository,
                profileProperties, roleOwnership, executionGuard, limiter,
                retryBackoffRegistry, registrationService, new SyncRetryProperties(),
                executor, clock, metrics, new DrainController(new SyncDrainProperties()),
                executorProperties);
    }

    /** 等注册桶许可归还（下一轮分发前，保证每轮从"证空闲"起步；F2 多轮回归用） */
    private static void awaitPermitRelease(HospitalConcurrencyLimiter limiter)
            throws InterruptedException {
        awaitPermitRelease(limiter, "register:xxx5");
    }

    /** 同上，按院组指定桶 key（L1 多许可桶：下轮单笔提交只需 1 证，≥1 判据仍正确） */
    private static void awaitPermitRelease(HospitalConcurrencyLimiter limiter, String key)
            throws InterruptedException {
        // 等待上限放宽（2026-09-22）：本文件 latch 等待均为事件驱动，绿路径
        // 毫秒级返回、上限只兜真挂死；满套件负载下执行线程拾取偶发超 5s
        // 造成假失败（G1 轮转族两用例 9-18/9-22 两现），统一 5s→30s
        long deadline = System.currentTimeMillis() + 30_000;
        while (limiter.availablePermits(key) < 1) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("注册许可 30s 未归还（任务未结束？）");
            }
            Thread.sleep(10);
        }
    }

    /** 等待批次任务全部结束（静默跳过场景无 latch 可等） */
    private void awaitQuiescence() throws InterruptedException {
        Thread.sleep(200);
    }
}
