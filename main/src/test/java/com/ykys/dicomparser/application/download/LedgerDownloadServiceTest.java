package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.Image360PublishService;
import com.ykys.dicomparser.application.registration.RegisteredFileLocator;
import com.ykys.dicomparser.application.support.DispatchEligibilityRegistry;
import com.ykys.dicomparser.application.support.LedgerStatusWriter;
import com.ykys.dicomparser.application.support.PendingArtifactSweeper;
import com.ykys.dicomparser.application.support.ProcessingTraceFactory;
import com.ykys.dicomparser.application.support.RetryBackoffRegistry;
import com.ykys.dicomparser.application.support.StatusMessageFormatter;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.application.support.VanishedArtifactReaper;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.InitialFtpException;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.DicomProcessingOutput;
import com.ykys.dicomparser.domain.model.DownloadJobResult;
import com.ykys.dicomparser.domain.model.FilePublicationPlan;
import com.ykys.dicomparser.domain.model.FilePublicationResult;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.ParsedStudyMetadata;
import com.ykys.dicomparser.domain.model.ProcessingFailure;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.StudyUidBindResult;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.policy.BatchStabilityPolicy;
import com.ykys.dicomparser.domain.policy.DeterministicFailurePolicy;
import com.ykys.dicomparser.domain.policy.EmptySourceReadinessPolicy;
import com.ykys.dicomparser.domain.policy.FtpFailurePolicy;
import com.ykys.dicomparser.domain.policy.LedgerTransitionPolicy;
import com.ykys.dicomparser.domain.policy.SourceQuiescencePolicy;
import com.ykys.dicomparser.domain.policy.SourceStabilityEscalationPolicy;
import com.ykys.dicomparser.port.DicomProcessor;
import com.ykys.dicomparser.port.StagingFileRepository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import com.ykys.dicomparser.testsupport.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 台账下载编排（代码设计 6.2，v6）：终态入口的态约束、静默门禁、
 * 连续段内转移、失败释放路径与发布链交接。
 */
class LedgerDownloadServiceTest {

    private static final Instant NOW = Instant.parse("2026-08-28T02:00:00Z");

    @TempDir
    Path tempDir;

    private BatchSnapshotService batchSnapshotService;
    private FileProcessingService fileProcessingService;
    private FinalFilePublishService finalFilePublishService;
    private Image360PublishService image360PublishService;
    private EmptySourceReadinessPolicy emptySourceReadinessPolicy;
    private SourceQuiescencePolicy sourceQuiescencePolicy;
    private BatchStabilityPolicy batchStabilityPolicy;
    private SourceStabilityEscalationPolicy sourceStabilityEscalationPolicy;
    private FtpFailurePolicy ftpFailurePolicy;
    private DeterministicFailurePolicy deterministicFailurePolicy;
    private RetryBackoffRegistry retryBackoffRegistry;
    private SyncJobRepository jobRepository;
    private SyncEventRepository eventRepository;
    private StagingFileRepository stagingFileRepository;
    private SyncArtifactRepository artifactRepository;
    private com.ykys.dicomparser.port.Image360Repository image360Repository;
    private RegisteredFileLocator fileLocator;
    private DicomProcessor dicomProcessor;
    private SyncSeriesRepository seriesRepository;
    private StatusMessageFormatter messageFormatter;
    private ProcessingTraceFactory traceFactory;
    private MutableClock clock;
    /** 派发到期登记用真实实例（2026-09-28 到期参与调度）：断言登记内容 */
    private final DispatchEligibilityRegistry dispatchEligibility = new DispatchEligibilityRegistry();
    private LedgerDownloadService service;

    @BeforeEach
    void setUp() {
        batchSnapshotService = mock(BatchSnapshotService.class);
        fileProcessingService = mock(FileProcessingService.class);
        finalFilePublishService = mock(FinalFilePublishService.class);
        image360PublishService = mock(Image360PublishService.class);
        emptySourceReadinessPolicy = mock(EmptySourceReadinessPolicy.class);
        sourceQuiescencePolicy = mock(SourceQuiescencePolicy.class);
        batchStabilityPolicy = mock(BatchStabilityPolicy.class);
        sourceStabilityEscalationPolicy = mock(SourceStabilityEscalationPolicy.class);
        ftpFailurePolicy = mock(FtpFailurePolicy.class);
        deterministicFailurePolicy = mock(DeterministicFailurePolicy.class);
        retryBackoffRegistry = mock(RetryBackoffRegistry.class);
        jobRepository = mock(SyncJobRepository.class);
        eventRepository = mock(SyncEventRepository.class);
        stagingFileRepository = mock(StagingFileRepository.class);
        artifactRepository = mock(SyncArtifactRepository.class);
        image360Repository = mock(com.ykys.dicomparser.port.Image360Repository.class);
        fileLocator = mock(RegisteredFileLocator.class);
        dicomProcessor = mock(DicomProcessor.class);
        seriesRepository = mock(SyncSeriesRepository.class);
        messageFormatter = mock(StatusMessageFormatter.class);
        clock = new MutableClock(NOW);
        traceFactory = new ProcessingTraceFactory();
        StockAdoptionService stockAdoptionService = new StockAdoptionService(
                image360Repository, new com.ykys.dicomparser.domain.policy.FileTypePolicy(),
                fileLocator, dicomProcessor, jobRepository, seriesRepository,
                new LedgerStatusWriter(jobRepository), eventRepository,
                new PendingArtifactSweeper(artifactRepository, jobRepository, eventRepository));
        // 编排用例按原次数判据断言除名（跨度判据有 VanishedArtifactReaperTest 专属
        // 用例），跨度下限置零；MutableClock 单调用内不推进，缺省 5min 会拦住全部
        SyncRetryProperties reaperRetry = new SyncRetryProperties();
        reaperRetry.setSourceVanishConfirmationMinSpan(Duration.ZERO);
        VanishedArtifactReaper vanishedArtifactReaper = new VanishedArtifactReaper(
                artifactRepository, eventRepository,
                new LedgerStatusWriter(jobRepository), reaperRetry, clock);
        service = new LedgerDownloadService(batchSnapshotService, fileProcessingService,
                finalFilePublishService, image360PublishService, emptySourceReadinessPolicy,
                sourceQuiescencePolicy, batchStabilityPolicy,
                sourceStabilityEscalationPolicy, ftpFailurePolicy,
                deterministicFailurePolicy, retryBackoffRegistry,
                new LedgerStatusWriter(jobRepository), messageFormatter, traceFactory,
                stagingFileRepository, eventRepository, jobRepository, artifactRepository,
                seriesRepository,
                stockAdoptionService, vanishedArtifactReaper, dispatchEligibility,
                clock, new SyncMetrics());
        // 存量接管预判缺省空行集（不接管，走原链）——存量用例单独打桩；
        // 证据文件缺省不可读（介质门禁一律挡整检查 DICOM 形态回原链）、
        // 本地解析缺省失败（无 Study UID 即不重建），需接管的用例单独打桩
        when(image360Repository.findTransportedRecordsUnder(anyString(), anyString()))
                .thenReturn(Collections.emptyList());
        when(fileLocator.locate(any(), any())).thenReturn(null);
        when(jobRepository.bindStudyUid(any(), anyString()))
                .thenReturn(StudyUidBindResult.BOUND);
        when(jobRepository.updateStudyMetadata(any(), any(), any())).thenReturn(true);
        when(messageFormatter.downloadFailure(anyList(), anyString())).thenReturn("下载失败");
        when(messageFormatter.partialPublish(anyInt(), anyInt(), anyString()))
                .thenReturn("部分发布");
        when(messageFormatter.partialPublish(anyInt(), anyInt(), anyInt(), anyString()))
                .thenReturn("部分发布");
        // 归属冲突停放改写缺省恒等（不摘行不停放）——2026-10-14 停放批前
        // 用例保持原失败投影口径，停放用例单独打桩 held 行
        Mockito.lenient().when(fileProcessingService.rewriteAttributionConflictsToHold(
                any(), any(), anyList(), anyString()))
                .thenAnswer(invocation -> new FileProcessingService.AttributionHoldRewrite(
                        invocation.getArgument(2), Collections.emptyList()));
        when(messageFormatter.unexpectedDownloadFailure(anyString())).thenReturn("处理异常");
        when(retryBackoffRegistry.recordFailure(anyString(), any(Instant.class)))
                .thenReturn(NOW.plus(Duration.ofMinutes(30)));
        // 计数递增默认放行（内存快照 +1 由真 LedgerStatusWriter 维护）
        when(jobRepository.incrementJobCounter(any(), anyString(), any())).thenReturn(true);
        when(jobRepository.clearJobCounter(any(), anyString(), any())).thenReturn(true);
        // 源删防抖观察整写默认放行（同指纹递增/异指纹重置由真 LedgerStatusWriter 维护）
        when(jobRepository.recordSourceMissingObservation(any(), anyString(), anyInt(),
                anyString())).thenReturn(true);
        when(jobRepository.updateMessageIfChanged(any(), any(SyncJobState.class),
                any(), any())).thenReturn(com.ykys.dicomparser.domain.model.MessageUpdateResult.UPDATED);
        when(jobRepository.compareAndSetState(any(), any(SyncJobState.class),
                any(SyncJobState.class), anyString(), any(), anyBoolean()))
                .thenAnswer(inv -> StateTransitionResult.SUCCEEDED);
        when(jobRepository.releaseLease(any(), any(SyncJobState.class), any()))
                .thenReturn(true);
    }

    // ==================== 空源 ====================

