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
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 单检查注册编排（代码设计 7.1，v6）：等待保持 REGISTERING、事务不完整保持、
 * REGISTERING→REGISTERED 段末交接、追加轮 append.registered 事件、
 * fencing 让位不写、兜底异常写等待消息后上抛。
 */
class RegistrationExamServiceTest {

    private RegistrationPlanFactory planFactory;
    private OracleRegistrationTransaction oracleTransaction;
    private LedgerStatusWriter statusWriter;
    private AvailabilityVerificationService verificationService;
    private SyncEventRepository eventRepository;
    private SyncArtifactRepository artifactRepository;
    private SyncJobRepository jobRepository;
    private com.ykys.dicomparser.port.UkClaimLedgerRepository ukClaimLedger;
    private com.ykys.dicomparser.port.OracleRegistrationRepository oracleRepo;
    private RegistrationExamService service;

    private SyncJob job;
    private HospitalProfile profile;

    @BeforeEach
    void setUp() {
        planFactory = Mockito.mock(RegistrationPlanFactory.class);
        oracleTransaction = Mockito.mock(OracleRegistrationTransaction.class);
        statusWriter = Mockito.mock(LedgerStatusWriter.class);
        verificationService = Mockito.mock(AvailabilityVerificationService.class);
        eventRepository = Mockito.mock(SyncEventRepository.class);
        artifactRepository = Mockito.mock(SyncArtifactRepository.class);
        jobRepository = Mockito.mock(SyncJobRepository.class);
        ukClaimLedger = Mockito.mock(com.ykys.dicomparser.port.UkClaimLedgerRepository.class);
        oracleRepo = Mockito.mock(com.ykys.dicomparser.port.OracleRegistrationRepository.class);
        service = new RegistrationExamService(planFactory, oracleTransaction, statusWriter,
                verificationService, eventRepository,
                new ProcessingTraceFactory(), new StatusMessageFormatter(),
                new PendingArtifactSweeper(artifactRepository, jobRepository, eventRepository),
                ukClaimLedger, oracleRepo, new VerifiedRegistrationCompletion(jobRepository, eventRepository, ukClaimLedger));
        job = registeringJob();
        profile = HospitalProfile.builder().hospitalCode("xxx2").domainId("dom").build();
    }

