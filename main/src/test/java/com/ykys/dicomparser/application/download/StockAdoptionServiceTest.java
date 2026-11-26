package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.registration.RegisteredFileLocator;
import com.ykys.dicomparser.application.support.LedgerStatusWriter;
import com.ykys.dicomparser.application.support.PendingArtifactSweeper;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.DicomProcessingOutput;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.ParsedStudyMetadata;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.StudyUidBindResult;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.port.DicomProcessor;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 存量接管单元细节（设计 v3.22/v3.26）：STAGED 入口形态、ALREADY_PRESENT 首绑、
 * 逐 Series 本地解析的重试与上限、解析失败 Series 不落行、行集分组与空
 * 检查级头降级、行 UID 权威（形态失配照常接管，v3.26）。
 * 编排层三分岔（整检查/无 DICOM/混装）由 LedgerDownloadServiceTest 覆盖。
 */
class StockAdoptionServiceTest {

    private static final Instant NOW = Instant.parse("2026-09-20T14:00:00Z");

    @TempDir
    Path tempDir;

    private Image360Repository image360Repository;
    private RegisteredFileLocator fileLocator;
    private DicomProcessor dicomProcessor;
    private SyncJobRepository jobRepository;
    private SyncSeriesRepository seriesRepository;
    private SyncEventRepository eventRepository;
    private StockAdoptionService service;

    @BeforeEach
    void setUp() {
        image360Repository = mock(Image360Repository.class);
        fileLocator = mock(RegisteredFileLocator.class);
        dicomProcessor = mock(DicomProcessor.class);
        jobRepository = mock(SyncJobRepository.class);
        seriesRepository = mock(SyncSeriesRepository.class);
        eventRepository = mock(SyncEventRepository.class);
        service = new StockAdoptionService(image360Repository,
                new com.ykys.dicomparser.domain.policy.FileTypePolicy(),
                fileLocator, dicomProcessor, jobRepository, seriesRepository,
                new LedgerStatusWriter(jobRepository), eventRepository,
                new PendingArtifactSweeper(
                        mock(SyncArtifactRepository.class), jobRepository, eventRepository));
        when(image360Repository.findTransportedRecordsUnder(anyString(), anyString()))
                .thenReturn(Collections.emptyList());
        when(jobRepository.bindStudyUid(any(), anyString()))
                .thenReturn(StudyUidBindResult.BOUND);
        when(jobRepository.updateStudyMetadata(any(), any(), any())).thenReturn(true);
        when(jobRepository.clearJobCounter(any(), anyString(), any())).thenReturn(true);
        when(jobRepository.compareAndSetState(any(), any(SyncJobState.class),
                any(SyncJobState.class), anyString(), any(), anyBoolean()))
                .thenReturn(StateTransitionResult.SUCCEEDED);
    }

    @Test
    void stagedNoDicomExamAdoptsToRegisteredFromStaged() {
        // STAGED 入口（二扫/接管同态租约）：无 DICOM 行集同口径直接完成——
        // 状态机 27→29 边集里 STAGED→REGISTERED 沿 v3.19 既有边
        SyncJob job = job("STAGED");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(row("/st/a/1.jpg", "1.9.1"),
                        row("/st/a/2.jpg", "1.9.1")));

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.jpg", "st/a/2.jpg"), "t1");