    @Test
    void confirmedEmptySourceProjectsTerminalOnlyFromObserving() {
        SyncJob job = job("OBSERVING", 3); // 持久计数已达阈值
        when(batchSnapshotService.scan(job, profile())).thenReturn(emptySnapshot());
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(4),
                any())).thenReturn(confirmedEmpty(4));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.OBSERVING), eq(SyncJobState.EMPTY_SOURCE),
                eq("tok"), any(), anyBoolean());
        verify(fileProcessingService, never()).processAll(any(), any(), any(), any(), any());
    }

    @Test
    void confirmedEmptySourceTerminalsFromAppending() {
        // P2-1（2026-09-11 灰度审查）：追加源被医院清空同口径终局——22 边新
        // 增 APPENDING→EMPTY_SOURCE；空源不是失败，不记退避（确认窗 3 次/30min
        // 已限界），原先无限重扫同目录
        SyncJob job = job("APPENDING", 3); // 持久计数已达阈值
        when(batchSnapshotService.scan(job, profile())).thenReturn(emptySnapshot());
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(4),
                any())).thenReturn(confirmedEmpty(4));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq(SyncJobState.EMPTY_SOURCE),
                eq("tok"), any(), anyBoolean());
        verify(fileProcessingService, never()).processAll(any(), any(), any(), any(), any());
        verify(retryBackoffRegistry, never()).recordFailure(anyString(), any(Instant.class));
    }

    @Test
    void unconfirmedEmptySourceReleasesLeaseInPlace() {
        SyncJob job = job("OBSERVING", 0);
        when(batchSnapshotService.scan(job, profile())).thenReturn(emptySnapshot());
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(1),
                any())).thenReturn(decision(false, false, 1));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(jobRepository).releaseLease(eq(job.getId()),
                eq(SyncJobState.OBSERVING), eq("tok")); // 原地释放，状态不变
        verify(fileProcessingService, never()).processAll(any(), any(), any(), any(), any());
    }

    @Test
    void transferringEmptyBelowCountStillReleasesToReady() {
        // 未达回落阈值的瞬态空观察维持原退避循环：回 READY 清令牌，不原地滞留
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile())).thenReturn(emptySnapshot());
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(1),
                any())).thenReturn(decision(false, false, 1));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(jobRepository, never()).compareAndSetState(any(),
                any(SyncJobState.class), eq(SyncJobState.EMPTY_SOURCE), any(), any(), anyBoolean());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY), eq("tok"),
                isNull(), eq(true));
    }

    @Test
    void transferringSustainedEmptyFallsBackToObserving() {
        // 2026-09-12 复审 P3：READY↔TRANSFERRING 循环每轮推进
        // last_state_changed_at（空源跨度锚该列），终局判据在循环内永不可达
        // ——计数达标即回落 OBSERVING，转移重置跨度锚一次，此后原地释放
        // 不再推进，既有确认窗（次数+跨度）走完 EMPTY_SOURCE 终局
        SyncJob job = job("TRANSFERRING", 3);
        when(batchSnapshotService.scan(job, profile())).thenReturn(emptySnapshot());
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(4),
                any())).thenReturn(decision(false, true, 4)); // 次数达标、跨度未足

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.OBSERVING), eq("tok"),
                eq("源端为空，回落观察确认"), eq(true));
        verify(jobRepository, never()).compareAndSetState(any(),
                any(SyncJobState.class), eq(SyncJobState.EMPTY_SOURCE), any(), any(), anyBoolean());
        verify(retryBackoffRegistry, never()).recordFailure(anyString(), any(Instant.class));
    }

    @Test
    void stagedTakeoverSustainedEmptyFallsBackToObserving() {
        // STAGED 原地释放虽不推进跨度锚，但终局门禁不含 STAGED——同族无界
        // 循环，同口径回落 OBSERVING 交确认窗
        SyncJob job = job("STAGED", 3);
        when(batchSnapshotService.scan(job, profile())).thenReturn(emptySnapshot());
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(4),
                any())).thenReturn(decision(false, true, 4));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.STAGED), eq(SyncJobState.OBSERVING), eq("tok"),
                eq("源端为空，回落观察确认"), eq(true));
        verify(jobRepository, never()).compareAndSetState(any(),
                any(SyncJobState.class), eq(SyncJobState.EMPTY_SOURCE), any(), any(), anyBoolean());
        verify(fileProcessingService, never()).processAll(any(), any(), any(), any(), any());
    }

    // ==================== 存量接管 ====================

    @Test
    void dicomStockExamRebuildsLineageAndLandsAtParsed() {
        // 二期（设计 v3.20）：整检查 DICOM 行集齐备——介质门禁过 + 部署目录
        // 成品本地解析重建自有血缘（Study UID 首绑/检查级头落 sync_job/Series
        // 头落 sync_series）后落 PARSED，交既有注册链按行集核/补 Oracle
        // （ensure 幂等），下载侧不再有 Oracle 代码
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.dcm", "st/a/2.dcm"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(evidenceRow("/st/a/1.dcm", 1),
                        evidenceRow("/st/a/2.dcm", 1)));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(fileProcessingService, never()).processAll(any(), any(), any(), any(), any());
        verify(stagingFileRepository, never()).createTaskArea(any(), anyString(), any());
        verify(jobRepository).bindStudyUid(job.getId(), "1.2.3");
        verify(jobRepository).updateStudyMetadata(eq(job.getId()), eq("tok"),
                argThat(tags -> tags != null && "P-1".equals(tags.getPatientId())));
        verify(seriesRepository).upsertBatch(eq(job.getId()), argThat(rows ->
                rows != null && rows.size() == 1
                        && "1.9.1".equals(rows.get(0).getSeriesInstanceUid())
                        && "FTP".equals(rows.get(0).getFtpCode())));
        // 接管前清 PARSE_FAILURE（防未来追加轮被修复部署前的历史计数误终局）
        verify(jobRepository).clearJobCounter(eq(job.getId()), eq("tok"),
                eq(com.ykys.dicomparser.domain.model.JobCounter.PARSE_FAILURE));
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.PARSED), eq("tok"),
                contains("存量接管"), eq(true));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("files=2 from=TRANSFERRING mode=whole"));
        verify(retryBackoffRegistry).recordSuccess("xxx2/1");
    }

    @Test
    void noDicomEvidenceStockExamAdoptsToRegisteredDirectly() {
        // 2026-09-20 xxx5 切换批口径（二期保留）：整检查行集齐备但无 DICOM
        // 证据行（纯附件/其他现网文件）——注册链无可注册对象，落 PARSED 只会
        // 空转等待，零下载零暂存直接 REGISTERED
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.jpg", "st/a/2.jpg"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(evidenceRow("/st/a/1.jpg", 1),
                        evidenceRow("/st/a/2.jpg", 1)));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(fileProcessingService, never()).processAll(any(), any(), any(), any(), any());
        verify(stagingFileRepository, never()).createTaskArea(any(), anyString(), any());
        verify(jobRepository).clearJobCounter(eq(job.getId()), eq("tok"),
                eq(com.ykys.dicomparser.domain.model.JobCounter.PARSE_FAILURE));
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.REGISTERED), eq("tok"),
                contains("存量接管"), eq(true));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_STOCK_ADOPTED), contains("files=2 from=TRANSFERRING"));
        verify(retryBackoffRegistry).recordSuccess("xxx2/1");
    }

    @Test
    void mixedStudyStockAdoptionQuarantinesAsBusinessRejected() {
        // 复审 F1（编排面）：接管行集解析出批内多 Study 证据（混装目录）——
        // 整检查接管提前返回绕过段 4.5 批内一致性检查，门禁在接管侧等效
        // 落地零写入终局；编排按业务终局收尾，不记成功、不进暂存处理
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.dcm", "st/a/2.dcm"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(evidenceRow("/st/a/1.dcm", 1, "1.9.1"),
                        evidenceRow("/st/a/2.dcm", 1, "1.9.2")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"), parseOutput("1.9.9", "1.9.2"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(fileProcessingService, never()).processAll(any(), any(), any(), any(), any());
        verify(stagingFileRepository, never()).createTaskArea(any(), anyString(), any());
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED), eq("tok"),
                contains("目录归属冲突：批内含 2 个 Study"), eq(true));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.JOB_STATE_CHANGED),
                eq("quarantined: multi-study directory (2)"));
        verify(retryBackoffRegistry, never()).recordSuccess(anyString());
    }

    @Test
    void stockAdoptionRequiresEveryEffectiveFileRow() {
        // 行集缺一即混装（二期文件级跳过）：有行子集免重下（重下撞旧行=跨链
        // 字节不一致实证）、仅余文件进暂存处理；本地解析失败（processor 未
        // 打桩）的 Series 不落行——降级行归属未经校验（外审 P1），Study UID
        // 与行集都留余文件原链，事件 degraded 计数留痕
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.dcm", "st/a/2.dcm"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.dcm", 1)));
        when(fileProcessingService.processAll(any(), any(), any(), any(), any()))
                .thenThrow(new com.ykys.dicomparser.common.TransferVerificationException(
                        "传输中断"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        // 处理视图只剩缺行文件（旧链已有行的 1.dcm 不再重下）
        verify(fileProcessingService).processAll(any(), any(), argThat(view ->
                view != null && view.getFiles().size() == 1
                        && view.getFiles().containsKey(
                        new RemoteFileKey("FTP", "st/a/2.dcm"))), any(), any());
        // 解析缺省失败（processor 未打桩）：零 Series 行、无首绑
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.REGISTERED), any(), any(), anyBoolean());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("files=1 todo=1 from=TRANSFERRING mode=partial"));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("parsed=0 degraded=1"));
    }

    @Test
    void partialAdoptionAllBadRemainingPublishesAdoptedSubset() {
        // 外审 F4-2：混装接管重建落库的 Series 行随余文件整批判死——接管
        // 子集被剔出 staged，batchStudies 为空进不了部分发布分支，已绑定
        // Study 的接管行永不注册（对照：同一目录无接管证据时坏文件本可
        // 部分发布不连坐）。已验证 Study 并入批内证据集：余文件全坏照走
        // 部分发布（空发布子集只做失败投影与交接），接管行交注册链
        SyncJob job = job("TRANSFERRING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.dcm", 1)));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));
        StagedFileResult bad = stagedAt("st/a/2.dcm", new ProcessingFailure(
                ProcessingFailure.Kind.PARSE_FAILED, "truncated"), null);
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(bad));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = new FilePublicationPlan(
                new StudyJobKey("xxx2", "st/a", 1L),
                Collections.emptyList(), Collections.emptyList());
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 接管重建照常落库（Study 已绑、Series 行已写）——本修复保住的对象
        verify(jobRepository).bindStudyUid(job.getId(), "1.2.3");
        verify(seriesRepository).upsertBatch(eq(job.getId()), anyList());
        // 失败投影照常：坏文件逐件 FAILED，不连坐整检查
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")), eq("PARSE_FAILED"));
        verify(image360PublishService).recordParseFailure(eq(bad), any());
        // 空发布子集：计划不带文件，发布事务交接照发（STAGED→PARSED）
        verify(finalFilePublishService).plan(any(StudyJobKey.class), any(),
                argThat(files -> files != null && files.isEmpty()));
        verify(image360PublishService).publishStableBatch(eq(job), any(), any(), any(), any());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_PARTIAL_PUBLISH), contains("failed=1"));
        // 不再整批判死：不走确定性终局、不进失败计数
        verify(deterministicFailurePolicy, never()).classifyConfirmed(anyList());
        verify(jobRepository, never()).incrementJobCounter(any(), any(), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.UNPARSEABLE),
                any(), any(), anyBoolean());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
    }

    @Test
    void stagedEntryPartialAdoptionAllBadRemainingAvoidsQuarantine() {
        // F4-2 STAGED 复处理入口：同类形态此前确定性终局 QUARANTINED——
        // 并入已验证 Study 后走部分发布，接管行交注册链
        SyncJob job = job("STAGED", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.dcm", 1)));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));
        StagedFileResult bad = stagedAt("st/a/2.dcm", new ProcessingFailure(
                ProcessingFailure.Kind.BLANK_SOP_UID, "SOP UID 为空"), null);
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(bad));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = new FilePublicationPlan(
                new StudyJobKey("xxx2", "st/a", 1L),
                Collections.emptyList(), Collections.emptyList());
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(seriesRepository).upsertBatch(eq(job.getId()), anyList());
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")), eq("BLANK_SOP_UID"));
        verify(image360PublishService).publishStableBatch(eq(job), any(), any(), any(), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
    }

    @Test
    void appendingPartialAdoptionAllBadRemainingPublishesAdoptedSubset() {
        // F4-2 APPENDING 追加入口：此前同类确定性失败即刻 QUARANTINED——
        // 并入后走部分发布，交接 CAS 落 REGISTERING 交注册链（追加链原边）
        SyncJob job = job("APPENDING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.dcm", 1)));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));
        StagedFileResult bad = stagedAt("st/a/2.dcm", new ProcessingFailure(
                ProcessingFailure.Kind.PARSE_FAILED, "truncated"), null);
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(bad));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = new FilePublicationPlan(
                new StudyJobKey("xxx2", "st/a", 1L),
                Collections.emptyList(), Collections.emptyList());
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(seriesRepository).upsertBatch(eq(job.getId()), anyList());
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")), eq("PARSE_FAILED"));
        verify(image360PublishService).publishStableBatch(eq(job), any(), any(), any(), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
    }

    @Test
    void adoptedEmptyWorkViewRetriesHandoverInsteadOfIgnoredLoop() {
        // 外审 R6-1：混装接管 + 余文件全终局 FAILED + 上轮段末交接 CAS 丢租约
        // ——重试轮接管剔好件、skipFailedArtifacts 剔坏件，处理视图为空。原实现
        // 一律落「全部文件被忽略清单过滤」退避回环，交接 CAS 永不再试，已重建
        // 落库的接管血缘永不进注册链；修后改走空发布子集受保护交接（F4-2 先例）
        SyncJob job = job("TRANSFERRING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.dcm", 1)));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));
        // 上轮段 7.5 的终局工件：2.dcm 已 FAILED → 本轮过滤视图剔完为空
        SyncArtifact failedArtifact = new SyncArtifact();
        failedArtifact.setJobId(job.getId());
        failedArtifact.setRemotePath("2.dcm");
        failedArtifact.setState("FAILED");
        java.util.Map<Long, java.util.List<SyncArtifact>> artifacts = new java.util.HashMap<>();
        artifacts.put(job.getId(), Collections.singletonList(failedArtifact));
        when(artifactRepository.findByJobIds(anyList())).thenReturn(artifacts);
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.emptyList());
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = new FilePublicationPlan(
                new StudyJobKey("xxx2", "st/a", 1L),
                Collections.emptyList(), Collections.emptyList());
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 接管身份复核随 tryAdopt 重跑（绑定幂等），血缘重建不丢
        verify(jobRepository).bindStudyUid(job.getId(), "1.2.3");
        verify(seriesRepository).upsertBatch(eq(job.getId()), anyList());
        // processAll 收到空过滤视图（好件被接管剔、坏件被工件终局剔）
        verify(fileProcessingService).processAll(eq(job), any(), argThat(snapshot ->
                snapshot != null && snapshot.getFiles().isEmpty()), any(), any());
        // 不再进「全部忽略」回环：无失败计数、无退避、无 READY 回落
        verify(retryBackoffRegistry, never()).recordFailure(anyString(), any(Instant.class));
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.READY), any(), any(), anyBoolean());
        verify(jobRepository).updateMessageIfChanged(eq(job.getId()),
                any(SyncJobState.class), any(), contains("空批交接注册链"));
        // 空发布子集照发：计划不带文件，段末交接 CAS 重试（TRANSFERRING→STAGED）
        verify(finalFilePublishService).plan(any(StudyJobKey.class), any(),
                argThat(files -> files != null && files.isEmpty()));
        verify(image360PublishService).publishStableBatch(eq(job), any(), any(), any(), any());
        // 失败计数取处理视图余文件（staged 空，工件已上轮终局）
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_PARTIAL_PUBLISH), contains("failed=1"));
    }

    @Test
    void appendingAdoptedEmptyWorkViewHandsOverToRegistration() {
        // R6-1 追加入口同形态（上轮 APPENDING 交接 CAS 丢租约后的重放）：
        // 空批交接段末走 APPENDING→REGISTERING 原边，交注册链
        SyncJob job = job("APPENDING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.dcm", 1)));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));
        SyncArtifact failedArtifact = new SyncArtifact();
        failedArtifact.setJobId(job.getId());
        failedArtifact.setRemotePath("2.dcm");
        failedArtifact.setState("FAILED");
        java.util.Map<Long, java.util.List<SyncArtifact>> artifacts = new java.util.HashMap<>();
        artifacts.put(job.getId(), Collections.singletonList(failedArtifact));
        when(artifactRepository.findByJobIds(anyList())).thenReturn(artifacts);
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.emptyList());
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = new FilePublicationPlan(
                new StudyJobKey("xxx2", "st/a", 1L),
                Collections.emptyList(), Collections.emptyList());
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(image360PublishService).publishStableBatch(eq(job), any(), any(), any(), any());
        verify(retryBackoffRegistry, never()).recordFailure(anyString(), any(Instant.class));
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.READY), any(), any(), anyBoolean());
    }

    @Test
    void stockEvidenceFileUnreadablePassesToNormalChain() {
        // 介质门禁：行指向的成品文件不存在/不可读（轮转灾难窗的假成功行）
        // 不得进注册链——整检查形态回原链重做，重建写零发生
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.dcm"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.dcm", 1)));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("gone.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(false);
        when(fileProcessingService.processAll(any(), any(), any(), any(), any()))
                .thenThrow(new com.ykys.dicomparser.common.TransferVerificationException(
                        "传输中断"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(dicomProcessor, never()).parseAndNormalize(any(), any(), any(), any());
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.PARSED), any(), any(), anyBoolean());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(SyncEventTypes.DOWNLOAD_STOCK_ADOPTED), anyString());
    }

    @Test
    void stockExamParseAllFailedPassesToNormalChain() {
        // 整检查形态本地解析全部失败：无从绑定 Study UID，重建不成立回原链
        // 重做（重下撞旧行按冲突终局属已知形态）；混装形态对比见
        // stockAdoptionRequiresEveryEffectiveFileRow（Series 行仍降级落库）
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.dcm"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.dcm", 1)));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(fileProcessingService.processAll(any(), any(), any(), any(), any()))
                .thenThrow(new com.ykys.dicomparser.common.TransferVerificationException(
                        "传输中断"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.PARSED), any(), any(), anyBoolean());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(SyncEventTypes.DOWNLOAD_STOCK_ADOPTED), anyString());
    }

    @Test
    void stockExamBindConflictPassesToNormalChain() {
        // 首绑冲突=目录归属异常证据：整检查接管不做重建写，交原链段 5
        // 首绑冲突终局照旧显形（QUARANTINED）
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.dcm"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.dcm", 1)));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.9.9", "1.9.1"));
        when(jobRepository.bindStudyUid(job.getId(), "1.9.9"))
                .thenReturn(StudyUidBindResult.CONFLICT);
        when(fileProcessingService.processAll(any(), any(), any(), any(), any()))
                .thenThrow(new com.ykys.dicomparser.common.TransferVerificationException(
                        "传输中断"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(jobRepository, never()).updateStudyMetadata(any(), any(), any());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.PARSED), any(), any(), anyBoolean());
    }

    @Test
    void stockAdoptionExcludesIgnoredFilesFromAdoptionSet() {
        // 有效文件口径与 processAll 一致：忽略清单命中不参与行集比对
        SyncJob job = job("TRANSFERRING", 0);
        HospitalProfile withIgnored = HospitalProfile.builder().hospitalCode("xxx2")
                .domainId("dom").finalRoot(tempDir.resolve("final").toString())
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .ignoredExtensions(Collections.singletonList("log"))
                .build();
        when(batchSnapshotService.scan(job, withIgnored))
                .thenReturn(snapshot("st/a/1.jpg", "st/a/debug.log"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.jpg", 1)));

        DownloadJobResult result = service.process(job, withIgnored);

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.REGISTERED), eq("tok"),
                contains("存量接管"), eq(true));
    }

    @Test
    void allIgnoredSnapshotDoesNotAdopt() {
        // 空有效集不接管（全忽略批交既有忽略清单分支），批处理照常发起
        SyncJob job = job("TRANSFERRING", 0);
        HospitalProfile withIgnored = HospitalProfile.builder().hospitalCode("xxx2")
                .domainId("dom").finalRoot(tempDir.resolve("final").toString())
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .ignoredExtensions(Collections.singletonList("log"))
                .build();
        when(batchSnapshotService.scan(job, withIgnored)).thenReturn(snapshot("st/a/debug.log"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.emptyList());
        when(fileProcessingService.processAll(any(), any(), any(), any(), any()))
                .thenThrow(new com.ykys.dicomparser.common.TransferVerificationException(
                        "传输中断"));

        DownloadJobResult result = service.process(job, withIgnored);

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(fileProcessingService).processAll(any(), any(), any(), any(), any());
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.REGISTERED), any(), any(), anyBoolean());
    }

    @Test
    void appendingNoDicomStockExamAdoptsToRegistered() {
        // F-06 注记的不可达分支收口（无 DICOM 行集形态）：追加轮全部文件
        // 已有行集（旧链死前补写的追加文件对本链 diff 是新路径、对 image360
        // 是既有行）同样整检查接管直接完成；追加轮 DICOM 行集齐备走
        // APPENDING→PARSED 交注册链追加
        SyncJob job = job("APPENDING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.jpg", "st/a/2.jpg"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(evidenceRow("/st/a/1.jpg", 1),
                        evidenceRow("/st/a/2.jpg", 1)));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(fileProcessingService, never()).processAll(any(), any(), any(), any(), any());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq(SyncJobState.REGISTERED), eq("tok"),
                contains("存量接管"), eq(true));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_STOCK_ADOPTED), contains("from=APPENDING"));
    }

    @Test
    void parseFailureBoundaryRowsDoNotSatisfyStockAdoption() {
        // 2026-09-20 外部复审 F1：transport=1 且 parse=-1 是失败边界行（现网与
        // 本链 toParseFailureRecord 同款口径），不构成完成证据——全解析失败
        // 检查的重试轮若被自己的失败行接管，parse=-1 检查被洗白成 REGISTERED
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.dcm", "st/a/2.dcm"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(evidenceRow("/st/a/1.dcm", -1),
                        evidenceRow("/st/a/2.dcm", -1)));
        when(fileProcessingService.processAll(any(), any(), any(), any(), any()))
                .thenThrow(new com.ykys.dicomparser.common.TransferVerificationException(
                        "传输中断"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(fileProcessingService).processAll(any(), any(), any(), any(), any());
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.REGISTERED), any(), any(), anyBoolean());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(SyncEventTypes.DOWNLOAD_STOCK_ADOPTED), anyString());
    }

    @Test
    void dicomAdoptionEvidenceRequiresParseSuccessRow() {
        // F1 类别口径：解析类文件只认 parse=1 行——parse 留空是其他现网文件
        // 的成功口径，对 .dcm 不是完成证据（transport=1 只说明文件在介质上）
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.dcm"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.dcm", null)));
        when(fileProcessingService.processAll(any(), any(), any(), any(), any()))
                .thenThrow(new com.ykys.dicomparser.common.TransferVerificationException(
                        "传输中断"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(fileProcessingService).processAll(any(), any(), any(), any(), any());
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.REGISTERED), any(), any(), anyBoolean());
    }

    @Test
    void otherCurrentFileAdoptsWithBlankParseRow() {
        // 其他现网文件（不解析、成功行 parse 留空=现网冻结口径）：parse NULL
        // 行同样构成完成证据——按类别一刀切只认 parse=1 会把非 DICOM 检查
        // 永久挡在接管外
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/notes.txt"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/notes.txt", null)));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(fileProcessingService, never()).processAll(any(), any(), any(), any(), any());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.REGISTERED), eq("tok"),
                contains("存量接管"), eq(true));
    }

    @Test
    void stockAdoptionQueriesWithBatchFtpCodeScope() {
        // 2026-09-20 外部复审 F2：证据查询带本批 ftp_code 作用域——跨端点
        // 同相对路径（两家日期平面型目录都可能有 /20260920/123/1.dcm）
        // 不构成接管证据；桩只按（前缀, 本端点码）返回空即不接管
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.dcm"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.emptyList());
        when(fileProcessingService.processAll(any(), any(), any(), any(), any()))
                .thenThrow(new com.ykys.dicomparser.common.TransferVerificationException(
                        "传输中断"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(image360Repository).findTransportedRecordsUnder("/st/a/", "FTP");
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.REGISTERED), any(), any(), anyBoolean());
    }

    @Test
    void stockAdoptionSweepsPendingArtifactsToAppending() {
        // 2026-09-20 外部复审 F3：接管窗口内发现层并发入账的新文件只落
        // PENDING（非终态 upsert 不转 APPENDING）——无 DICOM 行集形态按
        // 旧快照 CAS REGISTERED 后必须与注册完成点同款扫尾，否则该批文件
        // 因台账已见过永不再触发 diff
        SyncJob job = job("TRANSFERRING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenReturn(snapshot("st/a/1.jpg"));
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(evidenceRow("/st/a/1.jpg", 1)));
        when(artifactRepository.countPending(1L, "st/a")).thenReturn(2);
        when(jobRepository.compareAndSetStateUnclaimed(eq(1L),
                eq(SyncJobState.REGISTERED), eq(SyncJobState.APPENDING),
                anyString())).thenReturn(true);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(artifactRepository).countPending(1L, "st/a");
        verify(jobRepository).compareAndSetStateUnclaimed(eq(1L),
                eq(SyncJobState.REGISTERED), eq(SyncJobState.APPENDING),
                contains("存量接管仍有 2 个未处理文件"));
        verify(eventRepository).record(eq(1L), eq("xxx2"),
                eq(SyncEventTypes.JOB_APPENDING), eq("sweep files=2"));
    }

    // ==================== 静默门禁与连续转移 ====================

    @Test
    void quiescenceHoldReleasesLeaseWithoutDownload() {
        SyncJob job = job("OBSERVING", 0);
        when(batchSnapshotService.scan(job, profile())).thenReturn(snapshot("st/a/1.dcm"));
        when(sourceQuiescencePolicy.evaluate(eq("xxx2/1"), any(), any(), anyBoolean(),
                eq(NOW))).thenReturn(hold("窗口未到"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(jobRepository).releaseLease(eq(job.getId()),
                eq(SyncJobState.OBSERVING), eq("tok"));
        verify(stagingFileRepository, never()).createTaskArea(any(), anyString(), any());
    }

    @Test
    void quiescenceHoldRegistersDispatchEligibility() {
        // 到期参与调度（2026-09-28）：静默持有携带 eligibleAt 时编排层登记派发
        // 到期——未到期不再占领取窗；无到期时刻（异常持有）不登记，保持原轮询
        SyncJob job = job("OBSERVING", 0);
        when(batchSnapshotService.scan(job, profile())).thenReturn(snapshot("st/a/1.dcm"));
        Instant eligibleAt = NOW.plus(Duration.ofMinutes(10));
        when(sourceQuiescencePolicy.evaluate(eq("xxx2/1"), any(), any(), anyBoolean(),
                eq(NOW))).thenReturn(holdUntil("窗口未到", eligibleAt));

        service.process(job, profile());

        assertFalse(dispatchEligibility.isEligible("xxx2/1", NOW), "未到期应不可领取");
        assertTrue(dispatchEligibility.isEligible("xxx2/1", eligibleAt), "到期即恢复领取");
    }

    @Test
    void anomalousHoldWithoutEligibleAtDoesNotRegister() {
        // 无到期时刻的持有（快照缺失类）不登记派发到期：仍按原节奏可领取轮询。
        // 与上一例分开跑：先前登记的自然到期对同 key 保守保留（到期前不回领取窗）
        SyncJob job = job("OBSERVING", 0);
        when(batchSnapshotService.scan(job, profile())).thenReturn(snapshot("st/a/1.dcm"));
        when(sourceQuiescencePolicy.evaluate(eq("xxx2/1"), any(), any(), anyBoolean(),
                eq(NOW))).thenReturn(hold("快照缺失"));

        service.process(job, profile());

        assertTrue(dispatchEligibility.isEligible("xxx2/1", NOW),
                "异常持有不登记到期，保持可领取轮询");
    }

    @Test
    void releasedQuiescenceChainsObservingToTransferringThenPublishes() {
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = staged(null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        // FilePublicationPlan/Result 为 final 值对象：用真实实例（单文件 CREATE_NEW）
        java.nio.file.Path finalPath = java.nio.file.Paths.get("/final/st/a/1.dcm");
        FilePublicationPlan plan = new FilePublicationPlan(new StudyJobKey("xxx2", "st/a", 1L),
                Collections.singletonList(ok), Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.FinalFileDecision(
                                com.ykys.dicomparser.domain.model.FinalFileDecision.Type.CREATE_NEW,
                                finalPath, "sha", null)));
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                finalPath, "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 连续段内转移：OBSERVING→READY→TRANSFERRING（保令牌）→发布后 STAGED
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.OBSERVING), eq(SyncJobState.READY), eq("tok"),
                isNull(), eq(false));
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.READY), eq(SyncJobState.TRANSFERRING), eq("tok"),
                isNull(), eq(false));
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.STAGED), eq("tok"),
                isNull(), eq(false));
        verify(image360PublishService).publishStableBatch(eq(job), any(), eq(before),
                eq(plan), any());
        // 成功轮清零已随交接移入 publishStableBatch 事务内（PR-V6e 修订，测试集
        // B03-0026）：段末交接 CAS 清令牌后编排层再写计数必撞守卫；真清零时序在
        // Image360PublishServiceTest.clearsParseFailureCounterBeforeHandoverCas 钉
        verify(jobRepository, never()).clearJobCounter(eq(job.getId()), any(),
                eq(com.ykys.dicomparser.domain.model.JobCounter.PARSE_FAILURE));
        verify(stagingFileRepository).cleanupOwnedArea(any());
    }

    // ==================== 失败投影 ====================

    @Test
    void unparseableKindProjectsTerminalFromTransferring() {
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult bad = staged(new ProcessingFailure(
                ProcessingFailure.Kind.BLANK_SOP_UID, "SOP UID 为空"), null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(bad));
        when(deterministicFailurePolicy.classifyConfirmed(anyList()))
                .thenReturn(com.ykys.dicomparser.domain.model.UnparseableKind.SOP_EMPTY);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.UNPARSEABLE),
                eq("tok"), any(), anyBoolean());
    }

    @Test
    void nonTerminalFailureRecordsBoundaryIncrementsCounterAndReturnsReady() {
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult flaky = staged(new ProcessingFailure(
                ProcessingFailure.Kind.TRANSFER_FAILED, "中断"), null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(flaky));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(image360PublishService).recordTransportFailure(eq(flaky), any());
        verify(jobRepository).incrementJobCounter(eq(job.getId()), eq("tok"),
                eq(com.ykys.dicomparser.domain.model.JobCounter.PARSE_FAILURE));
        // 失败释放：TRANSFERRING→READY 清令牌（段末交接）
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY), eq("tok"),
                isNull(), eq(true));
        verify(finalFilePublishService, never()).plan(any(), any(), anyList());
    }

    @Test
    void consecutiveDeterministicFailuresQuarantineFromTransferring() {
        // PR-V6c（测试集 D 族）：非终态类失败（传输/解析）连续达阈值后
        // 转 QUARANTINED 人工裁决——内容级失败重试永无成功，只退避会无限振荡
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult bad = staged(new ProcessingFailure(
                ProcessingFailure.Kind.PARSE_FAILED, "解析失败"), null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(bad));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(deterministicFailurePolicy.shouldQuarantine(anyInt())).thenReturn(true);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                eq("tok"), any(), anyBoolean());
        // 终局即收口：不再走失败释放回 READY
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY),
                any(), any(), anyBoolean());
    }

    // ==================== 纯附件目录无可注册影像（段 6.5） ====================

    @Test
    void pureAttachmentBatchConfirmedParksRegisteredFromTransferring() {
        // 2026-09-30 全文件口径批：零 DICOM 纯附件目录确认达成后不再终局
        // EMPTY_SOURCE「拉了就扔」——文件发布到最终路径、REGISTERED 停放
        // （注册暂缓等 360 调阅字段共识），不写 image360 注册面
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(1), any()))
                .thenReturn(confirmedEmpty(1));
        StagedFileResult held = heldAttachment();
        when(fileProcessingService.toAttachmentHoldView(eq(job), any(), anyList(), any()))
                .thenReturn(Collections.singletonList(held));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(held);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.REGISTERED),
                eq("tok"), contains(LedgerDownloadService.PURE_ATTACHMENT_HELD_MESSAGE),
                eq(true));
        // 停放不写注册面：无 image360 预检/发布事务、无 STAGED 交接、
        // 不再终局 EMPTY_SOURCE/QUAR
        verify(image360PublishService, never()).preflightStableBatch(any(), any(), any(), any());
        verify(image360PublishService, never()).publishStableBatch(any(), any(), any(),
                any(), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.STAGED),
                any(), any(), anyBoolean());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.EMPTY_SOURCE),
                any(), any(), anyBoolean());
        // 确认计数随停放清零（令牌围栏内、交接 CAS 前）、暂存区清理
        verify(jobRepository).clearJobCounter(eq(job.getId()), eq("tok"),
                eq(JobCounter.PARSE_FAILURE));
        verify(stagingFileRepository).cleanupOwnedArea(any());
    }

    @Test
    void pureAttachmentParkUnstableSecondScanRetriesWithoutPublish() {
        // 停放发布前的二扫稳定门禁（段 7 同款）：源端仍在写（上传中）不得发布
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(1), any()))
                .thenReturn(confirmedEmpty(1));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(new BatchStabilityPolicy.StabilityDecision(false,
                        Collections.singletonList("st/a/2.jpg size"), NOW, NOW));
        when(sourceStabilityEscalationPolicy.onChanged(anyString(), any()))
                .thenReturn(new SourceStabilityEscalationPolicy.Decision(false,
                        Duration.ofMinutes(5), false, Duration.ofMinutes(5)));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(finalFilePublishService, never()).plan(any(), any(), anyList());
        verify(fileProcessingService, never()).toAttachmentHoldView(any(), any(), anyList(),
                anyString());
        // 失败释放 TRANSFERRING→READY 清令牌；不得停放 REGISTERED
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY), eq("tok"),
                isNull(), eq(true));
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.REGISTERED), any(), any(), anyBoolean());
    }

    @Test
    void pureAttachmentParkEmptyHoldViewFallsBackWithoutPublish() {
        // 停放视图防御放弃（DICOM 混入/忽略行/成品缺失在视图层被整批拒绝）
        // 回到编排层的契约：不发布、不落 REGISTERED、不清确认计数、不清
        // 暂存（.ready 保留复用）——退回原退避口径，消息留痕下轮重走判据
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(1), any()))
                .thenReturn(confirmedEmpty(1));
        when(fileProcessingService.toAttachmentHoldView(eq(job), any(), anyList(), any()))
                .thenReturn(Collections.emptyList());
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        // 视图已到达且放弃：后续发布链、停放交接、源删终局全部不走
        verify(fileProcessingService).toAttachmentHoldView(eq(job), any(), anyList(), any());
        verify(finalFilePublishService, never()).plan(any(), any(), anyList());
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.REGISTERED), any(), any(), anyBoolean());
        // 确认计数不清（段 2 非空快照清 EMPTY_OBSERVATION 是另一码，不在此约束）
        verify(jobRepository, never()).clearJobCounter(any(), anyString(),
                eq(JobCounter.PARSE_FAILURE));
        verify(artifactRepository, never()).markFailed(any(), anyList(), any());
        // 退回原退避口径：失败释放清令牌 + 消息留痕 + 暂存保留复用
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY), eq("tok"),
                isNull(), eq(true));
        verify(jobRepository).updateMessageIfChanged(eq(job.getId()),
                any(SyncJobState.class), any(), contains("停放视图构造放弃"));
        verify(stagingFileRepository, never()).cleanupOwnedArea(any());
    }

    @Test
    void appendingPureAttachmentDeltaParksRegistered() {
        // 停放检查的附件追加载荷（全文件口径批）：REGISTERED 停放后医院补图
        // （非 DICOM）→ APPENDING 全目录重规划零候选同形态——免确认窗直接
        // 停放发布，APPENDING→REGISTERED 沿存量接管原边
        SyncJob job = job("APPENDING", 0);
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(artifactRepository.findByJobIds(anyList()))
                .thenReturn(new java.util.HashMap<Long, java.util.List<SyncArtifact>>());
        StagedFileResult held = heldAttachment();
        when(fileProcessingService.toAttachmentHoldView(eq(job), any(), anyList(), any()))
                .thenReturn(Collections.singletonList(held));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(held);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 追加纯附件批不走空源确认窗（目录已停放过、定性成立）
        verify(emptySourceReadinessPolicy, never()).onSuccessfulEmptySnapshot(any(),
                anyInt(), any());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq(SyncJobState.REGISTERED),
                eq("tok"), contains(LedgerDownloadService.PURE_ATTACHMENT_HELD_MESSAGE),
                eq(true));
        // 停放落款（2026-10-14 停放循环修复批）：纯附件停放同样回填 final_path
        // ——扫尾悬行判定与追加轮工作视图不再计入停放行
        verify(artifactRepository).backfillParkedPaths(eq(job.getId()),
                eq(java.util.Collections.singletonMap("1.jpg",
                        java.nio.file.Paths.get("/final/st/a/1.jpg").toString())));
        verify(image360PublishService, never()).publishStableBatch(any(), any(), any(),
                any(), any());
    }

    @Test
    void pureAttachmentParkMarksVanishedPendingArtifactsFailed() {
        // 停放即离开领取集：快照不在场的 PENDING 工件按源删对称批口径标
        // FAILED/SOURCE_VANISHED——文件回来时发现层按该落款复位追加载荷
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(1), any()))
                .thenReturn(confirmedEmpty(1));
        StagedFileResult held = heldAttachment();
        when(fileProcessingService.toAttachmentHoldView(eq(job), any(), anyList(), any()))
                .thenReturn(Collections.singletonList(held));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(held);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));
        SyncArtifact vanished = new SyncArtifact();
        vanished.setJobId(job.getId());
        vanished.setRemotePath("2.jpg"); // 检查根相对；快照只有 1.jpg
        vanished.setState("PENDING");
        SyncArtifact present = new SyncArtifact();
        present.setJobId(job.getId());
        present.setRemotePath("1.jpg");
        present.setState("PENDING");
        java.util.Map<Long, java.util.List<SyncArtifact>> artifacts = new java.util.HashMap<>();
        artifacts.put(job.getId(), Arrays.asList(vanished, present));
        when(artifactRepository.findByJobIds(anyList())).thenReturn(artifacts);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 不在场工件 SOURCE_VANISHED 终局；在场工件保持 PENDING 不动
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Collections.singletonList("2.jpg")),
                eq(VanishedArtifactReaper.ERROR_CLASS));
    }

    @Test
    void pureAttachmentBatchBelowConfirmationRetriesWithBackoff() {
        // 确认窗未满（次数/跨度不足）：保持退避重试，计数持久续证，不终局
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(1), any()))
                .thenReturn(decision(false, false, 1));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        // 未确认：失败释放 TRANSFERRING→READY 清令牌（暂存复用免重传），不终局
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY), eq("tok"),
                isNull(), eq(true));
        verify(jobRepository, never()).compareAndSetState(any(),
                any(SyncJobState.class), eq(SyncJobState.EMPTY_SOURCE), any(), any(), anyBoolean());
        verify(jobRepository, never()).compareAndSetState(any(),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED), any(), any(), anyBoolean());
    }

    @Test
    void pureAttachmentGuardSkippedWhenDicomPresent() {
        // 批内混入 DICOM 分类文件（哪怕解析失败）：可能真损坏，不走快速终局，
        // 保持原确定性失败退避口径
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        StagedFileResult badDcm = staged(new ProcessingFailure(
                ProcessingFailure.Kind.PARSE_FAILED, "解析失败"), null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(jpg, badDcm));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(emptySourceReadinessPolicy, never()).onSuccessfulEmptySnapshot(
                any(), anyInt(), any());
    }

    @Test
    void pureAttachmentGuardSkippedWhenStudyBound() {
        // 台账已绑 Study UID（接管降级批形态）：播种有归属能正常发布，
        // 不按无可注册影像终局
        SyncJob job = job("OBSERVING", 0);
        job.setStudyInstanceUid("1.2.3.4");
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(emptySourceReadinessPolicy, never()).onSuccessfulEmptySnapshot(
                any(), anyInt(), any());
    }

    @Test
    void pureAttachmentGuardSkippedWhenTransferFailed() {
        // 传输失败混入（可自愈）：不按无可注册影像终局，走原失败退避
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.TRANSFER_FAILED, "中断"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(emptySourceReadinessPolicy, never()).onSuccessfulEmptySnapshot(
                any(), anyInt(), any());
    }

    @Test
    void pureAttachmentAtQuarantineThresholdWithShortSpanFallsBackToQuarantine() {
        // 2026-09-29 外审 FOUR-5：纯附件观察跨度长期不足（等待窗/最小跨度没凑满）
        // 而计数已到确定性失败阈值——原未确认分支无条件释放回 READY 使"涨到 5
        // 仍走原终局兜底"的承诺成死码；修后低于阈值才释放，达阈值落 QUAR 终局
        SyncJob job = job("OBSERVING", 0);
        job.setParseFailureCount(4); // 递增后=5=阈值
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(5), any()))
                .thenReturn(decision(false, true, 5)); // 次数够、跨度不足
        when(deterministicFailurePolicy.shouldQuarantine(anyInt()))
                .thenAnswer(inv -> (int) inv.getArgument(0) >= 5);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                eq("tok"), contains("确定性失败连续5次"), anyBoolean());
        // 阈值已到不得再释放回 READY（原缺陷=人工出口消失、无限退避）
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY),
                any(), any(), anyBoolean());
    }

    @Test
    void pureAttachmentAtQuarantineThresholdWithinWaitWindowKeepsObserving() {
        SyncJob job = job("OBSERVING", 0);
        job.setParseFailureCount(4); // 递增后=5=阈值
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), eq(5), any()))
                .thenReturn(decision(false, true, false, 5)); // 次数够、仍在等待窗
        when(deterministicFailurePolicy.shouldQuarantine(anyInt()))
                .thenAnswer(inv -> (int) inv.getArgument(0) >= 5);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        // 阈值已到但窗未过：不得落 QUAR 兜底，继续观察（释放回退避重试）
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY),
                any(), any(), anyBoolean());
    }

    @Test
    void pureAttachmentParkEdgePassesRealTransitionPolicy() {
        // 2026-09-30 全文件口径批：停放交接 TRANSFERRING→REGISTERED 沿存量
        // 接管原边——真实仓储 compareAndSetState 前置 assertLegal 必过（沿用
        // 2026-09-29 外审 FOUR-3 的真策略接桩防漏边回归手法）
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult jpg = stagedAttachment(new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, "附件归属无候选（候选数=0）"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(jpg));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(emptySourceReadinessPolicy.onSuccessfulEmptySnapshot(eq(job), anyInt(), any()))
                .thenReturn(confirmedEmpty(3));
        StagedFileResult held = heldAttachment();
        when(fileProcessingService.toAttachmentHoldView(eq(job), any(), anyList(), any()))
                .thenReturn(Collections.singletonList(held));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(held);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));
        when(jobRepository.compareAndSetState(any(), any(SyncJobState.class),
                any(SyncJobState.class), anyString(), any(), anyBoolean()))
                .thenAnswer(inv -> {
                    new LedgerTransitionPolicy().assertLegal(
                            (SyncJobState) inv.getArgument(1),
                            (SyncJobState) inv.getArgument(2));
                    return StateTransitionResult.SUCCEEDED;
                });

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.REGISTERED),
                eq("tok"), contains(LedgerDownloadService.PURE_ATTACHMENT_HELD_MESSAGE),
                anyBoolean());
    }

    @Test
    void consecutiveDataConflictsQuarantineFromTransferring() {
        // PR-V6c（测试集 D01/D02）：final 已存在不同内容是持久事实（暂存/目标
        // 双 SHA 实锤），重试永无成功——计入连续确定性失败计数，达阈值转
        // QUARANTINED，不再 TRANSFERRING↔READY 无限振荡（实测 27/35 次领取）。
        // PR-V6e 钉死基数语义：预置 4 次冲突基数，首次冲突即第 5 次——若清零点
        // 误放批处理干净处（conflict 之前），基数被抹、消息退化成"连续1次"
        SyncJob job = job("OBSERVING", 0);
        job.setParseFailureCount(4);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(staged(null, dicom("1.2.3"))));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenThrow(new DataConflictException(
                        "最终路径已存在不同内容: /final/st/a/1.dcm 暂存 aa 目标 bb"));
        when(deterministicFailurePolicy.shouldQuarantine(anyInt()))
                .thenAnswer(inv -> (int) inv.getArgument(0) >= 5);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                eq("tok"), contains("数据冲突连续5次"), anyBoolean());
        // 终局即收口：不再走失败释放回 READY
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY),
                any(), any(), anyBoolean());
    }

    @Test
    void stagedDataConflictAfterThresholdQuarantinesFromStaged() {
        SyncJob job = job("STAGED", 0);
        job.setStudyInstanceUid("1.2.3");
        job.setParseFailureCount(4);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));
        StringBuilder kiloSql = new StringBuilder(
                "image360 唯一索引冲突（同 SOP 已在其它路径或同键并发写入）: "
                        + "dom xxx3/ImageData/st/20260101/a.dcm；数据库: "
                        + "PreparedStatementCallback; SQL [");
        for (int i = 0; i < 60; i++) {
            kiloSql.append("INSERT INTO image360 VALUES ");
        }
        kiloSql.append("]");
        doThrow(new DataConflictException(kiloSql.toString()))
                .when(image360PublishService).publishStableBatch(any(), any(), any(),
                        any(), any());
        when(deterministicFailurePolicy.shouldQuarantine(anyInt()))
                .thenAnswer(inv -> (int) inv.getArgument(0) >= 5);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        // 终局消息直写 sync_job.message VARCHAR(512)：千字级冲突细节必须被
        // 截断，否则超长 UPDATE 报错反令终局 CAS 每轮炸成新的永卡循环
        ArgumentCaptor<String> quarMsg = ArgumentCaptor.forClass(String.class);
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.STAGED), eq(SyncJobState.QUARANTINED),
                eq("tok"), quarMsg.capture(), anyBoolean());
        assertTrue(quarMsg.getValue().contains("数据冲突连续5次"));
        assertTrue(quarMsg.getValue().length() <= 512);
        // 终局即收口：不走 STAGED 原地释放回环
        verify(jobRepository, never()).releaseLease(eq(job.getId()),
                eq(SyncJobState.STAGED), any());
    }

    @Test
    void dataConflictBelowThresholdReleasesBackToReady() {
        // 未达阈值：保留人工关注告警 + 退避释放，运维窗口内清理冲突文件可自愈
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(staged(null, dicom("1.2.3"))));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenThrow(new DataConflictException(
                        "最终路径已存在不同内容: /final/st/a/1.dcm 暂存 aa 目标 bb"));
        when(deterministicFailurePolicy.shouldQuarantine(anyInt())).thenReturn(false);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY),
                eq("tok"), isNull(), eq(true));
    }

    @Test
    void appendingDataConflictQuarantinesImmediately() {
        // P1 兜底（2026-09-11 灰度审查）：追加批数据冲突原只在 TRANSFERRING 态
        // 计阈值终局，APPENDING 态每轮整目录重下永不收口——确定性冲突事实
        // 即刻终局（与 bindStudyUidIfPresent 追加冲突终局同款）
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(staged(null, dicom("1.2.3"))));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenThrow(new DataConflictException(
                        "最终路径已存在不同内容: /final/st/a/1.dcm 暂存 aa 目标 bb"));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq(SyncJobState.QUARANTINED),
                eq("tok"), contains("追加批数据冲突"), anyBoolean());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.JOB_STATE_CHANGED), eq("quarantined: appending data-conflict"));
    }

    @Test
    void studyUidBindConflictQuarantinesWithEvent() {
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(staged(null, dicom("1.9.9"))));
        when(jobRepository.bindStudyUid(job.getId(), "1.9.9"))
                .thenReturn(StudyUidBindResult.CONFLICT);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                eq("tok"), any(), anyBoolean());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"), anyString(), anyString());
    }

    @Test
    void crossJobStudyUidConflictQuarantinesWithEvent() {
        // 同院另一目录已绑定同 UID（uk_hospital_study_uid 唯一键挡下）：
        // 后到目录同样 QUARANTINED，消息区分跨 job 归属冲突（PR-V6a §21 #26）
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(staged(null, dicom("1.9.9"))));
        when(jobRepository.bindStudyUid(job.getId(), "1.9.9"))
                .thenReturn(StudyUidBindResult.CROSS_JOB_CONFLICT);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                eq("tok"), any(), anyBoolean());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"), anyString(), anyString());
    }

    @Test
    void sharedStudyDirectoryContinuesThroughPublication() {
        verifyRecoveryPublishes(true);
    }

    @Test
    void explicitStudyDriftHandlesBothMixedBatchAndBindConflict() {
        verifyRecoveryPublishes(false);
    }

    private void verifyRecoveryPublishes(boolean shared) {
        verifyRecoveryPublishes(shared, false, true);
    }

    @Test
    void firstMixedStudyBatchPersistsIdentityBeforeBindingAndPublishes() {
        verifyRecoveryPublishes(false, true, true);
    }

    @Test
    void firstMixedStudyBatchCannotBindAfterLosingIdentityWriteClaim() {
        verifyRecoveryPublishes(false, true, false);
    }

    private void verifyRecoveryPublishes(boolean shared, boolean initial, boolean identityWriteSucceeds) {
        SyncJob job = job("OBSERVING", 0);
        HospitalProfile enabled = profile().toBuilder().allowSharedStudyDirectories(shared)
                .allowDirectoryStudyUidDrift(!shared).build();
        if (!initial) {
            job.setPatientId("P-1"); job.setAccessionNumber("ACC-1");
            job.setStudyDate(new java.util.Date(0));
            if (!shared) job.setStudyInstanceUid("1.2.3");
        }
        when(jobRepository.updateStudyMetadata(eq(job.getId()), eq("tok"), any()))
                .thenReturn(identityWriteSucceeds);
        BatchSnapshot before = shared ? snapshot("st/a/1.dcm") : snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, enabled)).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(), any())).thenReturn(released());
        java.util.List<StagedFileResult> files = new java.util.ArrayList<>();
        java.util.List<com.ykys.dicomparser.domain.model.FinalFileDecision> decisions = new java.util.ArrayList<>();
        int index = 0;
        for (RemoteFileSnapshot source : before.getFiles().values()) {
            index++;
            files.add(new StagedFileResult(source, com.ykys.dicomparser.domain.model.FileCategory.STANDARD_DICOM,
                    true, true, null, null, 100L, "sha", dicom("9.8." + index),
                    parseOutput("9.8." + index, "series").getStudyTags(), null, null));
            decisions.add(new com.ykys.dicomparser.domain.model.FinalFileDecision(
                    com.ykys.dicomparser.domain.model.FinalFileDecision.Type.CREATE_NEW,
                    java.nio.file.Paths.get("/final/st/a/" + index + ".dcm"), "sha", null));
        }
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any())).thenReturn(files);
        when(jobRepository.bindStudyUid(job.getId(), "9.8.1")).thenReturn(shared
                ? StudyUidBindResult.CROSS_JOB_CONFLICT
                : initial ? StudyUidBindResult.BOUND : StudyUidBindResult.CONFLICT);
        if (shared) {
            SharedStudyDirectoryService links = mock(SharedStudyDirectoryService.class);
            org.springframework.test.util.ReflectionTestUtils.setField(service, "sharedStudyDirectories", links);
            when(links.tryLink(eq(job), eq(enabled), eq("9.8.1"), any())).thenReturn(true);
        }
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean())).thenReturn(stable());
        FilePublicationPlan plan = new FilePublicationPlan(new StudyJobKey("xxx2", "st/a", 1L), files, decisions);
        when(finalFilePublishService.plan(any(), any(), anyList())).thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(new FilePublicationResult(Collections.emptyList()));
        DownloadJobResult result = service.process(job, enabled);
        if (initial && !identityWriteSucceeds) {
            verify(jobRepository, never()).bindStudyUid(any(), any());
            verify(image360PublishService, never()).publishStableBatch(any(), any(), any(), any(), any());
            assertFalse(result.getType() == DownloadJobResult.Type.COMPLETED);
            return;
        }
        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        if (initial) {
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(jobRepository);
            order.verify(jobRepository).updateStudyMetadata(eq(job.getId()), eq("tok"), any());
            order.verify(jobRepository).bindStudyUid(job.getId(), "9.8.1");
            assertEquals("P-1", job.getPatientId());
            assertEquals("ACC-1", job.getAccessionNumber());
            assertTrue(com.ykys.dicomparser.domain.policy.DirectoryStudyDriftPolicy.permitsMetadata(
                    enabled, job, files.get(1).getStudyTags()));
        }
        verify(image360PublishService).publishStableBatch(eq(job), eq(enabled), eq(before), eq(plan), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()), any(), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
    }

    @Test
    void studyUidBindConflictToleratedBySeriesContinuityPublishesOn() {
        // v3.67 uk 批（1175891 绑定冲突尾段）：已绑 Study X 与文件头 Y 不一致
        // 且差异落段 3 之外（形态等价恒 false）＝设备重发 Study UID——文件头
        // 系列键落在本 job 的 sync_series 行集（发布事务落的本检查解析产物，
        // 系列连续性铁证）＝容忍跳过绑定继续发布，不再整目录终局 QUARANTINED
        SyncJob job = job("OBSERVING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.9.9"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.9.9"))
                .thenReturn(StudyUidBindResult.CONFLICT);
        when(seriesRepository.findByJob(job.getId()))
                .thenReturn(Collections.singletonList(new ParsedSeriesMetadata("1.9.1", "FTP")));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(image360PublishService).publishStableBatch(eq(job), any(), any(), any(), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
    }

    @Test
    void studyUidBindConflictToleratedByNarrowChannelAndPatientIdentityPublishesOn() {
        // v3.68 证据批（外审 R1 改联合通道）；v3.69（外审 R2）补检查日期窗：
        // (2)∧(4)∧(5) 联合辅助通道——文件头 Study 无点分（窄通道，归属证据
        // 交行集）∧同一 staged 行上患者同一性（姓名 trim 相等∧出生日期毫秒
        // 相等）∧检查日期同窗（相差 ≤1 天，跨午夜不误伤）＝容忍继续发布。
        // 缺一不可（见下方反例家族）
        SyncJob job = job("OBSERVING", 0);
        job.setStudyInstanceUid("1.2.3");
        job.setPatientName("张三");
        job.setPatientBirthDate(new java.util.Date(0));
        job.setStudyDate(new java.util.Date(0));
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("FTP", "st/a/1.dcm"),
                        new TreeSet<>(), "/st/a", 100L, null, null, false),
                com.ykys.dicomparser.domain.model.FileCategory.STANDARD_DICOM,
                true, true, null, null, 0L, null, dicom("12345"),
                new ParsedStudyMetadata("P-1", "张三", new java.util.Date(0), "M", "040Y",
                        new java.util.Date(0), "080000", "ACC-1", null, null, null),
                null, null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "12345"))
                .thenReturn(StudyUidBindResult.CONFLICT);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(image360PublishService).publishStableBatch(eq(job), any(), any(), any(), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
    }

    @Test
    void studyUidBindConflictNarrowChannelSamePatientDistantStudyDateQuarantines() {
        // v3.69 证据批（外审 R2 反例）：同一患者（姓名生日相等）∧无点分∧无
        // 系列连续性，但 staged 头检查日期比 job 晚 60 天、Accession 不同＝
        // 相隔检查重发——辅助通道缺检查日期窗证据，照旧终局 QUARANTINED
        //（修复前该形态被 (2)∧(4) 交集放行，影像误挂本检查名下）
        SyncJob job = job("OBSERVING", 0);
        job.setStudyInstanceUid("1.2.3");
        job.setPatientName("张三");
        job.setPatientBirthDate(new java.util.Date(0));
        job.setStudyDate(new java.util.Date(0));
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("FTP", "st/a/1.dcm"),
                        new TreeSet<>(), "/st/a", 100L, null, null, false),
                com.ykys.dicomparser.domain.model.FileCategory.STANDARD_DICOM,
                true, true, null, null, 0L, null, dicom("12345"),
                new ParsedStudyMetadata("P-1", "张三", new java.util.Date(0), "M", "040Y",
                        new java.util.Date(60L * 24L * 60L * 60L * 1000L), "080000",
                        "ACC-2", null, null, null),
                null, null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "12345"))
                .thenReturn(StudyUidBindResult.CONFLICT);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                eq("tok"), any(), anyBoolean());
        verify(image360PublishService, never()).publishStableBatch(any(), any(), any(), any(), any());
    }

    @Test
    void studyUidBindConflictNarrowChannelWithoutJobStudyDateQuarantines() {
        // v3.69 证据批（外审 R2 保守钉）：job 检查级元数据缺失（studyDate
        // 未落）＝辅助通道组成件不完整，通道不成立——保守回 QUAR 不误放
        //（5 笔 uk 形态 b job 从未走通发布、检查级列全空即此形态）
        SyncJob job = job("OBSERVING", 0);
        job.setStudyInstanceUid("1.2.3");
        job.setPatientName("张三");
        job.setPatientBirthDate(new java.util.Date(0));
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("FTP", "st/a/1.dcm"),
                        new TreeSet<>(), "/st/a", 100L, null, null, false),
                com.ykys.dicomparser.domain.model.FileCategory.STANDARD_DICOM,
                true, true, null, null, 0L, null, dicom("12345"),
                new ParsedStudyMetadata("P-1", "张三", new java.util.Date(0), "M", "040Y",
                        new java.util.Date(0), "080000", "ACC-1", null, null, null),
                null, null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "12345"))
                .thenReturn(StudyUidBindResult.CONFLICT);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(image360PublishService, never()).publishStableBatch(any(), any(), any(), any(), any());
    }

    @Test
    void studyUidBindConflictNarrowChannelDifferentPatientQuarantines() {
        // v3.68 证据批（外审 R1 反例 1）：无点分（窄通道成立）但患者姓名不等
        // ＝他患者批次混入——(2) 单独不再放行，照旧终局 QUARANTINED
        SyncJob job = job("OBSERVING", 0);
        job.setStudyInstanceUid("1.2.3");
        job.setPatientName("张三");
        job.setPatientBirthDate(new java.util.Date(0));
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("FTP", "st/a/1.dcm"),
                        new TreeSet<>(), "/st/a", 100L, null, null, false),
                com.ykys.dicomparser.domain.model.FileCategory.STANDARD_DICOM,
                true, true, null, null, 0L, null, dicom("67890"),
                new ParsedStudyMetadata("P-2", "李四", new java.util.Date(0), "F", "050Y",
                        new java.util.Date(0), "080000", "ACC-2", null, null, null),
                null, null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "67890"))
                .thenReturn(StudyUidBindResult.CONFLICT);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                eq("tok"), any(), anyBoolean());
        verify(image360PublishService, never()).publishStableBatch(any(), any(), any(), any(), any());
    }

    @Test
    void studyUidBindConflictDottedSamePatientWithoutSeriesContinuityQuarantines() {
        // v3.68 证据批（外审 R1 反例 2）：同一患者但文件头 Study 点分且系列
        // 键不在本 job 行集（无连续性铁证）＝相隔检查重发/串目录——(4) 单独
        // 不再放行，照旧终局 QUARANTINED
        SyncJob job = job("OBSERVING", 0);
        job.setStudyInstanceUid("1.2.3");
        job.setPatientName("张三");
        job.setPatientBirthDate(new java.util.Date(0));
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("FTP", "st/a/1.dcm"),
                        new TreeSet<>(), "/st/a", 100L, null, null, false),
                com.ykys.dicomparser.domain.model.FileCategory.STANDARD_DICOM,
                true, true, null, null, 0L, null, dicom("1.9.9"),
                new ParsedStudyMetadata("P-1", "张三", new java.util.Date(0), "M", "040Y",
                        new java.util.Date(0), "080000", "ACC-1", null, null, null),
                null, null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.9.9"))
                .thenReturn(StudyUidBindResult.CONFLICT);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                eq("tok"), any(), anyBoolean());
        verify(image360PublishService, never()).publishStableBatch(any(), any(), any(), any(), any());
    }

    @Test
    void multiStudyBatchQuarantinesWithEvent() {
        // 6.8-6 批内一致性（2026-09-10 审核 P0-1）：首轮门禁无台账值可比
        // （expected=null 全放行），首绑只取第一个文件的 UID——混装目录不拦
        // 会把 B 检查的影像发布并注册到 A 名下。distinct >1 即归属冲突终局，
        // 且先于首绑（不绑定任何一个）
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(
                        staged(null, dicom("1.2.3")),
                        staged(null, dicom("1.2.4"))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                eq("tok"), contains("2 个 Study"), anyBoolean());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"), anyString(), anyString());
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
    }

    @Test
    void mixedBatchAttributionConflictRowPartialPublishesCleanSubset() {
        // 归属冲突并入解析类（2026-09-20 xxx5 切换提速批）：确定性归属落地后
        // 冲突仅剩零候选/门禁违例/端点码不一致，均为重试不可解的事实冲突——
        // 留整批回退=永久退避循环（xxx5 首日 mri 巨检查两轮全量重下实证）；
        // 单 Study 批混入冲突行照样部分发布，失败子集投影 + 工件 FAILED
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        StagedFileResult bad = stagedAt("st/a/2.dcm", new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT,
                "Study UID 与台账不符"), dicom("1.9.9"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(ok, bad));
        // 在库有主形态（归属冲突证据分拆，2026-10-13）：SOP 已在他检查名下
        // 发布成功——保留 ATTRIBUTION_CONFLICT（纯登记侧指纹）；无在库证据
        // 的分拆见 mixedBatchAttributionConflictWithoutOwnerEvidenceMarksUnattributed
        when(image360PublishService.hasSuccessRowForSop(anyString(), anyString()))
                .thenReturn(true);
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 冲突行不进发布计划，失败投影按解析类记行 + 工件 FAILED
        verify(finalFilePublishService).plan(any(StudyJobKey.class), any(),
                argThat(files -> files != null && files.size() == 1 && files.get(0) == ok));
        verify(image360PublishService).recordParseFailure(eq(bad), any());
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")), eq("ATTRIBUTION_CONFLICT"));
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
        verify(jobRepository).bindStudyUid(job.getId(), "1.2.3");
    }

    @Test
    void mixedBatchAttributionConflictWithoutOwnerEvidenceMarksUnattributed() {
        // 归属冲突证据分拆（2026-10-13）：同上形态但域内查无该 SOP 成功行＝
        // 无主——文件本体可能未同步，工件终局类改写 UNATTRIBUTED 进监控
        // 失败面显形；无 sop 的附件零候选结构性无从举证，同判无主
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm", "st/a/3.jpg");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        StagedFileResult badDicom = stagedAt("st/a/2.dcm", new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT,
                "Study UID 与台账不符"), dicom("1.9.9"));
        StagedFileResult badAttachment = stagedAt("st/a/3.jpg", new ProcessingFailure(
                ProcessingFailure.Kind.ATTRIBUTION_CONFLICT,
                "附件归属无候选（候选数=0）"), null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(ok, badDicom, badAttachment));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 证据反查只对有 sop 的 DICOM 行发起（附件无 sop 不查）
        verify(image360PublishService, times(1)).hasSuccessRowForSop(
                anyString(), anyString());
        verify(image360PublishService).hasSuccessRowForSop(anyString(), eq("1.2.840.1"));
        // 两类无主冲突同桶 UNATTRIBUTED（监控失败面显形口径）
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Arrays.asList("2.dcm", "3.jpg")), eq("UNATTRIBUTED"));
    }

    @Test
    void mixedBatchPartialPublishesCleanSubsetWithFailedArtifacts() {
        // 2026-09-10 审核批 1 缺陷 1（D16-0004）：单 Study 批混入解析类坏文件
        // 不再整批短路——干净子集照常发布，失败子集记失败行 + 工件 FAILED；
        // 混合轮不计连续失败计数（成功轮清零语义，无 QUARANTINED 终局）
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        StagedFileResult bad = stagedAt("st/a/2.dcm", new ProcessingFailure(
                ProcessingFailure.Kind.PARSE_FAILED, "truncated"), null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(ok, bad));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 计划只装干净子集（坏文件不得进发布）
        verify(finalFilePublishService).plan(any(StudyJobKey.class), any(),
                argThat(files -> files != null && files.size() == 1 && files.get(0) == ok));
        // 失败投影：image360 失败行 + 工件 FAILED（检查根相对路径 + 失败类名）
        verify(image360PublishService).recordParseFailure(eq(bad), any());
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")), eq("PARSE_FAILED"));
        verify(messageFormatter).partialPublish(eq(1), eq(1), eq(0), anyString());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_PARTIAL_PUBLISH), contains("failed=1"));
        // 混合轮不进失败计数、不走确定性分类（段 6 整体让位段 7.5）
        verify(deterministicFailurePolicy, never()).classifyConfirmed(anyList());
        verify(jobRepository, never()).incrementJobCounter(any(), any(), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
    }

    @Test
    void appendingMixedBatchPartialPublishesInsteadOfQuarantine() {
        // 追加批混入确定性非法文件（E11 形态三同族、2026-09-10 缺陷 1）：
        // 坏文件是内容确定性问题，jar 无法区分"外源污染"与"端侧写坏"——
        // 逐文件终局（失败行+FAILED+事件）好过整目录 QUARANTINED 拦死后续
        // 好数据；全坏追加批仍走 APPENDING→QUARANTINED（下方既有用例钉）
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        StagedFileResult bad = stagedAt("st/a/2.dcm", new ProcessingFailure(
                ProcessingFailure.Kind.BLANK_SOP_UID, "SOP UID 为空"), null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(ok, bad));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(deterministicFailurePolicy, never()).classifyConfirmed(anyList());
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")), eq("BLANK_SOP_UID"));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_PARTIAL_PUBLISH), contains("failed=1"));
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
    }

    @Test
    void mixedBatchParksAttributionConflictsAlongsidePartialPublish() {
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        StagedFileResult conflict = stagedDicomConflict("st/a/2.dcm");
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(ok, conflict));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        // 停放改写：冲突行 → 停放行（镜像最终路径、失败清空），干净行回 remaining
        StagedFileResult held = heldDicom("st/a/2.dcm");
        when(fileProcessingService.rewriteAttributionConflictsToHold(eq(job), any(),
                anyList(), any())).thenReturn(
                new FileProcessingService.AttributionHoldRewrite(
                        Collections.singletonList(ok), Collections.singletonList(held)));
        FilePublicationPlan holdPlan = singleFilePlan(held);
        FilePublicationPlan mainPlan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(holdPlan, mainPlan);
        when(finalFilePublishService.publish(any())).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 停放计划先装冲突子集（镜像路径独立发布）、主计划只装干净子集
        verify(finalFilePublishService).plan(any(StudyJobKey.class), any(),
                argThat(files -> files != null && files.size() == 1 && files.get(0) == held));
        verify(finalFilePublishService).plan(any(StudyJobKey.class), any(),
                argThat(files -> files != null && files.size() == 1 && files.get(0) == ok));
        // 停放落款（2026-10-14 停放循环修复批）：final_path 按（job，检查根相对
        // 路径）回填——扫尾悬行判定与追加轮工作视图据此不再计入停放行，
        // 否则注册完成点每轮数到停放行转 APPENDING 整批重下再停放无限循环
        verify(artifactRepository).backfillParkedPaths(eq(job.getId()),
                eq(java.util.Collections.singletonMap("2.dcm",
                        java.nio.file.Paths.get("/final/st/a/2.dcm").toString())));
        // 归属冲突行不投影：无失败边界行、无工件 FAILED、无失败计数、无终局
        verify(image360PublishService, never()).recordParseFailure(any(), any());
        verify(artifactRepository, never()).markFailed(any(), anyList(), any());
        verify(jobRepository, never()).incrementJobCounter(any(), any(), any());
        verify(messageFormatter).partialPublish(eq(0), eq(1), eq(1), anyString());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_PARTIAL_PUBLISH), contains("held=1"));
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
    }

    @Test
    void appendingAllAttributionConflictDicomBatchParksRegistered() {
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/9.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(stagedDicomConflict("st/a/9.dcm")));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(artifactRepository.findByJobIds(anyList()))
                .thenReturn(new java.util.HashMap<Long, java.util.List<SyncArtifact>>());
        StagedFileResult held = heldDicom("st/a/9.dcm");
        when(fileProcessingService.rewriteAttributionConflictsToHold(eq(job), any(),
                anyList(), any())).thenReturn(
                new FileProcessingService.AttributionHoldRewrite(
                        Collections.emptyList(), Collections.singletonList(held)));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(held);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 归属冲突≠无可注册影像（DICOM 在场、字节完整）：不走空源确认窗
        verify(emptySourceReadinessPolicy, never()).onSuccessfulEmptySnapshot(any(),
                anyInt(), any());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq(SyncJobState.REGISTERED),
                eq("tok"), contains(LedgerDownloadService.ATTRIBUTION_HELD_MESSAGE),
                eq(true));
        // 停放不写注册面：无 image360 预检/发布事务、不落确定性终局
        verify(image360PublishService, never()).preflightStableBatch(any(), any(), any(), any());
        verify(image360PublishService, never()).publishStableBatch(any(), any(), any(),
                any(), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
        // 失败计数随停放清零（令牌围栏内、交接 CAS 前）、暂存区清理
        verify(jobRepository).clearJobCounter(eq(job.getId()), eq("tok"),
                eq(JobCounter.PARSE_FAILURE));
        // 停放落款（停放循环修复批）：final_path 回填先于停放交接 CAS
        verify(artifactRepository).backfillParkedPaths(eq(job.getId()),
                eq(java.util.Collections.singletonMap("9.dcm",
                        java.nio.file.Paths.get("/final/st/a/9.dcm").toString())));
        verify(stagingFileRepository).cleanupOwnedArea(any());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.JOB_STATE_CHANGED), contains("attribution-held"));
    }

    @Test
    void transferringAllAttributionConflictDicomBatchParksWithoutConfirmationWindow() {
        // 同上 TRANSFERRING 首程形态：全批归属冲突停放不依赖任何确认窗——
        // 纯附件窗（emptySource）与确定性失败兜底都不适用，首达即停放
        // （归属冲突重试永无成功、字节每轮重下到手即丢，晚判只丢带宽）
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/9.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(stagedDicomConflict("st/a/9.dcm")));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        StagedFileResult held = heldDicom("st/a/9.dcm");
        when(fileProcessingService.rewriteAttributionConflictsToHold(eq(job), any(),
                anyList(), any())).thenReturn(
                new FileProcessingService.AttributionHoldRewrite(
                        Collections.emptyList(), Collections.singletonList(held)));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(held);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(emptySourceReadinessPolicy, never()).onSuccessfulEmptySnapshot(any(),
                anyInt(), any());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.REGISTERED),
                eq("tok"), contains(LedgerDownloadService.ATTRIBUTION_HELD_MESSAGE),
                eq(true));
        // 停放落款（停放循环修复批）：TRANSFERRING 首程形态同样先落款再交接
        verify(artifactRepository).backfillParkedPaths(eq(job.getId()),
                eq(java.util.Collections.singletonMap("9.dcm",
                        java.nio.file.Paths.get("/final/st/a/9.dcm").toString())));
        verify(image360PublishService, never()).publishStableBatch(any(), any(), any(),
                any(), any());
        verify(jobRepository, never()).incrementJobCounter(any(), any(), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.JOB_STATE_CHANGED), contains("attribution-held"));
    }

    @Test
    void mixedBatchHoldPublishContentConflictFallsBackToFailureProjection() {
        // 停放发布撞最终路径内容冲突（DataConflictException）＝人工面：整组
        // 停放放弃、本轮还原原失败口径——失败行 + 工件 FAILED/UNATTRIBUTED
        // 照投，不越权覆写已落盘内容，也不拖垮干净子集的正常发布
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        StagedFileResult conflict = stagedDicomConflict("st/a/2.dcm");
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(ok, conflict));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        when(fileProcessingService.rewriteAttributionConflictsToHold(eq(job), any(),
                anyList(), any())).thenReturn(
                new FileProcessingService.AttributionHoldRewrite(
                        Collections.singletonList(ok),
                        Collections.singletonList(heldDicom("st/a/2.dcm"))));
        // 停放计划撞内容冲突 → 本轮还原原失败口径；主计划照常
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenThrow(new DataConflictException("最终路径内容与指纹不符"))
                .thenReturn(singleFilePlan(ok));
        when(finalFilePublishService.publish(any())).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 冲突行照旧投影：失败边界行 + 工件 FAILED（域内无 SOP 成功行 →
        // UNATTRIBUTED，2026-10-13 证据分拆口径不动）；停放整组放弃不落款
        // （无落款的停放=扫尾循环的种子，见停放循环修复批）
        verify(image360PublishService).recordParseFailure(eq(conflict), any());
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")), eq("UNATTRIBUTED"));
        verify(artifactRepository, never()).backfillParkedPaths(any(), any());
        verify(messageFormatter).partialPublish(eq(1), eq(1), eq(0), anyString());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_PARTIAL_PUBLISH), contains("held=0"));
    }

    @Test
    void appendRoundSkipsTerminalFailedArtifactsInProcessAllInput() {
        // 追加轮跳过已终局 FAILED 工件（2026-09-11 灰度审查 P3）：部分发布终局
        // 的坏文件每轮重进快照重下载，白耗整目录带宽——过滤视图只喂 processAll；
        // 无落款 PENDING 工件不过滤（等待处置；带 final_path 落款的停放行剔除
        // 见 appendRoundSkipsParkedArtifactsInProcessAllInput）；稳定性比对仍用
        // 原始前后快照
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact failedArtifact = new SyncArtifact();
        failedArtifact.setJobId(job.getId());
        failedArtifact.setRemotePath("2.dcm"); // 检查根相对
        failedArtifact.setState("FAILED");
        SyncArtifact pendingArtifact = new SyncArtifact();
        pendingArtifact.setJobId(job.getId());
        pendingArtifact.setRemotePath("1.dcm");
        pendingArtifact.setState("PENDING");
        java.util.Map<Long, java.util.List<SyncArtifact>> artifacts = new java.util.HashMap<>();
        artifacts.put(job.getId(), Arrays.asList(failedArtifact, pendingArtifact));
        when(artifactRepository.findByJobIds(anyList())).thenReturn(artifacts);
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // processAll 收到过滤视图：FAILED 的 2.dcm 剔除，PENDING 的 1.dcm 保留
        verify(fileProcessingService).processAll(eq(job), any(), argThat(snapshot ->
                snapshot != null && snapshot.getFiles().size() == 1
                        && snapshot.getFiles().containsKey(new RemoteFileKey("FTP", "st/a/1.dcm"))),
                any(), any());
        // 稳定性比对仍用原始快照（过滤视图会伪装"文件消失"的不稳定）
        verify(batchStabilityPolicy).compare(eq(before), eq(before), anyBoolean());
        // 解析类 FAILED（error_class 非 SOURCE_VANISHED）不在复位之列——重下是纯 FTP 浪费
        verify(artifactRepository, never()).resetSourceVanished(any(), anyList());
    }

    @Test
    void appendRoundSkipsParkedArtifactsInProcessAllInput() throws Exception {
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact parkedArtifact = new SyncArtifact();
        parkedArtifact.setJobId(job.getId());
        parkedArtifact.setRemotePath("2.dcm"); // 检查根相对
        parkedArtifact.setState("PENDING");
        Path parkedMirror = java.nio.file.Files.createTempFile("parked-2-", ".dcm");
        java.nio.file.Files.write(parkedMirror, new byte[100]); // 与快照长度一致（快照夹具=100）
        parkedMirror.toFile().deleteOnExit();
        parkedArtifact.setFinalPath(parkedMirror.toAbsolutePath().toString()); // 停放落款
        SyncArtifact pendingArtifact = new SyncArtifact();
        pendingArtifact.setJobId(job.getId());
        pendingArtifact.setRemotePath("1.dcm");
        pendingArtifact.setState("PENDING");
        java.util.Map<Long, java.util.List<SyncArtifact>> artifacts = new java.util.HashMap<>();
        artifacts.put(job.getId(), Arrays.asList(parkedArtifact, pendingArtifact));
        when(artifactRepository.findByJobIds(anyList())).thenReturn(artifacts);
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // processAll 收到过滤视图：落款停放的 2.dcm 剔除，无落款 PENDING 的
        // 1.dcm 保留（新文件/未处理行不受落款机制牵连）
        verify(fileProcessingService).processAll(eq(job), any(), argThat(snapshot ->
                snapshot != null && snapshot.getFiles().size() == 1
                        && snapshot.getFiles().containsKey(new RemoteFileKey("FTP", "st/a/1.dcm"))),
                any(), any());
        // 稳定性比对仍用原始快照（剔除停放行会伪装"文件消失"的不稳定）
        verify(batchStabilityPolicy).compare(eq(before), eq(before), anyBoolean());
        // 停放行不进失败复位通道（state 是 PENDING，本就不在复位谓词内）
        verify(artifactRepository, never()).resetSourceVanished(any(), anyList());
    }

    // ==================== 源删悬行收容（2026-09-23 源删对称批）====================

    @Test
    void appendingVanishedDanglingRetiredAfterConfirmations() {
        SyncJob job = job("APPENDING", 0);
        job.setSourceMissingCount(2);
        // 指纹与计数同集合配套（审 F2：无指纹即视为新集合，计数被重置为 1）
        job.setSourceMissingFingerprint(VanishedArtifactReaper.missingFingerprint(
                Collections.singletonList("2.dcm")));
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(artifactRepository.findPendingDangling(eq(job.getId()), anyString()))
                .thenReturn(Collections.singletonList("2.dcm"));
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")),
                eq(VanishedArtifactReaper.ERROR_CLASS));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.ARTIFACT_SOURCE_VANISHED), contains("files=1"));
        verify(jobRepository).clearJobCounter(eq(job.getId()), eq("tok"),
                eq(JobCounter.SOURCE_MISSING));
    }

    @Test
    void appendingVanishedDanglingBelowConfirmationsKeepsCounting() {
        // 防抖未满（0→1 < 3）：只递增计数不除名——医院删错马上放回的窗口不被误杀
        SyncJob job = job("APPENDING", 0);
        job.setSourceMissingCount(0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(artifactRepository.findPendingDangling(eq(job.getId()), anyString()))
                .thenReturn(Collections.singletonList("2.dcm"));
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(artifactRepository, never()).markFailed(any(), anyList(), any());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(SyncEventTypes.ARTIFACT_SOURCE_VANISHED), anyString());
    }

    @Test
    void appendingDanglingAllPresentClearsStaleCounter() {
        // 悬行全在源端快照（齐备回归）＝相反证据：清残留计数——防后续新悬行
        // 带旧计数误加速；不除名
        SyncJob job = job("APPENDING", 0);
        job.setSourceMissingCount(2);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(artifactRepository.findPendingDangling(eq(job.getId()), anyString()))
                .thenReturn(Collections.singletonList("2.dcm"));
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(jobRepository).clearJobCounter(eq(job.getId()), eq("tok"),
                eq(JobCounter.SOURCE_MISSING));
        verify(artifactRepository, never()).markFailed(any(), anyList(), any());
    }

    @Test
    void vanishedArtifactReappearingIsResetAndNotSkipped() {
        // 源删除名工件同名回归（除名不是单行道）：FAILED/SOURCE_VANISHED 的 2.dcm
        // 重现在源端——复位 PENDING 重走下载，processAll 视图两文件都在（不剥）
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact vanishedArtifact = new SyncArtifact();
        vanishedArtifact.setJobId(job.getId());
        vanishedArtifact.setRemotePath("2.dcm");
        vanishedArtifact.setState("FAILED");
        vanishedArtifact.setErrorClass(VanishedArtifactReaper.ERROR_CLASS);
        SyncArtifact pendingArtifact = new SyncArtifact();
        pendingArtifact.setJobId(job.getId());
        pendingArtifact.setRemotePath("1.dcm");
        pendingArtifact.setState("PENDING");
        java.util.Map<Long, java.util.List<SyncArtifact>> artifacts = new java.util.HashMap<>();
        artifacts.put(job.getId(), Arrays.asList(vanishedArtifact, pendingArtifact));
        when(artifactRepository.findByJobIds(anyList())).thenReturn(artifacts);
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(artifactRepository).resetSourceVanished(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")));
        verify(fileProcessingService).processAll(eq(job), any(), argThat(snapshot ->
                snapshot != null && snapshot.getFiles().size() == 2
                        && snapshot.getFiles().containsKey(new RemoteFileKey("FTP", "st/a/2.dcm"))),
                any(), any());
    }

    @Test
    void nonAppendingEntrySkipsVanishReaping() {
        // 悬行收容只在 APPENDING 入口（悬行显形态）：OBSERVING 在途源删交注册
        // 完成点扫尾最终汇入 APPENDING——非追加轮零查询零除名。批内带传输失败
        // 走退避提前返回（覆盖点在段 2.5 的入口守卫，无需走完发布链）
        SyncJob job = job("OBSERVING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(
                        stagedAt("st/a/1.dcm", new ProcessingFailure(
                                ProcessingFailure.Kind.TRANSFER_FAILED, "中断"), null)));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(artifactRepository, never()).findPendingDangling(any(), anyString());
        verify(artifactRepository, never()).markFailed(any(), anyList(), any());
    }

    @Test
    void mixedBatchWithTransferFailureKeepsWholeBatchBackoff() {
        // 传输类失败可自愈：不放行半批（等于放弃自愈窗口），走整批退避
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(
                        stagedAt("st/a/1.dcm", null, dicom("1.2.3")),
                        stagedAt("st/a/2.dcm", new ProcessingFailure(
                                ProcessingFailure.Kind.TRANSFER_FAILED, "中断"), null)));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(image360PublishService).recordTransportFailure(any(), any());
        verify(artifactRepository, never()).markFailed(any(), anyList(), any());
        verify(finalFilePublishService, never()).plan(any(), any(), anyList());
    }

    @Test
    void allBadParseBatchStaysWholeBatchPathWithoutPartialPublish() {
        // 全坏批无干净子集（批内 Study 证据集为空）：部分发布资格不成立，
        // 沿用整批计数退避——连续 N 次后的 QUARANTINED 终局语义不变（D05/D06）
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult bad = staged(new ProcessingFailure(
                ProcessingFailure.Kind.PARSE_FAILED, "truncated"), null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(bad));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(image360PublishService).recordParseFailure(eq(bad), any());
        verify(jobRepository).incrementJobCounter(eq(job.getId()), eq("tok"),
                eq(com.ykys.dicomparser.domain.model.JobCounter.PARSE_FAILURE));
        verify(artifactRepository, never()).markFailed(any(), anyList(), any());
        verify(finalFilePublishService, never()).plan(any(), any(), anyList());
    }

    @Test
    void unstableMixedBatchBacksOffWithoutProjectingFailures() {
        // 二扫不稳定（上传进行中）：失败文件还有翻身可能，不做失败行/工件
        // 终局——先退避重下，稳定确认后才投影（段 7.5 位置语义）
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(
                        stagedAt("st/a/1.dcm", null, dicom("1.2.3")),
                        stagedAt("st/a/2.dcm", new ProcessingFailure(
                                ProcessingFailure.Kind.PARSE_FAILED, "truncated"), null)));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(new BatchStabilityPolicy.StabilityDecision(false,
                        Collections.singletonList("st/a/2.dcm size"), NOW, NOW));
        when(sourceStabilityEscalationPolicy.onChanged(anyString(), any()))
                .thenReturn(new SourceStabilityEscalationPolicy.Decision(false,
                        Duration.ofMinutes(5), false, Duration.ofMinutes(5)));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(image360PublishService, never()).recordParseFailure(any(), any());
        verify(artifactRepository, never()).markFailed(any(), anyList(), any());
        verify(finalFilePublishService, never()).plan(any(), any(), any());
    }

    @Test
    void sustainedSourceChurnReachesTerminalQuarantine() {
        // 源端持续变化达终局门（2026-10-19 xxx1 领取窗饿死批）：不再无限
        // READY↔TRANSFERRING 振荡退避——终态 QUARANTINED 转人工裁决
        // （医院恢复稳定后 SQL 复位可重开，同源删 5 连击语义）
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(
                        stagedAt("st/a/1.dcm", null, dicom("1.2.3")),
                        stagedAt("st/a/2.dcm", new ProcessingFailure(
                                ProcessingFailure.Kind.PARSE_FAILED, "truncated"), null)));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(new BatchStabilityPolicy.StabilityDecision(false,
                        Collections.singletonList("st/a/2.dcm size"), NOW, NOW));
        when(sourceStabilityEscalationPolicy.onChanged(anyString(), any()))
                .thenReturn(new SourceStabilityEscalationPolicy.Decision(true,
                        Duration.ofHours(24), true, Duration.ofHours(25)));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        // 终态 QUARANTINED（消息内嵌 CAS、清令牌）；不得再走 READY 释放回灌
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED),
                eq("tok"), contains("转人工裁决"), eq(true));
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.READY), any(), any(),
                anyBoolean());
        verify(finalFilePublishService, never()).plan(any(), any(), anyList());
    }

    @Test
    void mixedBatchWithPathMismatchSkipsArtifactTerminalButPublishes() {
        // 坐标防御：失败文件路径不含检查根前缀（理论不可达）只告警跳过，
        // 不抛异常连累干净子集发布；跳过的行保持 PENDING 由扫尾显形
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(
                        ok,
                        stagedAt("other/9.dcm", new ProcessingFailure(
                                ProcessingFailure.Kind.PARSE_FAILED, "truncated"), null)));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        verify(artifactRepository, never()).markFailed(any(), anyList(), any());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_PARTIAL_PUBLISH), contains("failed=1"));
    }

    @Test
    void appendingDeterministicInvalidQuarantinesWithEvent() {
        // 追加批确定性解析非法（2026-09-10 审核 P1-3f 补边）：原先只
        // log.error 人工关注，无终态出口——现在走 APPENDING→QUARANTINED
        SyncJob job = job("APPENDING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        StagedFileResult bad = staged(new ProcessingFailure(
                ProcessingFailure.Kind.BLANK_SOP_UID, "SOP UID 为空"), null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(bad));
        when(deterministicFailurePolicy.classifyConfirmed(anyList()))
                .thenReturn(com.ykys.dicomparser.domain.model.UnparseableKind.SOP_EMPTY);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq(SyncJobState.QUARANTINED),
                eq("tok"), contains("确定性解析非法"), anyBoolean());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"), anyString(), anyString());
    }

    @Test
    void appendingStudyUidConflictQuarantinesWithEvent() {
        // 追加批外源 UID 文件按路径序排首（整批替换/混装外源形态，2026-09-10
        // 审核归因修正）：首绑即 CONFLICT，确定性冲突重试永无成功且每轮重下
        // 整目录——终局收口，与 TRANSFERRING 入口同款
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(staged(null, dicom("1.9.9"))));
        when(jobRepository.bindStudyUid(job.getId(), "1.9.9"))
                .thenReturn(StudyUidBindResult.CONFLICT);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq(SyncJobState.QUARANTINED),
                eq("tok"), contains("归属冲突"), anyBoolean());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"), anyString(), anyString());
    }

    @Test
    void stagedEntryBindConflictQuarantinesFromStaged() {
        // 2026-09-21 复核加固：STAGED 入口（发布窗内崩溃后同态重领）撞首绑
        // 冲突——终局按实际入口态 CAS。期望态写死 APPENDING 会让 CAS 恒 0 行
        // 命中、ClaimLostException 无界循环（终局永不落库、每轮重下烧 FTP）；
        // 消息/事件用非追加变体（STAGED 非追加轮）
        SyncJob job = job("STAGED", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(staged(null, dicom("1.9.9"))));
        when(jobRepository.bindStudyUid(job.getId(), "1.9.9"))
                .thenReturn(StudyUidBindResult.CONFLICT);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.STAGED), eq(SyncJobState.QUARANTINED),
                eq("tok"), eq("目录归属冲突：文件内Study UID与已绑定不一致"),
                anyBoolean());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.JOB_STATE_CHANGED),
                eq("quarantined: study-uid bind conflict"));
    }

    @Test
    void stagedEntryDeterministicInvalidQuarantinesFromStaged() {
        // 同型（2026-09-21 复核加固）：确定性解析非法终局对 STAGED 入口按
        // 实际态 CAS，消息不带「追加批」前缀
        SyncJob job = job("STAGED", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        StagedFileResult bad = staged(new ProcessingFailure(
                ProcessingFailure.Kind.BLANK_SOP_UID, "SOP UID 为空"), null);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.singletonList(bad));
        when(deterministicFailurePolicy.classifyConfirmed(anyList()))
                .thenReturn(com.ykys.dicomparser.domain.model.UnparseableKind.SOP_EMPTY);

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.BUSINESS_REJECTED, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.STAGED), eq(SyncJobState.QUARANTINED),
                eq("tok"), eq("确定性解析非法：" + com.ykys.dicomparser.domain.model
                        .UnparseableKind.SOP_EMPTY.message()), anyBoolean());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.JOB_STATE_CHANGED),
                eq("quarantined: deterministic-invalid (SOP_EMPTY)"));
    }

    @Test
    void allIgnoredBatchBacksOffInsteadOfHotLooping() {
        // 首扫有文件但全被忽略清单过滤（2026-09-10 审核 P1-3d）：配置问题
        // 大概率持续，补退避防 cron 原频重领重扫
        SyncJob job = job("OBSERVING", 0);
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(sourceQuiescencePolicy.evaluate(anyString(), any(), any(), anyBoolean(),
                any())).thenReturn(released());
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Collections.emptyList());

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(retryBackoffRegistry).recordFailure(anyString(), any(Instant.class));
    }

    // ==================== FTP 故障与 fencing ====================

    @Test
    void confirmedFtpOutageBlocksOnlyFromObserving() {
        SyncJob job = job("OBSERVING", 0);
        job.setFtpFailureCount(5); // 持久计数快照：递增后=6 达确认阈值
        when(batchSnapshotService.scan(job, profile()))
                .thenThrow(new InitialFtpException("connect refused", new RuntimeException("refused")));
        when(ftpFailurePolicy.classify(any())).thenReturn(FtpFailurePolicy.Kind.OUTAGE_SUSPECT);
        when(ftpFailurePolicy.onFailure(eq("FTP"), any(), eq(6), any()))
                .thenReturn(outage(6));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.SOURCE_UNAVAILABLE, result.getType());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.OBSERVING), eq(SyncJobState.FTP_BLOCKED),
                eq("tok"), any(), anyBoolean());
    }

    @Test
    void ftpFailureOutsideObservingRecordsBackoff() {
        // P2-1（2026-09-11 灰度审查）：非 OBSERVING 入口（追加/二扫/接管）无
        // FTP_BLOCKED 终态出口，原裸重试=每调度轮重领热循环——记退避封顶探活；
        // 目录被删 550 与权限拒绝在适配层同消息不可分，精确语义挂账
        SyncJob job = job("APPENDING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenThrow(new InitialFtpException("LIST failed", new RuntimeException("down")));
        when(ftpFailurePolicy.classify(any())).thenReturn(FtpFailurePolicy.Kind.OUTAGE_SUSPECT);
        when(ftpFailurePolicy.onFailure(eq("FTP"), any(), eq(1), any()))
                .thenReturn(new FtpFailurePolicy.Decision(false, 1, Duration.ZERO));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(retryBackoffRegistry).recordFailure(eq("xxx2/1"), eq(NOW));
        verify(jobRepository).releaseLease(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq("tok")); // 原地释放
    }

    @Test
    void observingFtpFailureKeepsPollingRhythmWithoutBackoff() {
        // 观察态豁免新退避（B06/B07 节奏）：FTP_BLOCKED 确认（6 次/2h 缺省）
        // 靠轮询密度累计跨度，终态本身就是该循环的界
        SyncJob job = job("OBSERVING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenThrow(new InitialFtpException("connect refused", new RuntimeException("refused")));
        when(ftpFailurePolicy.classify(any())).thenReturn(FtpFailurePolicy.Kind.OUTAGE_SUSPECT);
        when(ftpFailurePolicy.onFailure(eq("FTP"), any(), eq(1), any()))
                .thenReturn(new FtpFailurePolicy.Decision(false, 1, Duration.ZERO));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType());
        verify(retryBackoffRegistry, never()).recordFailure(anyString(), any(Instant.class));
        verify(jobRepository).releaseLease(eq(job.getId()),
                eq(SyncJobState.OBSERVING), eq("tok"));
    }

    @Test
    void claimLostFencesAllFurtherWrites() {
        SyncJob job = job("OBSERVING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenThrow(new InitialFtpException("down", new RuntimeException("down")));
        when(ftpFailurePolicy.classify(any())).thenReturn(FtpFailurePolicy.Kind.OUTAGE_SUSPECT);
        when(jobRepository.incrementJobCounter(any(), anyString(), any()))
                .thenReturn(false); // 令牌被接管

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.CLAIM_LOST, result.getType());
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                any(SyncJobState.class), any(), any(), anyBoolean());
        verify(jobRepository, never()).releaseLease(any(), any(SyncJobState.class), any());
    }

    @Test
    void unclassifiedExceptionRecordsBackoffAndRethrows() {
        // 兜底通道（D15-0002 逃逸路径同款）：未分类异常必须记退避——否则
        // 租约到期即重领，确定性意外热循环刷屏；语义不变仍是上抛人工介入
        SyncJob job = job("OBSERVING", 0);
        when(batchSnapshotService.scan(job, profile()))
                .thenThrow(new IllegalStateException("boom"));

        assertThrows(IllegalStateException.class,
                () -> service.process(job, profile()));

        verify(retryBackoffRegistry).recordFailure(anyString(), any(Instant.class));
        verify(jobRepository).updateMessageIfChanged(eq(job.getId()),
                any(SyncJobState.class), any(), eq("处理异常"));
    }

    @Test
    void multiSourceSelectsItsFtpAndResolvesIdentityBeforePublishing() {
        SyncJob job = job("TRANSFERRING", 0); job.setSourceId("archive");
        HospitalProfile multi = profile().toBuilder().additionalSources(Collections.singletonList(
                HospitalProfile.DiscoverySettings.builder().sourceId("archive").ftpCode("ARCHIVE").build())).build();
        HospitalProfile selected = multi.forSource("archive");
        BatchSnapshot before = snapshot("st/a/1.dcm");
        when(batchSnapshotService.scan(job, selected)).thenReturn(before);
        StagedFileResult good = staged(null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), eq(selected), any()))
                .thenReturn(Collections.singletonList(good));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean())).thenReturn(stable());
        MultiSourceIdentityService identities = mock(MultiSourceIdentityService.class);
        when(identities.lineageActive(any())).thenReturn(true);
        when(identities.prepare(eq(job), eq(selected), anyList())).thenReturn(Collections.singletonList(good));
        service.configureMultiSource(identities, new com.ykys.dicomparser.application.support.StudyPublicationGuard());
        FilePublicationPlan plan = singleFilePlan(good);
        when(finalFilePublishService.plan(any(), eq(selected), anyList())).thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(new FilePublicationResult(Collections.emptyList()));
        assertEquals(DownloadJobResult.Type.COMPLETED, service.process(job, multi).getType());
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(identities, finalFilePublishService, image360PublishService);
        order.verify(identities).prepare(eq(job), eq(selected), anyList());
        order.verify(finalFilePublishService).plan(any(), eq(selected), anyList());
        order.verify(image360PublishService).preflightStableBatch(eq(job), eq(selected), eq(before), eq(plan));
        verify(jobRepository, never()).bindStudyUid(any(), any());
        verify(image360Repository, never()).findTransportedRecordsUnder(any(), any());
    }

    // ==================== 夹具 ====================

    /** 存量接管证据行（全列口径——二期台账重建需要 Series UID/modality） */
    private Image360Record evidenceRow(String path, Integer parseStatus) {
        return evidenceRow(path, parseStatus, "1.9.1");
    }

    private Image360Record evidenceRow(String path, Integer parseStatus, String seriesUid) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        return Image360Record.builder()
                .domainId("dom").seriesInstanceUid(seriesUid)
                .sopInstanceUid("sop-" + path.hashCode()).storageId(141)
                .documentPath("xxx2/image/st/a")
                .documentName(name)
                .transportStatus(1).parseStatus(parseStatus)
                .fileType(name.substring(name.lastIndexOf('.') + 1))
                .sourceDocumentPath(path).ftpCode("FTP").modality("CT")
                .build();
    }

    /** 本地解析成品：Study/Series 头齐备（存量接管重建的解析桩） */
    private DicomProcessingOutput parseOutput(String studyUid, String seriesUid) {
        ParsedDicomMetadata metadata = new ParsedDicomMetadata(studyUid, seriesUid, "sop-1",
                "1.2.840.10008.5.1.4.1.1.7", 1, null, null, null, null, null, null, null,
                null, null, "CT", 1, 1, 1, 1, null, null);
        ParsedSeriesMetadata seriesTags = new ParsedSeriesMetadata(seriesUid, null, "CT",
                "3", null, "091500", null, null, null, null, null, null, null, null, null);
        ParsedStudyMetadata studyTags = new ParsedStudyMetadata("P-1", "张三",
                new java.util.Date(0), "M", "040Y", new java.util.Date(0), "080000",
                "ACC-1", null, null, null);
        return new DicomProcessingOutput(true, null, metadata, null, true, null,
                studyTags, seriesTags);
    }

    private SyncJob job(String state, int emptyObservations) {
        SyncJob job = new SyncJob();
        job.setId(1L);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot("st/a");
        job.setState(state);
        job.setClaimToken("tok");
        job.setClaimExpiresAt(LocalDateTime.now().plusMinutes(30));
        job.setEmptyObservationCount(emptyObservations);
        return job;
    }

    private HospitalProfile profile() {
        return HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .finalRoot(tempDir.resolve("final").toString())
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .build();
    }

    private BatchSnapshot emptySnapshot() {
        return new BatchSnapshot(new StudyJobKey("xxx2", "st/a", 1L), "st/a",
                new TreeMap<>(java.util.Comparator.comparing(RemoteFileKey::toString)), NOW);
    }

    private BatchSnapshot snapshot(String... relativePaths) {
        SortedMap<RemoteFileKey, RemoteFileSnapshot> files =
                new TreeMap<>(java.util.Comparator.comparing(RemoteFileKey::toString));
        for (String relative : relativePaths) {
            files.put(new RemoteFileKey("FTP", relative), new RemoteFileSnapshot(
                    new RemoteFileKey("FTP", relative), new TreeSet<>(), "/st/a",
                    100L, null, null, false));
        }
        return new BatchSnapshot(new StudyJobKey("xxx2", "st/a", 1L), "st/a", files, NOW);
    }

    private StagedFileResult staged(ProcessingFailure failure, ParsedDicomMetadata dicom) {
        return stagedAt("st/a/1.dcm", failure, dicom);
    }

    /** 多文件批夹具：显式端点根相对路径（markFailed 剥前缀的坐标断言依赖） */
    private StagedFileResult stagedAt(String relative, ProcessingFailure failure,
                                      ParsedDicomMetadata dicom) {
        RemoteFileSnapshot source = new RemoteFileSnapshot(
                new RemoteFileKey("FTP", relative), new TreeSet<>(), "/st/a",
                100L, null, null, false);
        return new StagedFileResult(source,
                com.ykys.dicomparser.domain.model.FileCategory.STANDARD_DICOM,
                failure == null, failure == null, null, null, 0L, null, dicom, null,
                failure, null);
    }

    /** 纯附件批夹具（段 6.5 判据用）：IMAGE_ATTACHMENT 分类 + jpg 路径 */
    private StagedFileResult stagedAttachment(ProcessingFailure failure) {
        RemoteFileSnapshot source = new RemoteFileSnapshot(
                new RemoteFileKey("FTP", "st/a/1.jpg"), new TreeSet<>(), "/st/a",
                100L, null, null, false);
        return new StagedFileResult(source,
                com.ykys.dicomparser.domain.model.FileCategory.IMAGE_ATTACHMENT,
                failure == null, failure == null, null, null, 0L, null, null, null,
                failure, null);
    }

    /** 停放视图夹具（2026-09-30 全文件口径批）：归属冲突已清、成品与最终路径齐备 */
    private StagedFileResult heldAttachment() {
        RemoteFileSnapshot source = new RemoteFileSnapshot(
                new RemoteFileKey("FTP", "st/a/1.jpg"), new TreeSet<>(), "/st/a",
                100L, null, null, false);
        return new StagedFileResult(source,
                com.ykys.dicomparser.domain.model.FileCategory.IMAGE_ATTACHMENT,
                true, true, tempDir.resolve("staging/1.jpg.ready"),
                java.nio.file.Paths.get("/final/st/a/1.jpg"),
                100L, "sha", null, null, null, null);
    }

    private StagedFileResult stagedDicomConflict(String relative) {
        RemoteFileSnapshot source = new RemoteFileSnapshot(
                new RemoteFileKey("FTP", relative), new TreeSet<>(), "/st/a",
                100L, null, null, false);
        return new StagedFileResult(source,
                com.ykys.dicomparser.domain.model.FileCategory.STANDARD_DICOM,
                true, true, tempDir.resolve("staging/conflict.ready"), null, 100L, "sha",
                dicom("9.9.9"), null,
                new ProcessingFailure(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT,
                        "Study UID 与台账不符"),
                null);
    }

    /** DICOM 停放行夹具（2026-10-14 停放批）：归属冲突已清、成品与镜像最终路径齐备 */
    private StagedFileResult heldDicom(String relative) {
        RemoteFileSnapshot source = new RemoteFileSnapshot(
                new RemoteFileKey("FTP", relative), new TreeSet<>(), "/st/a",
                100L, null, null, false);
        return new StagedFileResult(source,
                com.ykys.dicomparser.domain.model.FileCategory.STANDARD_DICOM,
                true, true, tempDir.resolve("staging/conflict.ready"),
                java.nio.file.Paths.get("/final/st/a/" +
                        relative.substring(relative.lastIndexOf('/') + 1)),
                100L, "sha", null, null, null, null);
    }

    /** 单文件干净子集的发布计划（FilePublicationPlan 为 final 值对象用真实实例） */
    private FilePublicationPlan singleFilePlan(StagedFileResult ok) {
        java.nio.file.Path finalPath = java.nio.file.Paths.get("/final/st/a/1.dcm");
        return new FilePublicationPlan(new StudyJobKey("xxx2", "st/a", 1L),
                Collections.singletonList(ok), Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.FinalFileDecision(
                                com.ykys.dicomparser.domain.model.FinalFileDecision.Type.CREATE_NEW,
                                finalPath, "sha", null)));
    }

    private ParsedDicomMetadata dicom(String studyUid) {
        return new ParsedDicomMetadata(studyUid, "1.9.1", "1.2.840.1",
                "1.2.840.10008.5.1.4.1.1.7", 1, null, null, null, null, null, null, null,
                null, null, "OT", 1, 1, 1, 1, null, null);
    }

    private EmptySourceReadinessPolicy.Decision decision(boolean confirmed,
                                                         boolean enoughCount, int count) {
        return decision(confirmed, enoughCount, true, count);
    }

    private EmptySourceReadinessPolicy.Decision decision(boolean confirmed,
                                                         boolean enoughCount,
                                                         boolean pastWaitWindow, int count) {
        return new EmptySourceReadinessPolicy.Decision(confirmed, enoughCount,
                pastWaitWindow, count, Duration.ZERO);
    }

    private EmptySourceReadinessPolicy.Decision confirmedEmpty(int count) {
        return decision(true, true, count);
    }

    private SourceQuiescencePolicy.QuiescenceDecision released() {
        return quiescence(true, "放行");
    }

    private SourceQuiescencePolicy.QuiescenceDecision hold(String reason) {
        return quiescence(false, reason);
    }

    private SourceQuiescencePolicy.QuiescenceDecision holdUntil(String reason, Instant eligibleAt) {
        return new SourceQuiescencePolicy.QuiescenceDecision(false, reason, eligibleAt);
    }

    private SourceQuiescencePolicy.QuiescenceDecision quiescence(boolean released, String reason) {
        return new SourceQuiescencePolicy.QuiescenceDecision(released, reason, null);
    }

    private BatchStabilityPolicy.StabilityDecision stable() {
        return new BatchStabilityPolicy.StabilityDecision(true, Collections.emptyList(),
                NOW, NOW);
    }

    private FtpFailurePolicy.Decision outage(int count) {
        return new FtpFailurePolicy.Decision(true, count, Duration.ofHours(2));
    }

    // ==================== 2026-10-16 审核批（外审 R4/R5/R6 停放闭环）====================

    @Test
    void partialHoldKeepsRemainingFilesClaimableInPlace() {
        // 部分停放（改写只收子集）：已停放子集落款＋认领在案，余文件字节未落
        // 镜像——作业不得转 REGISTERED（下载领取集不含该态、注册链也不领取
        // 它，余文件将悬死无任何调度入口）：原地保持可领取释放租约、计一次
        // 退避防热循环，余文件下轮由下载调度重走（已停放子集按落款跳过）；
        // 不投影 FAILED、不走 image360 空子集交接收满
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/9.dcm", "st/a/10.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        when(fileProcessingService.processAll(eq(job), any(), eq(before), any(), any()))
                .thenReturn(Arrays.asList(stagedDicomConflict("st/a/9.dcm"), stagedDicomConflict("st/a/10.dcm")));
        when(deterministicFailurePolicy.classifyConfirmed(anyList())).thenReturn(null);
        when(artifactRepository.findByJobIds(anyList()))
                .thenReturn(new java.util.HashMap<Long, java.util.List<SyncArtifact>>());
        StagedFileResult held = heldDicom("st/a/9.dcm");
        when(fileProcessingService.rewriteAttributionConflictsToHold(eq(job), any(),
                anyList(), any())).thenReturn(
                new FileProcessingService.AttributionHoldRewrite(
                        Collections.singletonList(stagedDicomConflict("st/a/10.dcm")), Collections.singletonList(held)));
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(held);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.emptyList()));

        DownloadJobResult result = service.process(job, profile());

        org.junit.jupiter.api.Assertions.assertNotEquals(DownloadJobResult.Type.COMPLETED,
                result.getType(), "未发布的余文件必须保住作业可处置性");
        // 余文件下一轮仍可被下载调度取得：APPENDING 原地释放租约，绝不进 REGISTERED
        verify(jobRepository).releaseLease(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq("tok"));
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.REGISTERED),
                any(), any(), anyBoolean());
        // 归属冲突≠无可注册影像（DICOM 在场、字节完整）：不走空源确认窗
        verify(emptySourceReadinessPolicy, never()).onSuccessfulEmptySnapshot(any(),
                anyInt(), any());
        // 停放不写注册面：无 image360 预检/发布事务、不落确定性终局
        verify(image360PublishService, never()).preflightStableBatch(any(), any(), any(), any());
        verify(image360PublishService, never()).publishStableBatch(any(), any(), any(),
                any(), any());
        verify(jobRepository, never()).compareAndSetState(eq(job.getId()),
                any(SyncJobState.class), eq(SyncJobState.QUARANTINED),
                any(), any(), anyBoolean());
        // 失败计数清零（令牌围栏内、释放租约前）
        verify(jobRepository).clearJobCounter(eq(job.getId()), eq("tok"),
                eq(JobCounter.PARSE_FAILURE));
        // 停放落款次序不变量：先认领（携带成品证据＝staged 字节数/摘要）
        // 后落款——崩溃只产生多保护不产生漏保护
        org.mockito.InOrder inOrder = Mockito.inOrder(artifactRepository);
        inOrder.verify(artifactRepository).upsertParkedClaims(org.mockito.ArgumentMatchers.argThat(
                claims -> claims != null && claims.size() == 1
                        && Long.valueOf(100L).equals(claims.get(0).getProductSize())
                        && "sha".equals(claims.get(0).getProductSha256())));
        inOrder.verify(artifactRepository).backfillParkedPaths(eq(job.getId()),
                eq(java.util.Collections.singletonMap("9.dcm",
                        java.nio.file.Paths.get("/final/st/a/9.dcm").toString())));
        // 暂存区不清理（与未保存文件重试方案一致，TTL 兜底）；计一次退避
        verify(stagingFileRepository, never()).cleanupOwnedArea(any());
        verify(retryBackoffRegistry).recordFailure(anyString(), any(Instant.class));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(SyncEventTypes.DOWNLOAD_PARTIAL_PUBLISH), contains("attribution-held"));
    }

    @Test
    void missingParkedFileMustReturnToDownload() {
        // 外审 R5：停放落款行（PENDING + final_path，字节已落镜像、注册暂缓）
        // 追加轮回查发现镜像文件缺失——落款失真不得再伪装「已落盘」跳过：
        // 摘除落款、文件重回下载视图本轮重下补齐（下载零容忍）；无落款
        // PENDING 行不受牵连（新文件/未处理行照常处理）
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact parkedArtifact = new SyncArtifact();
        parkedArtifact.setJobId(job.getId());
        parkedArtifact.setRemotePath("2.dcm"); // 检查根相对
        parkedArtifact.setState("PENDING");
        parkedArtifact.setFinalPath(java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"),
                "missing-parked-" + java.util.UUID.randomUUID()).toString());
        assertTrue(java.nio.file.Files.notExists(java.nio.file.Paths.get(parkedArtifact.getFinalPath())),
                "夹具前提：落款指向的镜像文件不存在");
        SyncArtifact pendingArtifact = new SyncArtifact();
        pendingArtifact.setJobId(job.getId());
        pendingArtifact.setRemotePath("1.dcm");
        pendingArtifact.setState("PENDING");
        java.util.Map<Long, java.util.List<SyncArtifact>> artifacts = new java.util.HashMap<>();
        artifacts.put(job.getId(), Arrays.asList(pendingArtifact, parkedArtifact));
        when(artifactRepository.findByJobIds(anyList())).thenReturn(artifacts);
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // processAll 收到过滤视图：落款失真的 2.dcm 摘牌重回视图（2 个文件
        // 都在），无落款 PENDING 的 1.dcm 照常保留
        verify(fileProcessingService).processAll(eq(job), any(), argThat(view ->
                        view != null && view.getFiles().size() == 2
                                && view.getFiles().containsKey(new RemoteFileKey("FTP", "st/a/1.dcm"))),
                any(), any());
        // 摘牌走 clearParkedMarker（不走源删复位通道——state 是 PENDING）
        verify(artifactRepository).clearParkedMarker(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")));
        verify(artifactRepository, never()).resetSourceVanished(any(), anyList());
        // 稳定性比对仍用原始快照（剔除停放行会伪装"文件消失"的不稳定）
        verify(batchStabilityPolicy).compare(eq(before), eq(before), anyBoolean());
    }

    @Test
    void parkedMirrorIntactJudgesByProductEvidenceNotSourceSize() throws Exception {
        // 成品证据口径：归一化成品（800 字节）与 FTP 源快照（100 字节）常态
        // 不等长——认领行成品证据在场时按「成品对成品」校验，完好落款不得
        // 摘牌重下；源侧字节数不再参与比对（先前口径＝完好落款每轮被摘、
        // 重下空烧＋防删认领一并误撤销）
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact parkedArtifact = new SyncArtifact();
        parkedArtifact.setJobId(job.getId());
        parkedArtifact.setRemotePath("2.dcm");
        parkedArtifact.setState("PENDING");
        Path parkedMirror = java.nio.file.Files.createTempFile("parked-norm-", ".dcm");
        java.nio.file.Files.write(parkedMirror, new byte[800]); // 成品 800 ≠ 源快照 100
        parkedMirror.toFile().deleteOnExit();
        parkedArtifact.setFinalPath(parkedMirror.toAbsolutePath().toString());
        SyncArtifact pendingArtifact = new SyncArtifact();
        pendingArtifact.setJobId(job.getId());
        pendingArtifact.setRemotePath("1.dcm");
        pendingArtifact.setState("PENDING");
        java.util.Map<Long, java.util.List<SyncArtifact>> artifacts = new java.util.HashMap<>();
        artifacts.put(job.getId(), Arrays.asList(pendingArtifact, parkedArtifact));
        when(artifactRepository.findByJobIds(anyList())).thenReturn(artifacts);
        when(artifactRepository.findParkedClaimsByJob(job.getId())).thenReturn(
                java.util.Collections.singletonMap(parkedArtifact.getFinalPath(),
                        new com.ykys.dicomparser.domain.model.ParkedPathClaim(
                                job.getId(), "2.dcm", parkedArtifact.getFinalPath(),
                                null, 800L, "sha")));
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 完好成品（与认领证据一致）不因源/成品不等长被摘牌
        verify(artifactRepository, never()).clearParkedMarker(any(), anyList());
        verify(artifactRepository, never()).clearParkedClaims(any(), anyList());
        verify(artifactRepository, never()).recordParkedClaimEvidence(any(), any(),
                any(), org.mockito.ArgumentMatchers.anyLong());
        // processAll 收到过滤视图：完好落款的 2.dcm 剔除，1.dcm 照常处理
        verify(fileProcessingService).processAll(eq(job), any(), argThat(view ->
                        view != null && view.getFiles().size() == 1
                                && view.getFiles().containsKey(new RemoteFileKey("FTP", "st/a/1.dcm"))),
                any(), any());
    }

    @Test
    void legacyClaimWithoutEvidenceRecordsBaselineFromDisk() throws Exception {
        // 存量回填行（迁移入册的认领 product_size=NULL）：回查时受控补证——
        // 在盘字节数记基线（发布链落盘时已校验内容），完好落款不摘不重下；
        // 补证后后续轮按证据校验
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact parkedArtifact = new SyncArtifact();
        parkedArtifact.setJobId(job.getId());
        parkedArtifact.setRemotePath("2.dcm");
        parkedArtifact.setState("PENDING");
        Path parkedMirror = java.nio.file.Files.createTempFile("parked-legacy-", ".dcm");
        java.nio.file.Files.write(parkedMirror, new byte[800]); // 成品 800 ≠ 源快照 100
        parkedMirror.toFile().deleteOnExit();
        parkedArtifact.setFinalPath(parkedMirror.toAbsolutePath().toString());
        SyncArtifact pendingArtifact = new SyncArtifact();
        pendingArtifact.setJobId(job.getId());
        pendingArtifact.setRemotePath("1.dcm");
        pendingArtifact.setState("PENDING");
        java.util.Map<Long, java.util.List<SyncArtifact>> artifacts = new java.util.HashMap<>();
        artifacts.put(job.getId(), Arrays.asList(pendingArtifact, parkedArtifact));
        when(artifactRepository.findByJobIds(anyList())).thenReturn(artifacts);
        when(artifactRepository.findParkedClaimsByJob(job.getId())).thenReturn(
                java.util.Collections.singletonMap(parkedArtifact.getFinalPath(),
                        new com.ykys.dicomparser.domain.model.ParkedPathClaim(
                                job.getId(), "2.dcm", parkedArtifact.getFinalPath(),
                                null, null, null)));
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 受控补证：在盘字节数（800）记为基线证据；落款不摘（完好判）
        verify(artifactRepository).recordParkedClaimEvidence(eq(job.getId()),
                eq("2.dcm"), eq(parkedArtifact.getFinalPath()), eq(800L));
        verify(artifactRepository, never()).clearParkedMarker(any(), anyList());
    }

    @Test
    void parkedMirrorSizeMismatchWithEvidenceClearsMarkerAndClaim() throws Exception {
        // 真失真：镜像在盘但字节数与认领成品证据不符（截断等）——摘牌重回
        // 下载补齐（下载零容忍），认领同步撤销（残骸吸收恢复无主判定）
        SyncJob job = job("APPENDING", 0);
        job.setStudyInstanceUid("1.2.3");
        BatchSnapshot before = snapshot("st/a/1.dcm", "st/a/2.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact parkedArtifact = new SyncArtifact();
        parkedArtifact.setJobId(job.getId());
        parkedArtifact.setRemotePath("2.dcm");
        parkedArtifact.setState("PENDING");
        Path parkedMirror = java.nio.file.Files.createTempFile("parked-trunc-", ".dcm");
        java.nio.file.Files.write(parkedMirror, new byte[700]); // 证据 800、在盘 700＝截断
        parkedMirror.toFile().deleteOnExit();
        parkedArtifact.setFinalPath(parkedMirror.toAbsolutePath().toString());
        SyncArtifact pendingArtifact = new SyncArtifact();
        pendingArtifact.setJobId(job.getId());
        pendingArtifact.setRemotePath("1.dcm");
        pendingArtifact.setState("PENDING");
        java.util.Map<Long, java.util.List<SyncArtifact>> artifacts = new java.util.HashMap<>();
        artifacts.put(job.getId(), Arrays.asList(pendingArtifact, parkedArtifact));
        when(artifactRepository.findByJobIds(anyList())).thenReturn(artifacts);
        when(artifactRepository.findParkedClaimsByJob(job.getId())).thenReturn(
                java.util.Collections.singletonMap(parkedArtifact.getFinalPath(),
                        new com.ykys.dicomparser.domain.model.ParkedPathClaim(
                                job.getId(), "2.dcm", parkedArtifact.getFinalPath(),
                                null, 800L, "sha")));
        StagedFileResult ok = stagedAt("st/a/1.dcm", null, dicom("1.2.3"));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.singletonList(ok));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.BOUND);
        when(batchStabilityPolicy.compare(eq(before), eq(before), anyBoolean()))
                .thenReturn(stable());
        FilePublicationPlan plan = singleFilePlan(ok);
        when(finalFilePublishService.plan(any(StudyJobKey.class), any(), anyList()))
                .thenReturn(plan);
        when(finalFilePublishService.publish(plan)).thenReturn(
                new FilePublicationResult(Collections.singletonList(
                        new com.ykys.dicomparser.domain.model.PublishedFile(
                                java.nio.file.Paths.get("/final/st/a/1.dcm"), "sha", true))));

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType());
        // 摘牌＋认领撤销：文件重回下载视图本轮重下补齐
        verify(artifactRepository).clearParkedMarker(eq(job.getId()),
                eq(Collections.singletonList("2.dcm")));
        verify(artifactRepository).clearParkedClaims(eq(job.getId()),
                eq(Collections.singletonList(parkedArtifact.getFinalPath())));
        verify(fileProcessingService).processAll(eq(job), any(), argThat(view ->
                        view != null && view.getFiles().size() == 2),
                any(), any());
    }

    @Test
    void crashAfterParkingMustCompleteWithoutRedownloadLoop() throws Exception {
        // 外审 R6：崩溃/令牌失守落在停放落款之后、交接 CAS 之前——重试轮
        // 工作视图被落款全剔＝空批，旧口径按「全部文件被忽略清单过滤」
        // RETRYABLE 回环、交接 CAS 永不再试；全部文件已停放且镜像在盘完好
        // （长度与快照一致）时按停放交接同款语义直接收尾，不得无限重下
        SyncJob job = job("TRANSFERRING", 0);
        BatchSnapshot before = snapshot("st/a/9.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact parked = new SyncArtifact();
        parked.setJobId(job.getId());
        parked.setRemotePath("9.dcm");
        parked.setState("PENDING");
        Path parkedFile = java.nio.file.Files.createTempFile("crash-parked-", ".dcm");
        java.nio.file.Files.write(parkedFile, new byte[100]); // 与快照长度一致（快照夹具=100）
        parkedFile.toFile().deleteOnExit();
        parked.setFinalPath(parkedFile.toAbsolutePath().toString());
        when(artifactRepository.findByJobIds(anyList()))
                .thenReturn(Collections.singletonMap(job.getId(), Collections.singletonList(parked)));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.emptyList());

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType(),
                "崩溃前全部文件已停放且在盘完好，重试必须收尾而不是无限回环");
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.REGISTERED),
                eq("tok"), contains(LedgerDownloadService.PARKED_RECOVERY_MESSAGE), eq(true));
        verify(stagingFileRepository).cleanupOwnedArea(any());
    }

    @Test
    void mixedParkedAndTerminalFailedFilesMustRecoverHandover() throws Exception {
        // 复审 F6：已停放落款且镜像在盘完好 与 终局 FAILED 并存（崩溃/令牌
        // 失守落在停放落款之后、交接 CAS 之前）——旧口径 allPresentFilesParkedIntact
        // 因 FAILED 行非停放判 false，落「忽略清单过滤」退避回环、交接 CAS 永不
        // 再试。混合收尾：REGISTERED 停放交接，终局失败行保持 FAILED 在失败
        // 明细可见（不为收口冒充成功），与「部分成功＋明确失败」语义一致。
        SyncJob job = job("TRANSFERRING", 0);
        BatchSnapshot before = snapshot("st/a/9.dcm", "st/a/10.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact parked = new SyncArtifact();
        parked.setJobId(job.getId());
        parked.setRemotePath("9.dcm");
        parked.setState("PENDING");
        Path parkedFile = java.nio.file.Files.createTempFile("mixed-parked-", ".dcm");
        java.nio.file.Files.write(parkedFile, new byte[100]);
        parkedFile.toFile().deleteOnExit();
        parked.setFinalPath(parkedFile.toAbsolutePath().toString());
        SyncArtifact failed = new SyncArtifact();
        failed.setJobId(job.getId());
        failed.setRemotePath("10.dcm");
        failed.setState("FAILED");
        failed.setErrorClass("DETERMINISTIC_INVALID");
        when(artifactRepository.findByJobIds(anyList()))
                .thenReturn(Collections.singletonMap(job.getId(),
                        Arrays.asList(parked, failed)));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.emptyList());

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType(),
                "停放＋终局失败混合批必须收口而不是永久退避回环");
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.REGISTERED),
                eq("tok"), contains(LedgerDownloadService.PARKED_MIXED_RECOVERY_MESSAGE),
                eq(true));
        verify(eventRepository).record(eq(job.getId()), eq(job.getHospitalCode()),
                any(), argThat(payload -> payload != null && payload.contains(
                        "parked-mixed-recovery: crash-after-park handover (parked=1, failed=1)")));
        verify(stagingFileRepository).cleanupOwnedArea(any());
        // 终局失败行在场且非源删名：不复位（复位是源删名回归专属通道）
        verify(artifactRepository, never()).resetSourceVanished(any(), anyList());
    }

    @Test
    void mixedBatchWithUnprocessedPendingMustNotRecoverHandover() throws Exception {
        // 复审 F6 验收：仍有待处理 PENDING（无落款）文件在场＝还有活干，
        // 混合收尾判据必须不成立——不得误收口吞掉待下文件，保持退避口径
        SyncJob job = job("TRANSFERRING", 0);
        BatchSnapshot before = snapshot("st/a/9.dcm", "st/a/10.dcm", "st/a/11.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact parked = new SyncArtifact();
        parked.setJobId(job.getId());
        parked.setRemotePath("9.dcm");
        parked.setState("PENDING");
        Path parkedFile = java.nio.file.Files.createTempFile("mixed-pending-", ".dcm");
        java.nio.file.Files.write(parkedFile, new byte[100]);
        parkedFile.toFile().deleteOnExit();
        parked.setFinalPath(parkedFile.toAbsolutePath().toString());
        SyncArtifact failed = new SyncArtifact();
        failed.setJobId(job.getId());
        failed.setRemotePath("10.dcm");
        failed.setState("FAILED");
        failed.setErrorClass("DETERMINISTIC_INVALID");
        SyncArtifact unprocessed = new SyncArtifact();
        unprocessed.setJobId(job.getId());
        unprocessed.setRemotePath("11.dcm");
        unprocessed.setState("PENDING");
        when(artifactRepository.findByJobIds(anyList()))
                .thenReturn(Collections.singletonMap(job.getId(),
                        Arrays.asList(parked, failed, unprocessed)));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.emptyList());

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType(),
                "在场待处理 PENDING 未清＝不得收口，保持退避等下轮处理");
        verify(jobRepository, never()).compareAndSetState(any(), any(),
                eq(SyncJobState.REGISTERED), any(), any(), anyBoolean());
    }

    @Test
    void parkedWithVanishedSiblingMustRecoverAndTerminalMarkVanished() throws Exception {
        // 复审 F6 验收（停放＋源删形态）：在场文件全部停放完好、兄弟文件
        // 源端已删（PENDING 无落款、不在快照）——既有停放收尾口径收口，
        // 源删行按停放口径终局 FAILED/SOURCE_VANISHED（回来时复位重走下载）
        SyncJob job = job("TRANSFERRING", 0);
        BatchSnapshot before = snapshot("st/a/9.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact parked = new SyncArtifact();
        parked.setJobId(job.getId());
        parked.setRemotePath("9.dcm");
        parked.setState("PENDING");
        Path parkedFile = java.nio.file.Files.createTempFile("vanished-sib-", ".dcm");
        java.nio.file.Files.write(parkedFile, new byte[100]);
        parkedFile.toFile().deleteOnExit();
        parked.setFinalPath(parkedFile.toAbsolutePath().toString());
        SyncArtifact vanished = new SyncArtifact();
        vanished.setJobId(job.getId());
        vanished.setRemotePath("10.dcm");
        vanished.setState("PENDING");
        when(artifactRepository.findByJobIds(anyList()))
                .thenReturn(Collections.singletonMap(job.getId(),
                        Arrays.asList(parked, vanished)));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.emptyList());

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.COMPLETED, result.getType(),
                "在场文件全部停放完好＋兄弟源删，必须收口而不是退避回环");
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.REGISTERED),
                eq("tok"), contains(LedgerDownloadService.PARKED_RECOVERY_MESSAGE), eq(true));
        verify(artifactRepository).markFailed(eq(job.getId()),
                eq(Collections.singletonList("10.dcm")), eq("SOURCE_VANISHED"));
    }

    @Test
    void vanishedReappearedSiblingMustNotBeCoveredByMixedHandover() throws Exception {
        // 复审 F6 判据边：源删名回归行（FAILED/SOURCE_VANISHED 且快照在场）
        // 不算覆盖——skipFailedArtifacts 已复位其 PENDING 重走下载，混合收口
        // 即漏下载（下载零容忍破口）。复位后文件仍在处理视图＝还有活干，
        // 保持退避口径。
        SyncJob job = job("TRANSFERRING", 0);
        BatchSnapshot before = snapshot("st/a/9.dcm", "st/a/10.dcm");
        when(batchSnapshotService.scan(job, profile())).thenReturn(before);
        SyncArtifact parked = new SyncArtifact();
        parked.setJobId(job.getId());
        parked.setRemotePath("9.dcm");
        parked.setState("PENDING");
        Path parkedFile = java.nio.file.Files.createTempFile("reappear-", ".dcm");
        java.nio.file.Files.write(parkedFile, new byte[100]);
        parkedFile.toFile().deleteOnExit();
        parked.setFinalPath(parkedFile.toAbsolutePath().toString());
        SyncArtifact reappeared = new SyncArtifact();
        reappeared.setJobId(job.getId());
        reappeared.setRemotePath("10.dcm");
        reappeared.setState("FAILED");
        reappeared.setErrorClass("SOURCE_VANISHED");
        when(artifactRepository.findByJobIds(anyList()))
                .thenReturn(Collections.singletonMap(job.getId(),
                        Arrays.asList(parked, reappeared)));
        when(fileProcessingService.processAll(eq(job), any(), any(), any(), any()))
                .thenReturn(Collections.emptyList());

        DownloadJobResult result = service.process(job, profile());

        assertEquals(DownloadJobResult.Type.RETRYABLE, result.getType(),
                "源删名回归行复位重走在途＝不得收口吞下载");
        // 复位先于收尾判定发生（skipFailedArtifacts 轮内通道）
        verify(artifactRepository).resetSourceVanished(eq(job.getId()),
                eq(Collections.singletonList("10.dcm")));
        verify(jobRepository, never()).compareAndSetState(any(), any(),
                eq(SyncJobState.REGISTERED), any(), any(), anyBoolean());
    }
}