    @Test
    void canonicalManualHoldAfterPublicationStillPreventsAliasRegistration() {
        HospitalProfile multi = profile.toBuilder()
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FTP").build())
                .additionalSources(java.util.Collections.singletonList(HospitalProfile.DiscoverySettings.builder()
                        .sourceId("archive").ftpCode("ARCHIVE").build())).build();
        com.ykys.dicomparser.application.download.MultiSourceIdentityService identities =
                Mockito.mock(com.ykys.dicomparser.application.download.MultiSourceIdentityService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "multiSourceIdentity", identities);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "studyPublicationGuard",
                new com.ykys.dicomparser.application.support.StudyPublicationGuard());
        job.setSourceId("archive"); job.setCanonicalJobId(99L);
        when(identities.lineageActive(any())).thenReturn(true);
        when(identities.isStudyHeld(job)).thenReturn(true);
        RegistrationExamResult result = service.process(job, multi);
        assertEquals(RegistrationExamResult.Type.RETRYABLE, result.getType());
        verify(planFactory, never()).build(any(), any());
        verify(oracleTransaction, never()).register(any());
    }

    @Test
    void waitingKeepsRegisteringWithShortMessage() {
        when(planFactory.build(job, profile))
                .thenReturn(PlanBuildResult.waiting("影像文件待核查"));

        RegistrationExamResult result = service.process(job, profile);

        assertEquals(RegistrationExamResult.Type.RETRYABLE, result.getType());
        verify(statusWriter).keepAndExplain(job, "影像文件待核查");
        verify(oracleTransaction, never()).register(any(RegistrationPlan.class));
    }

    @Test
    void terminalDefenseQuarantinesInsteadOfWaitingForever() {
        // 防御终局（PR-V6c，测试集 C04）：解析门禁被打穿时已发布行集确定性非法，
        // REGISTERING→QUARANTINED 交人工裁决——此前 waiting 无限重领（实测 69 次）
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.terminal(
                "series_instance_uid 长度非法（防御终局），已发布行集待人工核查: 1.2.3"));

        RegistrationExamResult result = service.process(job, profile);

        assertEquals(RegistrationExamResult.Type.BUSINESS_REJECTED, result.getType());
        verify(statusWriter).toTerminal(eq(job),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.REGISTERING),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.QUARANTINED),
                contains("防御终局"));
        verify(oracleTransaction, never()).register(any(RegistrationPlan.class));
        verify(statusWriter, never()).keepAndExplain(any(SyncJob.class), anyString());
    }

    @Test
    void incompleteRegistrationKeepsRegistering() {
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan))
                .thenReturn(new RegistrationResult(false, 2, 2, 1, 1, Collections.emptyList()));

        RegistrationExamResult result = service.process(job, profile);

        assertEquals(RegistrationExamResult.Type.RETRYABLE, result.getType());
        verify(statusWriter).keepAndExplain(job, "注册未完整，请查日志");
        verify(statusWriter, never()).transition(any(SyncJob.class), any(), any(), any(), anyBoolean());
    }

    @Test
    void completeRegistrationCasSuccessReturnsCompleted() {
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(completeResult());

        RegistrationExamResult result = service.process(job, profile);

        assertTrue(result.isCompleted());
        verify(statusWriter).transition(job,
                com.ykys.dicomparser.domain.model.SyncJobState.REGISTERING,
                com.ykys.dicomparser.domain.model.SyncJobState.REGISTERED,
                com.ykys.dicomparser.domain.model.SyncJobState.REGISTERED.chineseLabel(), true);
        verify(verificationService).verifyAsync(eq(job), eq(profile), eq(plan), any(String.class));
        // 首次注册（registered_at 为空）：不写 append.registered；无 PENDING 悬行不转追加
        verify(eventRepository, never()).record(anyLong(), anyString(), anyString(), anyString());
        verify(jobRepository, never()).compareAndSetStateUnclaimed(anyLong(), any(), any(), anyString());
    }

    @Test
    void appendingRoundWritesAppendRegisteredEvent() {
        job.setRegisteredAt(LocalDateTime.of(2026, 8, 1, 10, 0)); // 首注册已落 registered_at
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(completeResult());

        RegistrationExamResult result = service.process(job, profile);

        assertTrue(result.isCompleted());
        verify(eventRepository).record(eq(100L), eq("xxx2"),
                eq(SyncEventTypes.APPEND_REGISTERED),
                contains("追加注册完成 series=2 images=2"));
    }

    @Test
    void pendingSweepMovesToAppendingWithEvent() {
        // 静默窗口期落的 PENDING 悬行（PR-V6a #1）：注册完成点必须接住——
        // 无此扫尾，该批文件因"台账已见过"永不再触发发现层 diff
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(completeResult());
        when(artifactRepository.countPending(100L, "incoming/pacs/st-a")).thenReturn(3);
        when(jobRepository.compareAndSetStateUnclaimed(eq(100L),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.REGISTERED),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.APPENDING),
                anyString())).thenReturn(true);

        RegistrationExamResult result = service.process(job, profile);

        assertTrue(result.isCompleted());
        verify(jobRepository).compareAndSetStateUnclaimed(eq(100L),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.REGISTERED),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.APPENDING),
                contains("3 个未处理文件"));
        verify(eventRepository).record(eq(100L), eq("xxx2"),
                eq(SyncEventTypes.JOB_APPENDING), contains("files=3"));
    }

    @Test
    void pendingSweepZeroHangingFilesNeverMovesToAppending() {
        // 悬行判据＝"未进 image360 的 PENDING 文件"（PR-V6b）：已发布文件对应的
        // PENDING 行不算——计数为 0 时绝不转追加，否则注册完成点无限循环
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(completeResult());
        when(artifactRepository.countPending(eq(100L), eq("incoming/pacs/st-a")))
                .thenReturn(0);

        RegistrationExamResult result = service.process(job, profile);

        assertTrue(result.isCompleted());
        verify(jobRepository, never()).compareAndSetStateUnclaimed(
                anyLong(), any(), any(), anyString());
        verify(eventRepository, never()).record(eq(100L), eq("xxx2"),
                eq(SyncEventTypes.JOB_APPENDING), anyString());
    }

    @Test
    void pendingSweepCasLostStillCompletesRegistration() {
        // 与发现层并发触发同款无主 CAS：对方先转走，本方 moved=false 只跳过事件
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(completeResult());
        when(artifactRepository.countPending(100L, "incoming/pacs/st-a")).thenReturn(1);
        when(jobRepository.compareAndSetStateUnclaimed(anyLong(), any(), any(), anyString()))
                .thenReturn(false);

        RegistrationExamResult result = service.process(job, profile);

        assertTrue(result.isCompleted());
        verify(eventRepository, never()).record(eq(100L), eq("xxx2"),
                eq(SyncEventTypes.JOB_APPENDING), anyString());
    }

    @Test
    void pendingSweepFailureDoesNotBreakRegistration() {
        // 注册事实已成立：扫尾自身故障只告警，不能回滚/上抛破坏完成语义
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(completeResult());
        when(artifactRepository.countPending(100L, "incoming/pacs/st-a"))
                .thenThrow(new RuntimeException("360 抖动"));

        RegistrationExamResult result = service.process(job, profile);

        assertTrue(result.isCompleted());
        verify(verificationService).verifyAsync(eq(job), eq(profile), eq(plan), any(String.class));
    }

    @Test
    void ukClaimedNoOpPlanCompletesWithoutOracleTransaction() {
        // v3.67 uk 批＋v3.68 证据批：plan==null（全认领 no-op 完成）先按认领
        // 台账 SOP 集验 Oracle 对手资产在场（image360 认领只证发布面，外审
        // R2），全在场才 REGISTERING→REGISTERED 直接收口——跳过 Oracle 事务
        // 与可见性验证（本检查根下 image360 零行，PATH 期望源空集天然通过）；
        // 悬行扫尾照常（认领文件已终局 UK_CLAIMED 不计 countPending）
        when(planFactory.build(job, profile))
                .thenReturn(PlanBuildResult.readyNoOp("uk 认领完成（影像已在其它检查名下注册）"));
        when(ukClaimLedger.findByJob(100L)).thenReturn(Collections.singletonList(
                new com.ykys.dicomparser.domain.model.UkClaimRecord(
                        100L, "pacs/st-a/img.dcm", "1.2.3", null)));
        com.ykys.dicomparser.entity.Image present = new com.ykys.dicomparser.entity.Image();
        present.setSopInstanceUid("1.2.3");
        when(oracleRepo.findImagesBySopInstanceUids(any()))
                .thenReturn(Collections.singletonList(present));

        RegistrationExamResult result = service.process(job, profile);

        assertTrue(result.isCompleted());
        verify(statusWriter).transition(eq(job),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.REGISTERING),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.REGISTERED),
                contains("uk 认领"), eq(true));
        verify(oracleTransaction, never()).register(any(RegistrationPlan.class));
        verify(verificationService, never()).verifyAsync(any(), any(), any(), any());
        verify(jobRepository, never()).compareAndSetStateUnclaimed(
                anyLong(), any(), any(), anyString());
    }

    @Test
    void ukClaimedNoOpWithOracleAbsentQuarantines() {
        // v3.68 证据批（外审 R2 反例）：认领台账在而 Oracle 对手影像缺行＝
        // 证据不足，不得假完成——REGISTERING→QUARANTINED 响亮转人工
        //（工件已 UK_CLAIMED，回等待会被同一 no-op 判定再领成死循环）
        when(planFactory.build(job, profile))
                .thenReturn(PlanBuildResult.readyNoOp("uk 认领完成（影像已在其它检查名下注册）"));
        when(ukClaimLedger.findByJob(100L)).thenReturn(Collections.singletonList(
                new com.ykys.dicomparser.domain.model.UkClaimRecord(
                        100L, "pacs/st-a/img.dcm", "1.2.3", null)));
        when(oracleRepo.findImagesBySopInstanceUids(any()))
                .thenReturn(Collections.emptyList());

        RegistrationExamResult result = service.process(job, profile);

        assertEquals(RegistrationExamResult.Type.BUSINESS_REJECTED, result.getType());
        verify(statusWriter).toTerminal(eq(job),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.REGISTERING),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.QUARANTINED),
                contains("Oracle 证据不足"));
        verify(statusWriter, never()).transition(any(), any(), any(), any(), anyBoolean());
        verify(oracleTransaction, never()).register(any(RegistrationPlan.class));
    }

    @Test
    void ukClaimedNoOpWithoutLedgerRowsQuarantines() {
        // v3.68 证据批（外审 R2）：no-op 出口而认领台账空＝工件指纹与认领
        // 映射记账不一致（发布侧两写同事务、正常流不可能），同样转人工
        when(planFactory.build(job, profile))
                .thenReturn(PlanBuildResult.readyNoOp("uk 认领完成（影像已在其它检查名下注册）"));
        when(ukClaimLedger.findByJob(100L)).thenReturn(Collections.emptyList());

        RegistrationExamResult result = service.process(job, profile);

        assertEquals(RegistrationExamResult.Type.BUSINESS_REJECTED, result.getType());
        verify(statusWriter).toTerminal(eq(job),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.REGISTERING),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.QUARANTINED),
                contains("台账缺失"));
        verify(statusWriter, never()).transition(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void transactionClaimedSopsRecordedToLedgerAfterComplete() {
        // v3.68 证据批：事务 claimed-elsewhere 结果补记认领台账（documentPath
        // 取计划影像口径，与发布侧认领行同口径）——验证面据此按认领口径核对
        com.ykys.dicomparser.entity.Image image = new com.ykys.dicomparser.entity.Image();
        image.setSopInstanceUid("1.2.840.1");
        image.setDocumentPath("pacs/st-a");
        RegistrationPlan plan = new RegistrationPlan(new com.ykys.dicomparser.entity.Study(),
                Collections.singletonList(new com.ykys.dicomparser.entity.Series()),
                Collections.singletonList(image),
                1, 1, new StudyJobKey("xxx2", "incoming/pacs/st-a", 100L));
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(RegistrationResult.complete(1, 1, 1, 0,
                Collections.singletonList("1.2.840.1")));

        RegistrationExamResult result = service.process(job, profile);

        assertTrue(result.isCompleted());
        verify(ukClaimLedger).insertClaims(Mockito.argThat(
                (java.util.List<com.ykys.dicomparser.domain.model.UkClaimRecord> records) ->
                        records != null && records.size() == 1
                                && "1.2.840.1".equals(records.get(0).getSopInstanceUid())
                                && "pacs/st-a".equals(records.get(0).getDocumentPath())
                                && Long.valueOf(100L).equals(records.get(0).getJobId())));
    }

    @Test
    void transactionClaimLedgerWriteFailureDoesNotBlockCompletion() {
        // v3.68 证据批：台账补记失败只响亮告警不阻断——注册已 complete，
        // 验证面查不到认领记录会按缺行报失败（事件面可见），收口照常
        com.ykys.dicomparser.entity.Image image = new com.ykys.dicomparser.entity.Image();
        image.setSopInstanceUid("1.2.840.1");
        image.setDocumentPath("pacs/st-a");
        RegistrationPlan plan = new RegistrationPlan(new com.ykys.dicomparser.entity.Study(),
                Collections.singletonList(new com.ykys.dicomparser.entity.Series()),
                Collections.singletonList(image),
                1, 1, new StudyJobKey("xxx2", "incoming/pacs/st-a", 100L));
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(RegistrationResult.complete(1, 1, 1, 0,
                Collections.singletonList("1.2.840.1")));
        Mockito.doThrow(new RuntimeException("360 连接超时"))
                .when(ukClaimLedger).insertClaims(any());

        RegistrationExamResult result = service.process(job, profile);

        assertTrue(result.isCompleted());
        verify(statusWriter).transition(eq(job),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.REGISTERING),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.REGISTERED),
                any(), anyBoolean());
    }

    @Test
    void claimLostYieldsWithoutAnyFurtherWrite() {
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(completeResult());
        Mockito.doThrow(new ClaimLostException(StateTransitionResult.CLAIM_LOST, "job=100"))
                .when(statusWriter).transition(any(SyncJob.class), any(), any(), any(), anyBoolean());

        RegistrationExamResult result = service.process(job, profile);

        assertEquals(RegistrationExamResult.Type.CLAIM_LOST, result.getType());
        verify(verificationService, never()).verifyAsync(any(), any(), any(), any());
        verify(eventRepository, never()).record(anyLong(), anyString(), anyString(), anyString());
        verify(statusWriter, never()).keepAndExplain(any(SyncJob.class), anyString());
    }

    @Test
    void statusChangedByOthersYieldsConcurrentChange() {
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(completeResult());
        Mockito.doThrow(new ClaimLostException(StateTransitionResult.STATUS_CHANGED, "job=100"))
                .when(statusWriter).transition(any(SyncJob.class), any(), any(), any(), anyBoolean());

        RegistrationExamResult result = service.process(job, profile);

        assertEquals(RegistrationExamResult.Type.CONCURRENT_CHANGE, result.getType());
    }

    @Test
    void oracleContractViolationQuarantinesWithEvent() {
        // Oracle 确定性数据冲突（2026-09-10 审核 P1-5）：同 UID 多行/归属不符/
        // 路径契约冲突重试永无成功——终局 QUARANTINED 交人工裁决，
        // 与 PR-V6c 防御终局同边；瞬态异常仍走下方退避兜底
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenThrow(new ContractViolationException(
                "Study 插入行数异常: 期望 1 实际 2"));

        RegistrationExamResult result = service.process(job, profile);

        assertEquals(RegistrationExamResult.Type.BUSINESS_REJECTED, result.getType());
        verify(statusWriter).toTerminal(eq(job),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.REGISTERING),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.QUARANTINED),
                contains("Oracle 契约冲突"));
        verify(eventRepository).record(eq(100L), eq("xxx2"),
                eq(SyncEventTypes.JOB_STATE_CHANGED), anyString());
        // 终局即收口：不走等待兜底、不再上抛退避
        verify(statusWriter, never()).keepAndExplain(any(SyncJob.class), anyString());
    }

    @Test
    void pendingSweepPrependsDiscoveryRootWhenConfigured() {
        // countPending 谓词按相对端点根口径（与 image360 source_document_path 同源）：
        // 台账 root 相对发现根，discoveryRoot 非空时必须拼回缺失段——否则
        // not-exists 永真、每次注册完成都误转追加（2026-09-10 审核坐标割裂修复）
        profile = HospitalProfile.builder().hospitalCode("xxx2").domainId("dom")
                .discovery(HospitalProfile.DiscoverySettings.builder()
                        .ftpCode("FTP").discoveryRoot("pacs").build())
                .build();
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(completeResult());
        when(artifactRepository.countPending(100L, "pacs/incoming/pacs/st-a")).thenReturn(2);

        RegistrationExamResult result = service.process(job, profile);

        assertTrue(result.isCompleted());
        verify(artifactRepository).countPending(100L, "pacs/incoming/pacs/st-a");
        verify(jobRepository).compareAndSetStateUnclaimed(eq(100L), any(),
                eq(com.ykys.dicomparser.domain.model.SyncJobState.APPENDING), anyString());
    }

    @Test
    void unexpectedFailureKeepsRegisteringAndRethrows() {
        RegistrationPlan plan = plan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenThrow(new RuntimeException("Oracle 连接超时"));

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> service.process(job, profile));

        assertEquals("Oracle 连接超时", thrown.getMessage());
        verify(statusWriter).keepAndExplain(eq(job),
                Mockito.argThat(msg -> msg != null && msg.startsWith("注册异常，请联系运维 ")));
    }

    @Test
    void planBuildFailureWritesMessageAndPropagates() {
        // build 已挪入 try（F-07）：构建异常与 Oracle 段异常同一兜底口径，落等待
        // 消息后上抛、由分发层记录退避。原用例钉的"只读不写消息"与注释承诺的
        // "由退避承担"本就脱节——退避当时并不存在，现已补上
        when(planFactory.build(job, profile)).thenThrow(new RuntimeException("360 查询超时"));

        assertThrows(RuntimeException.class, () -> service.process(job, profile));

        verify(statusWriter).keepAndExplain(eq(job),
                Mockito.argThat(msg -> msg != null && msg.startsWith("注册异常，请联系运维 ")));
        verify(oracleTransaction, never()).register(any(RegistrationPlan.class));
    }

    // ==================== 夹具 ====================

    @Test
    void evidenceModeNeverCompletesAnOracleConflictOrMissingClaimPlan() {
        profile = profile.toBuilder().reuseExistingOracleRegistration(true).build();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan()));
        when(oracleTransaction.register(any())).thenThrow(new ContractViolationException("新增影像归属不明"));
        assertEquals(RegistrationExamResult.Type.BUSINESS_REJECTED, service.process(job, profile).getType());
        verify(statusWriter, never()).transition(any(), any(), any(), any(), anyBoolean());
        verify(jobRepository, never()).compareAndSetState(anyLong(), any(), any(), any(), any(), anyBoolean());

        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.readyNoOp("claimed"));
        assertEquals(RegistrationExamResult.Type.BUSINESS_REJECTED, service.process(job, profile).getType());
        verify(statusWriter, never()).transition(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void verifiedRegistrationCompletesOnlyAfterOracleAndStillVerifiesAndSweeps() {
        RegistrationPlan plan = evidencePlan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(RegistrationResult.complete(1, 1, 1, 1, Collections.singletonList("sop")));
        when(jobRepository.compareAndSetState(anyLong(), any(), any(), any(), any(), eq(true)))
                .thenReturn(StateTransitionResult.SUCCEEDED);
        assertTrue(service.process(job, profile).isCompleted());
        org.mockito.InOrder order = Mockito.inOrder(oracleTransaction, jobRepository, eventRepository);
        order.verify(oracleTransaction).register(plan);
        order.verify(jobRepository).compareAndSetState(eq(100L), any(), any(), eq("tok"), contains("已登记复用 1"), eq(true));
        order.verify(eventRepository).record(eq(100L), eq("xxx2"), eq(SyncEventTypes.REGISTRATION_EXISTING_REUSED),
                eq("outcome=completed reused=1 registered=1 filled=0"));
        assertEquals("REGISTERED", job.getState());
        verify(verificationService).verifyAsync(eq(job), eq(profile), eq(plan), anyString());
        verify(artifactRepository).countPending(100L, "incoming/pacs/st-a");
    }

    @Test
    void completionCommitFailureNeverClearsMemoryLeaseOrRunsVerification() {
        RegistrationPlan plan = evidencePlan();
        when(planFactory.build(job, profile)).thenReturn(PlanBuildResult.ready(plan));
        when(oracleTransaction.register(plan)).thenReturn(RegistrationResult.complete(1, 1, 1, 1, Collections.singletonList("sop")));
        when(jobRepository.compareAndSetState(anyLong(), any(), any(), any(), any(), eq(true)))
                .thenReturn(StateTransitionResult.SUCCEEDED);
        org.springframework.transaction.PlatformTransactionManager tx = Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        org.springframework.aop.framework.ProxyFactory proxy = new org.springframework.aop.framework.ProxyFactory(
                new VerifiedRegistrationCompletion(jobRepository, eventRepository, ukClaimLedger));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(tx,
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "verifiedCompletion", proxy.getProxy());
        Mockito.doThrow(new org.springframework.transaction.TransactionSystemException("commit failed")).when(tx).commit(any());
        assertThrows(org.springframework.transaction.TransactionSystemException.class, () -> service.process(job, profile));
        assertEquals("REGISTERING", job.getState()); assertEquals("tok", job.getClaimToken());
        verify(verificationService, never()).verifyAsync(any(), any(), any(), any());
    }

    private RegistrationPlan evidencePlan() {
        com.ykys.dicomparser.entity.Image image = new com.ykys.dicomparser.entity.Image();
        image.setSopInstanceUid("sop"); image.setDocumentPath("path");
        return new RegistrationPlan(new com.ykys.dicomparser.entity.Study(),
                Collections.singletonList(new com.ykys.dicomparser.entity.Series()), Collections.singletonList(image),
                1, 1, new StudyJobKey("xxx2", "incoming/pacs/st-a", 100L), null,
                Collections.emptyMap(), Collections.emptyMap(), Collections.emptySet(), true);
    }

    private RegistrationResult completeResult() {
        return RegistrationResult.complete(2, 2, 2, 2);
    }

    private RegistrationPlan plan() {
        return new RegistrationPlan(new com.ykys.dicomparser.entity.Study(),
                Collections.singletonList(new com.ykys.dicomparser.entity.Series()),
                Collections.singletonList(new com.ykys.dicomparser.entity.Image()),
                2, 2, new StudyJobKey("xxx2", "incoming/pacs/st-a", 100L));
    }

    private SyncJob registeringJob() {
        SyncJob job = new SyncJob();
        job.setId(100L);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot("incoming/pacs/st-a");
        job.setState("REGISTERING");
        job.setClaimToken("tok");
        return job;
    }
}