        assertTrue(outcome.isWholeAdopted());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.STAGED), eq(SyncJobState.REGISTERED), eq("tok"),
                contains("存量接管"), eq(true));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("from=STAGED"));
    }

    @Test
    void alreadyBoundStudyProceedsWithRebuild() {
        // 重复接管/竞态双写形态：study_instance_uid 已是同值（ALREADY_PRESENT）
        // 非冲突，照常重建台账落 PARSED——只有不同 UID 才是归属异常
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.ALREADY_PRESENT);

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm"), "t1");

        assertTrue(outcome.isWholeAdopted());
        verify(jobRepository).updateStudyMetadata(eq(job.getId()), eq("tok"), any());
        verify(seriesRepository).upsertBatch(eq(job.getId()), anyList());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.PARSED), eq("tok"),
                contains("存量接管"), eq(true));
    }

    @Test
    void seriesUidFormMismatchAdoptsWithRowUidAuthority() {
        // 行 UID 权威（2026-09-22，翻转原"失配换下一文件"行为）：旧链行集
        // Series UID 是 DWD/工具A 归属空间（第 3 段恒换字面量 933），与文件
        // 设备 UID 两套编号且 DWD 归属可异于文件内容——失配不再作废尝试，
        // 首个成功解析即定头，Series 行 UID 落行集值，失配计数进事件
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"),
                        row("/st/a/2.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "9.9.9"));

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"), "t1");

        assertTrue(outcome.isWholeAdopted());
        // 失配即接管：不再换下一文件重试（首个成功解析就定头）
        verify(dicomProcessor, times(1)).parseAndNormalize(any(), any(), any(), any());
        // Series 行 UID=行集值（非解析值 9.9.9），其余头字段取解析输出
        verify(seriesRepository).upsertBatch(eq(job.getId()), argThat(rows ->
                rows != null && rows.size() == 1
                        && "1.9.1".equals(rows.get(0).getSeriesInstanceUid())
                        && "3".equals(rows.get(0).getSeriesNumber())
                        && "FTP".equals(rows.get(0).getFtpCode())));
        // 形态失配留痕（观测面）
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("uidFormMismatch=1"));
    }

    @Test
    void parseAttemptsCappedAtThreePerSeries() {
        // 单 Series 至多试 3 个文件：第 4 行不再解析，失败 Series 不落行、
        // 整检查形态无 Study UID 回原链
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"),
                        row("/st/a/2.dcm", "1.9.1"), row("/st/a/3.dcm", "1.9.1"),
                        row("/st/a/4.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm", "st/a/3.dcm",
                        "st/a/4.dcm"), "t1");

        assertFalse(outcome.isWholeAdopted());
        verify(dicomProcessor, times(3)).parseAndNormalize(any(), any(), any(), any());
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK),
                eq("reason=parse-failed from=TRANSFERRING"));
    }

    @Test
    void blankStudyTagsDegradeToNullPayload() {
        // 检查级头全空（旧链成品头缺失形态）：降级为 null 载荷直通
        // updateStudyMetadata（与纯附件批同款，不算失败），Series 行照常
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1",
                        new ParsedStudyMetadata(null, null, null, null, null, null,
                                null, null, null, null, null)));

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm"), "t1");

        assertTrue(outcome.isWholeAdopted());
        verify(jobRepository).updateStudyMetadata(eq(job.getId()), eq("tok"), isNull());
        verify(seriesRepository).upsertBatch(eq(job.getId()), anyList());
    }

    @Test
    void wholeExamWithMultipleSeriesBuildsOneRowPerSeries() {
        // 行集按 Series UID 分组：两个 Series 两条 sync_series 行；同 Study 多
        // Series 是正常形态，首个成功解析的文件定 Study UID 与检查级头
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"),
                        row("/st/a/2.dcm", "1.9.2")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"), parseOutput("1.2.3", "1.9.2"));

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"), "t1");

        assertTrue(outcome.isWholeAdopted());
        verify(jobRepository).bindStudyUid(job.getId(), "1.2.3");
        verify(seriesRepository).upsertBatch(eq(job.getId()), argThat(rows ->
                rows != null && rows.size() == 2
                        && "1.9.1".equals(rows.get(0).getSeriesInstanceUid())
                        && "1.9.2".equals(rows.get(1).getSeriesInstanceUid())));
    }

    @Test
    void wholeExamMixedStudyEvidenceQuarantines() {
        // 复审 F1：两个 Series 解析出不同 Study UID（混装目录）——只存首个
        // 会把 B 检查挂到 A 名下（注册计划按 job 的 Study UID 归并全部
        // Series）。段 4.5 等效门禁在接管侧先行：零写入直接终局
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"),
                        row("/st/a/2.dcm", "1.9.2")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"), parseOutput("1.9.9", "1.9.2"));

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"), "t1");

        assertTrue(outcome.isQuarantined());
        assertFalse(outcome.isWholeAdopted());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED), eq("tok"),
                contains("目录归属冲突：批内含 2 个 Study"), eq(true));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED),
                eq("quarantined: multi-study directory (2)"));
        // 零台账写入：不首绑、不重建、不打接管事件
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                anyString());
    }

    @Test
    void partialMixedStudyEvidenceQuarantines() {
        // 复审 F1 混装形态：已接管子集本身跨两个 Study（1.dcm/2.dcm 有行、
        // 3.jpg 无行）——首绑任一 UID 都会把另一 Study 的 Series 归错，
        // 与整检查形态同判零写入终局
        SyncJob job = job("APPENDING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"),
                        row("/st/a/2.dcm", "1.9.2")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"), parseOutput("1.9.9", "1.9.2"));

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm", "st/a/3.jpg"), "t1");

        assertTrue(outcome.isQuarantined());
        assertNullProcessingSnapshot(outcome);
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq(SyncJobState.QUARANTINED), eq("tok"),
                contains("目录归属冲突"), eq(true));
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                anyString());
    }

    @Test
    void gateUnreadableEvidenceFallsBackWithEvent() {
        // 降级留痕（观测面）：介质门禁不过回原链，事件 reason=gate 带定位路径——
        // 存量期排查"行在盘不在"不再只能 grep 日志
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(false);

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm"), "t1");

        assertFalse(outcome.isWholeAdopted());
        assertNullProcessingSnapshot(outcome);
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK),
                contains("reason=gate path=/st/a/1.dcm from=TRANSFERRING"));
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                anyString());
    }

    @Test
    void missingSeriesUidWholeExamFallsBackWithEvent() {
        // 解析类证据行缺 Series UID（整检查形态）：血缘不可重建回原链，
        // 事件 reason=missing-series-uid；门禁与解析均不发起
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", null)));

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm"), "t1");

        assertFalse(outcome.isWholeAdopted());
        verify(fileLocator, never()).locate(any(), any());
        verify(dicomProcessor, never()).parseAndNormalize(any(), any(), any(), any());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK),
                eq("reason=missing-series-uid from=TRANSFERRING"));
    }

    @Test
    void bindConflictWholeExamFallsBackWithEvent() {
        // 首绑冲突回原链（段 5 终局照旧显形）：事件 reason=bind-conflict，
        // 零台账写入（不重建 Series 行、不打接管成功事件）
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.CONFLICT);

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm"), "t1");

        assertFalse(outcome.isWholeAdopted());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK),
                eq("reason=bind-conflict from=TRANSFERRING"));
    }

    @Test
    void partialBindConflictQuarantines() {
        // 外部复审 R1：混装首绑冲突的承载文件恰是被剔出处理视图的接管子集，
        // 交原链=原链只见余文件、冲突证据不可再显形——段 5 同款零写入终局
        // （APPENDING 入口用追加变体文案与事件）
        SyncJob job = job("APPENDING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.CONFLICT);

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/1.dcm", "st/a/3.jpg"), "t1");

        assertTrue(outcome.isQuarantined());
        assertFalse(outcome.isWholeAdopted());
        assertNullProcessingSnapshot(outcome);
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq(SyncJobState.QUARANTINED), eq("tok"),
                eq("追加文件目录归属冲突：文件内Study UID与已绑定不一致"), eq(true));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED),
                eq("quarantined: appending study-uid bind conflict"));
        // 零台账写入：不重建、不写检查级元数据、不打接管事件、不打降级事件
        // （终局走 state.changed）
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(jobRepository, never()).updateStudyMetadata(any(), any(), any());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                anyString());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK),
                anyString());
    }

    @Test
    void partialCrossJobBindConflictQuarantinesFromTransferring() {
        // 同判的跨 job 形态（uk_hospital_study_uid 唯一键挡下）+ 非追加入口：
        // 消息/事件不带"追加文件"前缀，与段 5 TRANSFERRING 变体逐字对齐
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));
        when(jobRepository.bindStudyUid(job.getId(), "1.2.3"))
                .thenReturn(StudyUidBindResult.CROSS_JOB_CONFLICT);

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/1.dcm", "st/a/3.jpg"), "t1");

        assertTrue(outcome.isQuarantined());
        assertFalse(outcome.isWholeAdopted());
        assertNullProcessingSnapshot(outcome);
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED), eq("tok"),
                eq("目录归属冲突：同院另一目录已绑定该 Study"), eq(true));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED),
                eq("quarantined: study-uid bind conflict"));
        // 零台账写入全口径（与追加变体同款断言面）
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(jobRepository, never()).updateStudyMetadata(any(), any(), any());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                anyString());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK),
                anyString());
    }

    @Test
    void partialParseAllFailedWithoutDicomTodoFallsBack() {
        // 外部复审 R2：接管子集本地解析全失败且余文件全是附件——降级行会把
        // 无 Study 身份的 job 推到 PARSED，注册计划永久 waiting（注册链不
        // 回头重解析）。不写降级行回原链重做，事件 reason=parse-failed
        // mode=partial
        SyncJob job = job("APPENDING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/1.dcm", "st/a/3.jpg"), "t1");

        assertFalse(outcome.isWholeAdopted());
        assertFalse(outcome.isQuarantined());
        assertNullProcessingSnapshot(outcome);
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK),
                eq("reason=parse-failed mode=partial from=APPENDING"));
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                anyString());
    }

    @Test
    void partialParseAllFailedWithDicomTodoWritesNoSeriesRows() {
        // 外审 P1 收口（翻转原 R2 边界行为）：解析失败的 Series 不落降级行——
        // 行集分组 UID 配行内 modality 的降级行归属未经任何防线校验，注册
        // 计划会按 job 的 Study UID 归并全部 Series 行（错归属无痕）。余文件
        // 含解析类时接管照常成立（免重下价值保留），零行零首绑零元数据，
        // Series 行与 Study 身份都留给余文件原链发布/段 5 首绑
        SyncJob job = job("APPENDING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"), "t1");

        assertTrue(outcome.getProcessingSnapshot() != null);
        // 零 Series 行、零首绑、零检查级元数据：Study 身份留给原链
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
        verify(jobRepository, never()).updateStudyMetadata(any(), any(), any());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("mode=partial"));
        // 缺行留痕：parsed=0 degraded=1（对查 image360 有行而 sync_series 无行）
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("parsed=0 degraded=1"));
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK),
                anyString());
    }

    @Test
    void wholeExamPartialSeriesParseFailureDropsFailedSeriesRow() {
        // 外审 P1（整检查形态同洞）：两 Series 一成一败——失败 Series 不落
        // 降级行（归属未校验，注册计划按 job Study UID 归并全量 Series 行），
        // 成功 Series 照常重建落 PARSED；事件 degraded=1 留痕（缺行有痕）
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"),
                        row("/st/a/2.dcm", "1.9.2")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"))
                .thenReturn(null);

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"), "t1");

        assertTrue(outcome.isWholeAdopted());
        // 只落成功 Series 的行，失败 Series 不降级补行
        verify(seriesRepository).upsertBatch(eq(job.getId()), argThat(rows ->
                rows != null && rows.size() == 1
                        && "1.9.1".equals(rows.get(0).getSeriesInstanceUid())));
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.PARSED), eq("tok"),
                contains("存量接管"), eq(true));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("mode=whole"));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("degraded=1"));
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK),
                anyString());
    }

    @Test
    void wholeExamForeignSuccessRowQuarantinesZeroWrite() {
        // 外审 F4-1 + 2026-10-13 共享目录贯通：注册计划按域+Series UID 取全量
        // 成功行，外目录同 Series 的旧链成功行会并入本检查计划错挂影像——接管
        // 不经发布事务的 verifyNoExtraSuccessRows，门禁在重建出 Study UID 之后
        // （姊妹目录归因须 UID）、任何台账写入之前等效落地，零写入终局
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(image360Repository.findByDomainAndSeries("dom", "1.9.1"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"),
                        row("/st/b/9.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm"), "t1");

        assertTrue(outcome.isQuarantined());
        assertFalse(outcome.isWholeAdopted());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.QUARANTINED), eq("tok"),
                eq("目录归属冲突：Series 在其他检查目录存在成功行，转人工裁决"), eq(true));
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.JOB_STATE_CHANGED),
                eq("quarantined: cross-directory series success rows"));
        // 零写入：门禁先于首绑/元数据/行集/计数清理（重建与介质门禁只读）
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
        verify(jobRepository, never()).updateStudyMetadata(any(), any(), any());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
        verify(jobRepository, never()).clearJobCounter(any(), anyString(), any());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                anyString());
        verify(eventRepository, never()).record(any(), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK),
                anyString());
    }

    @Test
    void foreignRowUnderSharedSiblingDirectoryAdoptsInsteadOfQuarantine() {
        // 2026-10-13 共享目录贯通：前缀外成功行落在与本批 Study 建立关联的
        // 姊妹目录（已绑主目录）之下＝同 Study 自己的历史行，归因放行照常
        // 接管；无关联（未注入关联查询）时同一形态仍按污染隔离（上一测）
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(image360Repository.findByDomainAndSeries("dom", "1.9.1"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"),
                        row("/st/b/9.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));

        com.ykys.dicomparser.mapper.ImageIdentityMapper identities =
                mock(com.ykys.dicomparser.mapper.ImageIdentityMapper.class);
        SyncJob sibling = new SyncJob();
        sibling.setId(9L);
        sibling.setHospitalCode("xxx2");
        sibling.setRemoteStudyRoot("st/b");
        when(identities.findStudyDirectories("xxx2", "1.2.3"))
                .thenReturn(Collections.singletonList(sibling));
        org.springframework.test.util.ReflectionTestUtils.setField(service,
                "sharedStudyDirectories", new SharedStudyDirectoryService(
                        identities, mock(com.ykys.dicomparser.port.SyncEventRepository.class)));

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm"), "t1");

        assertTrue(outcome.isWholeAdopted());
        assertFalse(outcome.isQuarantined());
        verify(jobRepository).bindStudyUid(1L, "1.2.3");
        verify(seriesRepository).upsertBatch(eq(1L), anyList());
        verify(jobRepository, never()).compareAndSetState(any(), any(SyncJobState.class),
                eq(SyncJobState.QUARANTINED), anyString(), any(), anyBoolean());
    }

    @Test
    void ownDirectoryHistoryRowsStillAdopt() {
        // 正向对照（发布链同款放行语义）：同 Series 的成功行全部落在检查根
        // 前缀内=本目录自己的历史（含旧链行），不判污染，照常整检查接管
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(image360Repository.findByDomainAndSeries("dom", "1.9.1"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"),
                        row("/st/a/2.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));

        StockAdoptionService.AdoptionOutcome outcome =
                service.tryAdopt(job, profile(), snapshot("st/a/1.dcm"), "t1");

        assertTrue(outcome.isWholeAdopted());
        verify(seriesRepository).upsertBatch(eq(job.getId()), anyList());
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.TRANSFERRING), eq(SyncJobState.PARSED), eq("tok"),
                contains("存量接管"), eq(true));
    }

    @Test
    void partialForeignSuccessRowQuarantinesFromAppending() {
        // F4-1 混装形态：被剔出处理视图的接管 Series 不进余文件发布计划，
        // 发布链集合校验同样不查它们——门禁必须覆盖混装分支（2026-10-13
        // 贯通批门禁下移到重建之后：补解析桩让 Study UID 产出、门禁实跑）
        SyncJob job = job("APPENDING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(image360Repository.findByDomainAndSeries("dom", "1.9.1"))
                .thenReturn(Collections.singletonList(row("/st/b/9.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/1.dcm", "st/a/3.jpg"), "t1");

        assertTrue(outcome.isQuarantined());
        assertNullProcessingSnapshot(outcome);
        verify(jobRepository).compareAndSetState(eq(job.getId()),
                eq(SyncJobState.APPENDING), eq(SyncJobState.QUARANTINED), eq("tok"),
                eq("目录归属冲突：Series 在其他检查目录存在成功行，转人工裁决"), eq(true));
        verify(jobRepository, never()).bindStudyUid(any(), anyString());
        verify(seriesRepository, never()).upsertBatch(any(), anyList());
    }

    @Test
    void partialRebuildCarriesAdoptedStudyUid() {
        // F4-2 契约：混装接管重建+首绑成功时，partial 结果携带已验证 Study
        // UID——编排层余文件全坏时批内 Study 证据由此提供（未绑定为 null）
        SyncJob job = job("APPENDING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"), "t1");

        assertTrue(outcome.getProcessingSnapshot() != null);
        assertEquals("1.2.3", outcome.getAdoptedStudyUid());
        verify(seriesRepository).upsertBatch(eq(job.getId()), anyList());
    }

    @Test
    void partialRequeuesAdoptedFileWhoseLocalProductIsMissing() {
        // D07-0005（2026-09-24 裁定）：旧链行存在但本地成品明确不在位（行在
        // 物不在，文件仍在源端清单内）时无冲突面，该文件转待处理照常下载
        // 发布——不再被文件级跳过后落注册计划文件门禁永久等待。成品缺失的
        // 行本地解析自然失败（degraded 有痕），Study UID 留给余文件原链首绑
        SyncJob job = job("APPENDING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(false);

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"), "t1");

        // 1.dcm 转入待处理：处理视图含全部两个文件（原 todo 2.dcm + 转入 1.dcm）
        assertTrue(outcome.getProcessingSnapshot() != null);
        assertEquals(2, outcome.getProcessingSnapshot().getFiles().size());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("files=0 todo=2"));
    }

    @Test
    void partialKeepsAdoptedFileSkippedWhenLocalProductInPlace() {
        // 对照：成品在位维持现行文件级跳过——重下撞 final 旧链成品（跨链
        // 字节不一致实证必撞冲突）的保护不因判据收窄回退
        SyncJob job = job("APPENDING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/1.dcm", "st/a/2.dcm"), "t1");

        assertTrue(outcome.getProcessingSnapshot() != null);
        assertEquals(1, outcome.getProcessingSnapshot().getFiles().size());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("files=1 todo=1"));
    }

    @Test
    void partialConservativelySkipsAdoptedFileWhenPathUndeterminable() {
        // 路径无法判定的两形态保守保持跳过（现行形态，不引入新面）：行身份
        // 不完整 locate=null / 路径重建异常。夹具用 jpg 附件行——不进
        // dicomRowsBySeries，重分类后不再有 locate 调用。其文件缺失仍由
        // 注册计划文件门禁显形
        SyncJob job = job("APPENDING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/3.jpg", null)));
        when(fileLocator.locate(any(), any())).thenReturn(null);

        StockAdoptionService.AdoptionOutcome outcome = service.tryAdopt(
                job, profile(), snapshot("st/a/3.jpg", "st/a/2.dcm"), "t1");

        assertTrue(outcome.getProcessingSnapshot() != null);
        assertEquals(1, outcome.getProcessingSnapshot().getFiles().size());
        verify(eventRepository).record(eq(job.getId()), eq("xxx2"),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STOCK_ADOPTED),
                contains("files=1 todo=1"));

        // 异常形态同判：路径重建抛出（锚段不可判定）按保守跳过收口
        when(fileLocator.locate(any(), any()))
                .thenThrow(new com.ykys.dicomparser.contract.ContractViolationException(
                        "anchor"));
        StockAdoptionService.AdoptionOutcome thrownOutcome = service.tryAdopt(
                job("APPENDING"), profile(), snapshot("st/a/3.jpg", "st/a/2.dcm"), "t2");

        assertTrue(thrownOutcome.getProcessingSnapshot() != null);
        assertEquals(1, thrownOutcome.getProcessingSnapshot().getFiles().size());
    }

    @Test
    void sharedDirectoryCanAdoptWholeAndPartialStock() {
        SharedStudyDirectoryService links = mock(SharedStudyDirectoryService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "sharedStudyDirectories", links);
        when(links.tryLink(any(), any(), eq("1.2.3"), any())).thenReturn(true);
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any())).thenReturn(parseOutput("1.2.3", "1.9.1"));
        when(jobRepository.bindStudyUid(any(), eq("1.2.3"))).thenReturn(StudyUidBindResult.CROSS_JOB_CONFLICT);
        HospitalProfile enabled = profile().toBuilder().allowSharedStudyDirectories(true).build();
        assertTrue(service.tryAdopt(job("TRANSFERRING"), enabled, snapshot("st/a/1.dcm"), "t").isWholeAdopted());
        StockAdoptionService.AdoptionOutcome partial = service.tryAdopt(job("TRANSFERRING"), enabled,
                snapshot("st/a/1.dcm", "st/a/2.dcm"), "t");
        assertFalse(partial.isQuarantined());
        assertTrue(partial.getProcessingSnapshot() != null);
    }

    @Test
    void partialStockRefreshesIdentityBeforeProcessingRemainingFiles() {
        SyncJob job = job("TRANSFERRING");
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Collections.singletonList(row("/st/a/1.dcm", "1.9.1")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"));
        HospitalProfile enabled = profile().toBuilder().allowDirectoryStudyUidDrift(true).build();
        StockAdoptionService.AdoptionOutcome result = service.tryAdopt(job, enabled,
                snapshot("st/a/1.dcm", "st/a/2.dcm"), "t");
        assertTrue(result.getProcessingSnapshot() != null);
        assertEquals("P-1", job.getPatientId());
        assertEquals("ACC-1", job.getAccessionNumber());
        assertTrue(com.ykys.dicomparser.domain.policy.DirectoryStudyDriftPolicy.permitsMetadata(
                enabled, job, parseOutput("other-study", "other-series").getStudyTags()));
    }

    @Test
    void sharedStockChecksHeadersOfEveryReconstructedSeries() {
        com.ykys.dicomparser.mapper.ImageIdentityMapper identities = mock(com.ykys.dicomparser.mapper.ImageIdentityMapper.class);
        SharedStudyDirectoryService links = new SharedStudyDirectoryService(identities, eventRepository);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "sharedStudyDirectories", links);
        SyncJob owner = job("REGISTERED"); owner.setId(2L); owner.setPatientId("P-1");
        owner.setStudyInstanceUid("1.2.3");
        when(identities.findStudyOwner("xxx2", "1.2.3")).thenReturn(owner);
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"), row("/st/a/2.dcm", "1.9.2")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("1.2.3", "1.9.1"), parseOutput("1.2.3", "1.9.2",
                        new ParsedStudyMetadata("P-2", null, null, null, null, null, null, null, null, null, null)));
        when(jobRepository.bindStudyUid(any(), eq("1.2.3"))).thenReturn(StudyUidBindResult.CROSS_JOB_CONFLICT);
        assertFalse(service.tryAdopt(job("TRANSFERRING"), profile().toBuilder().allowSharedStudyDirectories(true).build(),
                snapshot("st/a/1.dcm", "st/a/2.dcm"), "t").isWholeAdopted());
        verify(identities, never()).linkStudy(any(), any(), any(), any());
    }

    @Test
    void optedInMixedLegacyStudyKeepsDirectoryBindingAndAllSeries() {
        SyncJob job = job("TRANSFERRING");
        job.setStudyDate(new java.util.Date(0));
        job.setStudyInstanceUid("original"); job.setPatientId("P-1"); job.setAccessionNumber("ACC-1");
        HospitalProfile enabled = profile().toBuilder().allowDirectoryStudyUidDrift(true).build();
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"), row("/st/a/2.dcm", "1.9.2")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("original", "1.9.1"), parseOutput("different", "1.9.2"));
        when(jobRepository.bindStudyUid(job.getId(), "original")).thenReturn(StudyUidBindResult.ALREADY_PRESENT);
        assertTrue(service.tryAdopt(job, enabled, snapshot("st/a/1.dcm", "st/a/2.dcm"), "t").isWholeAdopted());
        verify(seriesRepository).upsertBatch(eq(job.getId()), argThat(rows -> rows.size() == 2));
        verify(eventRepository).record(eq(job.getId()), anyString(),
                eq(com.ykys.dicomparser.domain.model.SyncEventTypes.DOWNLOAD_STUDY_UID_DRIFT_ACCEPTED), anyString());
    }

    @Test
    void firstMixedStudyStockEstablishesIdentityBeforeWholeAndPartialBinding() {
        verifyInitialMixedStock(false, true);
        org.mockito.Mockito.clearInvocations(jobRepository, seriesRepository);
        verifyInitialMixedStock(true, true);
    }

    @Test
    void firstMixedStudyStockLosingClaimCannotBindOrWriteSeries() {
        verifyInitialMixedStock(false, false);
    }

    private void verifyInitialMixedStock(boolean partial, boolean identityWriteSucceeds) {
        SyncJob job = job("TRANSFERRING");
        HospitalProfile enabled = profile().toBuilder().allowDirectoryStudyUidDrift(true).build();
        when(image360Repository.findTransportedRecordsUnder("/st/a/", "FTP"))
                .thenReturn(Arrays.asList(row("/st/a/1.dcm", "1.9.1"), row("/st/a/2.dcm", "1.9.2")));
        when(fileLocator.locate(any(), any())).thenReturn(tempDir.resolve("old.dcm"));
        when(fileLocator.isReadableFile(any())).thenReturn(true);
        when(dicomProcessor.parseAndNormalize(any(), any(), any(), any()))
                .thenReturn(parseOutput("first", "1.9.1"), parseOutput("second", "1.9.2"));
        when(jobRepository.updateStudyMetadata(eq(job.getId()), eq("tok"), any()))
                .thenReturn(identityWriteSucceeds);
        BatchSnapshot files = partial ? snapshot("st/a/1.dcm", "st/a/2.dcm", "st/a/3.dcm")
                : snapshot("st/a/1.dcm", "st/a/2.dcm");
        if (!identityWriteSucceeds) {
            org.junit.jupiter.api.Assertions.assertThrows(com.ykys.dicomparser.domain.model.ClaimLostException.class,
                    () -> service.tryAdopt(job, enabled, files, "t"));
            verify(jobRepository, never()).bindStudyUid(any(), any());
            verify(seriesRepository, never()).upsertBatch(any(), any());
            return;
        }
        StockAdoptionService.AdoptionOutcome result = service.tryAdopt(job, enabled, files, "t");
        assertFalse(result.isQuarantined());
        assertEquals(!partial, result.isWholeAdopted());
        assertEquals("first", job.getStudyInstanceUid());
        assertEquals("P-1", job.getPatientId());
        assertEquals("ACC-1", job.getAccessionNumber());
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(jobRepository);
        order.verify(jobRepository).updateStudyMetadata(eq(job.getId()), eq("tok"), any());
        order.verify(jobRepository).bindStudyUid(job.getId(), "first");
        verify(seriesRepository).upsertBatch(eq(job.getId()), argThat(rows -> rows.size() == 2));
    }

    // ==================== 夹具 ====================

    private static void assertNullProcessingSnapshot(
            StockAdoptionService.AdoptionOutcome outcome) {
        assertTrue(outcome.getProcessingSnapshot() == null,
                "终局形态无处理视图（调用方不再进暂存处理）");
    }

    /** 证据行（全列口径：Series UID 分组依赖） */
    private Image360Record row(String path, String seriesUid) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        return Image360Record.builder()
                .domainId("dom").seriesInstanceUid(seriesUid)
                .sopInstanceUid("sop-" + path.hashCode()).storageId(141)
                .documentPath("xxx2/image/st/a")
                .documentName(name)
                .transportStatus(1).parseStatus(1).fileType("dcm")
                .sourceDocumentPath(path).ftpCode("FTP").modality("CT")
                .build();
    }

    private DicomProcessingOutput parseOutput(String studyUid, String seriesUid) {
        return parseOutput(studyUid, seriesUid,
                new ParsedStudyMetadata("P-1", "张三", new java.util.Date(0), "M", "040Y",
                        new java.util.Date(0), "080000", "ACC-1", null, null, null));
    }

    private DicomProcessingOutput parseOutput(String studyUid, String seriesUid,
                                               ParsedStudyMetadata studyTags) {
        ParsedDicomMetadata metadata = new ParsedDicomMetadata(studyUid, seriesUid, "sop-1",
                "1.2.840.10008.5.1.4.1.1.7", 1, null, null, null, null, null, null, null,
                null, null, "CT", 1, 1, 1, 1, null, null);
        ParsedSeriesMetadata seriesTags = new ParsedSeriesMetadata(seriesUid, null, "CT",
                "3", null, "091500", null, null, null, null, null, null, null, null, null);
        return new DicomProcessingOutput(true, null, metadata, null, true, null,
                studyTags, seriesTags);
    }

    private SyncJob job(String state) {
        SyncJob job = new SyncJob();
        job.setId(1L);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot("st/a");
        job.setState(state);
        job.setClaimToken("tok");
        return job;
    }

    private HospitalProfile profile() {
        return HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .finalRoot(tempDir.resolve("final").toString())
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .build();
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
}
