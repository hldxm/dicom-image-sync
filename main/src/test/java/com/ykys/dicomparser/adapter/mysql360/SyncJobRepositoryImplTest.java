package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.MessageUpdateResult;
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.StudyUidBindResult;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.policy.LedgerTransitionPolicy;
import com.ykys.dicomparser.dto.SyncJobStateDTO;
import com.ykys.dicomparser.mapper.SyncJobMapper;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 代码设计 8.2/9.1 台账仓储语义：领取换令牌、CAS 0 行四分类、
 * 同态接管与心跳、首绑 Study UID、消息写放大防护。
 */
class SyncJobRepositoryImplTest {

    private static final Instant NOW = Instant.parse("2026-08-28T10:00:00Z");

    private SyncJobMapper mapper;
    private SyncJobRepositoryImpl repository;

    @BeforeEach
    void setUp() {
        mapper = Mockito.mock(SyncJobMapper.class);
        repository = new SyncJobRepositoryImpl(mapper, new LedgerTransitionPolicy(),
                Clock.fixed(NOW, ZoneId.systemDefault()));
    }

    // ==================== selectKnownRoots ====================

    @Test
    void selectKnownRootsEscapesLikeWildcardsInPrefix() {
        repository.selectKnownRoots("xxx11", "20241111_1/");

        // `_` 字面量必须转义：未转义会按通配符把未知目录误当已知（防漏不变量被绕过）
        Mockito.verify(mapper).selectKnownRoots("xxx11", "20241111\\_1/");
    }

    @Test
    void selectKnownRootsPassesPlainPrefixUntouched() {
        repository.selectKnownRoots("xxx1", "CC/2026/9/");

        Mockito.verify(mapper).selectKnownRoots("xxx1", "CC/2026/9/");
    }

    // ==================== findByHospitalRoots（扫描批查配对，外审 SIX-1 收口） ====================

    @Test
    void rootPairsComposeRequestedRootToEntityById() {
        // 配对组合语义：selectRootJobPairs 在 SQL 侧完成请求根→行的等值配对
        // （含 ci 等值类——大小写/重音/尾随空格等价命中），仓储按 id 桥接实体。
        // 多个请求键命中同一行各自成键（点查时代行为），实体保留库内拼写
        SyncJob row = new SyncJob();
        row.setId(7L);
        row.setHospitalCode("xxx12");
        row.setRemoteStudyRoot("StudyA");
        row.setState("REGISTERED");
        when(mapper.selectRootJobPairs(eq("xxx12"), anyList()))
                .thenReturn(Arrays.asList(pair("studya", 7L), pair("STUDYA", 7L)));
        when(mapper.selectByHospitalRoots(eq("xxx12"), anyList()))
                .thenReturn(Collections.singletonList(row));

        Map<String, SyncJob> byRoot =
                repository.findByHospitalRoots("xxx12", Arrays.asList("studya", "STUDYA"));

        assertEquals(2, byRoot.size());
        assertTrue(byRoot.get("studya") == row && byRoot.get("STUDYA") == row,
                "多请求键各自成键、桥接同一实体");
        assertEquals("StudyA", byRoot.get("studya").getRemoteStudyRoot(),
                "实体保留库内拼写，键=请求拼写");
    }

    @Test
    void allUnknownChunkSkipsEntityQuery() {
        // 配对空（全未知块=首扫常态）：不发实体查询，返回空 Map——
        // 首扫块只付一次窄列配对查询的成本
        when(mapper.selectRootJobPairs(eq("xxx12"), anyList()))
                .thenReturn(Collections.emptyList());

        Map<String, SyncJob> byRoot = repository.findByHospitalRoots("xxx12",
                Collections.singletonList("S-new"));

        assertTrue(byRoot.isEmpty());
        Mockito.verify(mapper, never()).selectByHospitalRoots(anyString(), anyList());
    }

    @Test
    void rootsAreShardedInBatchesOfFiveHundred() {
        // 1001 根 → 三次配对查询（500/500/1），分片与既有 selectByHospitalRoots 同界
        when(mapper.selectRootJobPairs(eq("xxx12"), anyList()))
                .thenReturn(Collections.emptyList());
        List<String> roots = new ArrayList<String>();
        for (int i = 0; i < 1001; i++) {
            roots.add("R" + i);
        }

        repository.findByHospitalRoots("xxx12", roots);

        Mockito.verify(mapper).selectRootJobPairs(eq("xxx12"),
                eq(roots.subList(0, 500)));
        Mockito.verify(mapper).selectRootJobPairs(eq("xxx12"),
                eq(roots.subList(500, 1000)));
        Mockito.verify(mapper).selectRootJobPairs(eq("xxx12"),
                eq(roots.subList(1000, 1001)));
        Mockito.verify(mapper, Mockito.times(3)).selectRootJobPairs(eq("xxx12"), anyList());
    }

    @Test
    void pairWithoutEntityRowIsDroppedDefensively() {
        // 两条语句间行被删（单写者下不可达的防御位）：配对悬空时不建键——
        // 未知键方向处理（下一轮 insertDiscovered 幂等），不抛半配对状态
        when(mapper.selectRootJobPairs(eq("xxx12"), anyList()))
                .thenReturn(Collections.singletonList(pair("S1", 7L)));
        when(mapper.selectByHospitalRoots(eq("xxx12"), anyList()))
                .thenReturn(Collections.emptyList());

        Map<String, SyncJob> byRoot = repository.findByHospitalRoots("xxx12",
                Collections.singletonList("S1"));

        assertFalse(byRoot.containsKey("S1"), "实体缺席的配对不建键（防御性保守）");
    }

    private static com.ykys.dicomparser.dto.SyncJobRootPairDTO pair(
            String requestedRoot, Long jobId) {
        com.ykys.dicomparser.dto.SyncJobRootPairDTO dto =
                new com.ykys.dicomparser.dto.SyncJobRootPairDTO();
        dto.setRequestedRoot(requestedRoot);
        dto.setJobId(jobId);
        return dto;
    }

    // ==================== tryClaim ====================

    @Test
    void tryClaimRotatesTokenAndMovesState() {
        when(mapper.tryClaim(eq(7L), eq("READY"), eq("TRANSFERRING"),
                anyString(), any(LocalDateTime.class))).thenReturn(1);

        Optional<SyncJobRepository.ClaimReceipt> receipt =
                repository.tryClaim(7L, SyncJobState.READY, SyncJobState.TRANSFERRING,
                        Duration.ofMinutes(10));

        assertTrue(receipt.isPresent());
        assertTrue(receipt.get().getClaimToken() != null
                && !receipt.get().getClaimToken().isEmpty());
        assertEquals(LocalDateTime.ofInstant(NOW.plus(Duration.ofMinutes(10)),
                ZoneId.systemDefault()), receipt.get().getClaimExpiresAt());
    }

    @Test
    void tryClaimZeroRowsReturnsEmpty() {
        when(mapper.tryClaim(anyLong(), anyString(), anyString(),
                anyString(), any())).thenReturn(0);
        assertFalse(repository.tryClaim(7L, SyncJobState.READY, SyncJobState.TRANSFERRING,
                Duration.ofMinutes(10)).isPresent());
    }

    @Test
    void tryClaimRejectsSameStateAndIllegalEdge() {
        assertThrows(ContractViolationException.class,
                () -> repository.tryClaim(7L, SyncJobState.OBSERVING, SyncJobState.OBSERVING,
                        Duration.ofMinutes(10)),
                "同态必须走 acquireLease");
        assertThrows(ContractViolationException.class,
                () -> repository.tryClaim(7L, SyncJobState.REGISTERED, SyncJobState.TRANSFERRING,
                        Duration.ofMinutes(10)),
                "REGISTERED 无此转移边");
        verify(mapper, never()).tryClaim(anyLong(), anyString(), anyString(),
                anyString(), any());
    }

    // ==================== acquireLease / renew / release ====================

    @Test
    void acquireLeaseOnlyForParkedWorkStates() {
        when(mapper.acquireLease(eq(7L), eq("APPENDING"), anyString(),
                any(LocalDateTime.class))).thenReturn(1);
        assertTrue(repository.acquireLease(7L, SyncJobState.APPENDING,
                Duration.ofMinutes(10)).isPresent());

        assertThrows(ContractViolationException.class,
                () -> repository.acquireLease(7L, SyncJobState.READY, Duration.ofMinutes(10)),
                "READY 的领取是移动式（READY→TRANSFERRING），不允许同态接管");
        assertThrows(ContractViolationException.class,
                () -> repository.acquireLease(7L, SyncJobState.REGISTERED, Duration.ofMinutes(10)),
                "REGISTERED 无工作领取");
    }

    @Test
    void renewLeaseRequiresHeldToken() {
        when(mapper.renewLease(eq(7L), eq("TRANSFERRING"), eq("tok"),
                any(LocalDateTime.class))).thenReturn(1);
        assertTrue(repository.renewLease(7L, SyncJobState.TRANSFERRING, "tok",
                Duration.ofMinutes(5)));

        when(mapper.renewLease(anyLong(), anyString(), anyString(), any())).thenReturn(0);
        assertFalse(repository.renewLease(7L, SyncJobState.TRANSFERRING, "stale",
                Duration.ofMinutes(5)), "令牌被接管后续期失败=停写信号");

        assertThrows(ContractViolationException.class,
                () -> repository.renewLease(7L, SyncJobState.TRANSFERRING, null,
                        Duration.ofMinutes(5)));
    }

    @Test
    void releaseLeasePassesStateAndTokenGuards() {
        when(mapper.releaseLease(7L, "OBSERVING", "tok")).thenReturn(1);
        assertTrue(repository.releaseLease(7L, SyncJobState.OBSERVING, "tok"));
        when(mapper.releaseLease(anyLong(), anyString(), anyString())).thenReturn(0);
        assertFalse(repository.releaseLease(7L, SyncJobState.OBSERVING, "other"));
    }

    // ==================== compareAndSetState 0 行四分类 ====================

    @Test
    void casSuccess() {
        when(mapper.compareAndSetState(7L, "STAGED", "PARSED", "tok", "", false))
                .thenReturn(1);
        assertEquals(StateTransitionResult.SUCCEEDED,
                repository.compareAndSetState(7L, SyncJobState.STAGED, SyncJobState.PARSED,
                        "tok", null, false));
    }

    @Test
    void casZeroRowsCurrentIsTargetMeansIdempotentHit() {
        when(mapper.compareAndSetState(anyLong(), anyString(), anyString(), anyString(),
                anyString(), anyBoolean())).thenReturn(0);
        SyncJobStateDTO dto = new SyncJobStateDTO();
        dto.setState("REGISTERED");
        when(mapper.selectState(7L)).thenReturn(dto);

        assertEquals(StateTransitionResult.ALREADY_SAME,
                repository.compareAndSetState(7L, SyncJobState.REGISTERING,
                        SyncJobState.REGISTERED, "tok", "", true),
                "Oracle 已提交、台账已转移的重放：幂等命中（7.5）");
    }

    @Test
    void casZeroRowsStateUnchangedMeansClaimLost() {
        when(mapper.compareAndSetState(anyLong(), anyString(), anyString(), anyString(),
                anyString(), anyBoolean())).thenReturn(0);
        SyncJobStateDTO dto = new SyncJobStateDTO();
        dto.setState("REGISTERING");
        when(mapper.selectState(7L)).thenReturn(dto);

        assertEquals(StateTransitionResult.CLAIM_LOST,
                repository.compareAndSetState(7L, SyncJobState.REGISTERING,
                        SyncJobState.REGISTERED, "stale", "", true),
                "状态没变但令牌不匹配：租约过期被接管（fencing）");
    }

    @Test
    void casZeroRowsOtherStateMeansStatusChanged() {
        when(mapper.compareAndSetState(anyLong(), anyString(), anyString(), anyString(),
                anyString(), anyBoolean())).thenReturn(0);
        SyncJobStateDTO dto = new SyncJobStateDTO();
        dto.setState("PARSED");
        when(mapper.selectState(7L)).thenReturn(dto);

        assertEquals(StateTransitionResult.STATUS_CHANGED,
                repository.compareAndSetState(7L, SyncJobState.REGISTERING,
                        SyncJobState.REGISTERED, "tok", "", true));
    }

    @Test
    void casZeroRowsMissingRowMeansNotFound() {
        when(mapper.compareAndSetState(anyLong(), anyString(), anyString(), anyString(),
                anyString(), anyBoolean())).thenReturn(0);
        when(mapper.selectState(7L)).thenReturn(null);
        assertEquals(StateTransitionResult.NOT_FOUND,
                repository.compareAndSetState(7L, SyncJobState.REGISTERING,
                        SyncJobState.REGISTERED, "tok", "", true));
    }

    @Test
    void casRejectsSameStateAndIllegalEdge() {
        assertThrows(ContractViolationException.class,
                () -> repository.compareAndSetState(7L, SyncJobState.PARSED,
                        SyncJobState.PARSED, "tok", "", false));
        assertThrows(ContractViolationException.class,
                () -> repository.compareAndSetState(7L, SyncJobState.DISCOVERED,
                        SyncJobState.REGISTERED, "tok", "", false));
    }

    // ==================== updateMessageIfChanged ====================

    @Test
    void sameMessageSkipsUpdate() {
        assertEquals(MessageUpdateResult.ALREADY_SAME,
                repository.updateMessageIfChanged(7L, SyncJobState.OBSERVING,
                        "源端文件仍在变化，等待重试", " 源端文件仍在变化，等待重试 "),
                "内存同消息（含首尾空白）不发 UPDATE");
        verify(mapper, never()).updateMessageIfChanged(anyLong(), anyString(), anyString());
    }

    @Test
    void messageZeroRowsReclassified() {
        when(mapper.updateMessageIfChanged(7L, "OBSERVING", "新消息")).thenReturn(0);
        SyncJobStateDTO changed = new SyncJobStateDTO();
        changed.setState("READY");
        when(mapper.selectState(7L)).thenReturn(changed);
        assertEquals(MessageUpdateResult.STATUS_CHANGED,
                repository.updateMessageIfChanged(7L, SyncJobState.OBSERVING, "旧", "新消息"));

        // 状态未变但驱动零报告（changed/matched rows 语义差异）：重查消息判 ALREADY_SAME
        SyncJobStateDTO same = new SyncJobStateDTO();
        same.setState("OBSERVING");
        when(mapper.selectState(7L)).thenReturn(same);
        SyncJob job = new SyncJob();
        job.setState("OBSERVING");
        job.setMessage("新消息");
        when(mapper.selectById(7L)).thenReturn(job);
        assertEquals(MessageUpdateResult.ALREADY_SAME,
                repository.updateMessageIfChanged(7L, SyncJobState.OBSERVING, "旧", "新消息"));
    }

    // ==================== reviveTerminal / bindStudyUid ====================

    @Test
    void reviveOnlyFromTerminalStates() {
        when(mapper.reviveTerminal(7L, "FTP_BLOCKED", "FTP恢复可达")).thenReturn(1);
        assertTrue(repository.reviveTerminal(7L, SyncJobState.FTP_BLOCKED, "FTP恢复可达"));

        assertThrows(ContractViolationException.class,
                () -> repository.reviveTerminal(7L, SyncJobState.PARSED, "x"),
                "非终态没有复活语义");
    }

    @Test
    void bindStudyUidFirstWriteWins() {
        when(mapper.bindStudyUidIfAbsent(7L, "1.2.840")).thenReturn(1);
        assertEquals(StudyUidBindResult.BOUND, repository.bindStudyUid(7L, "1.2.840"));

        when(mapper.bindStudyUidIfAbsent(7L, "1.2.999")).thenReturn(0);
        when(mapper.selectStudyUid(7L)).thenReturn("1.2.999");
        assertEquals(StudyUidBindResult.ALREADY_PRESENT,
                repository.bindStudyUid(7L, "1.2.999"));

        when(mapper.bindStudyUidIfAbsent(7L, "1.2.111")).thenReturn(0);
        when(mapper.selectStudyUid(7L)).thenReturn("1.2.840");
        assertEquals(StudyUidBindResult.CONFLICT,
                repository.bindStudyUid(7L, "1.2.111"),
                "已有不同 UID = 目录归属冲突证据");

        assertThrows(ContractViolationException.class,
                () -> repository.bindStudyUid(7L, " "));
    }

    @Test
    void bindStudyUidMissingRow() {
        when(mapper.bindStudyUidIfAbsent(7L, "1.2.3")).thenReturn(0);
        when(mapper.selectStudyUid(7L)).thenReturn(null);
        when(mapper.selectState(7L)).thenReturn(null);
        assertEquals(StudyUidBindResult.NOT_FOUND, repository.bindStudyUid(7L, "1.2.3"));
    }

    @Test
    void bindStudyUidCrossJobConflictByUniqueKey() {
        // uk_hospital_study_uid 挡下同院另一目录的同 UID 绑定（PR-V6a §21 #26）：
        // 数据库级原子裁决，无需也不回落 selectStudyUid
        when(mapper.bindStudyUidIfAbsent(7L, "1.2.840"))
                .thenThrow(new DuplicateKeyException("uk_hospital_study_uid"));
        assertEquals(StudyUidBindResult.CROSS_JOB_CONFLICT,
                repository.bindStudyUid(7L, "1.2.840"));
        Mockito.verify(mapper, never()).selectStudyUid(anyLong());
    }

    @Test
    void bindStudyUidCrossJobConflictByParentException() {
        // 异常翻译形态漂移：1062 经 SQLExceptionSubclassTranslator 只翻到父类
        // DataIntegrityViolationException（D15-0002 实证形态），同样必须收敛到
        // CROSS_JOB_CONFLICT，不允许逃逸成"处理异常"热循环
        when(mapper.bindStudyUidIfAbsent(7L, "1.2.840"))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException(
                        "uk_hospital_study_uid"));
        assertEquals(StudyUidBindResult.CROSS_JOB_CONFLICT,
                repository.bindStudyUid(7L, "1.2.840"));
        Mockito.verify(mapper, never()).selectStudyUid(anyLong());
    }

    @Test
    void insertDiscoveredRaceFallsBackToExistingRow() {
        // uk_hospital_root 竞态兜底（同院单扫描者守卫之外）：目录已在账，返回既有 id
        when(mapper.insertDiscovered(any(SyncJob.class)))
                .thenThrow(new DuplicateKeyException("uk_hospital_root"));
        when(mapper.selectIdByHospitalRoot("H1", "S1")).thenReturn(42L);
        assertEquals(Long.valueOf(42L), repository.insertDiscovered("H1", "S1"));
    }

    @Test
    void insertDiscoveredParentExceptionStillFallsBackWhenRowExists() {
        // 形态漂移（D15-0002 同因）：1062 只翻到父类时竞态兜底必须同样生效
        when(mapper.insertDiscovered(any(SyncJob.class)))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException(
                        "uk_hospital_root"));
        when(mapper.selectIdByHospitalRoot("H1", "S1")).thenReturn(42L);
        assertEquals(Long.valueOf(42L), repository.insertDiscovered("H1", "S1"));
    }

    @Test
    void insertDiscoveredRethrowsWhenNoExistingRow() {
        // 非竞态的完整性违例（如路径超长）：回查无行时不吞，原样抛出交上层定性
        when(mapper.insertDiscovered(any(SyncJob.class)))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException(
                        "Data too long for column 'remote_study_root'"));
        when(mapper.selectIdByHospitalRoot("H1", "S1")).thenReturn(null);
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> repository.insertDiscovered("H1", "S1"));
    }

    // ==================== selectClaimable ====================

    @Test
    void selectClaimableRequiresStates() {
        assertThrows(ContractViolationException.class,
                () -> repository.selectClaimable("H1", java.util.Collections.emptyList(), 10));
        repository.selectClaimable(null, java.util.Arrays.asList(
                SyncJobState.OBSERVING, SyncJobState.READY), 10);
        verify(mapper).selectClaimable(eq((String) null), anyList(), eq(10));
        repository.selectClaimable("H1",
                java.util.Arrays.asList(SyncJobState.PARSED), 5);
        verify(mapper).selectClaimable(eq("H1"), anyList(), eq(5));
    }

    // ==================== 检查级元数据（4.7，PR-V4）====================

    @Test
    void updateStudyMetadataRequiresTokenAndDelegates() {
        com.ykys.dicomparser.domain.model.ParsedStudyMetadata study =
                new com.ykys.dicomparser.domain.model.ParsedStudyMetadata(
                        "P-1", null, null, null, null, null, null, null, null, null, null);
        when(mapper.updateStudyMetadata(eq(7L), eq("tok"), any())).thenReturn(1);
        assertTrue(repository.updateStudyMetadata(7L, "tok", study));
        assertThrows(ContractViolationException.class,
                () -> repository.updateStudyMetadata(7L, null, study),
                "无令牌写入是违约，不是静默失败");
        assertThrows(ContractViolationException.class,
                () -> repository.updateStudyMetadata(7L, "", study));
    }

    @Test
    void updateStudyMetadataZeroRowsMeansFenced() {
        when(mapper.updateStudyMetadata(eq(7L), eq("tok"), any())).thenReturn(0);
        assertFalse(repository.updateStudyMetadata(7L, "tok",
                new com.ykys.dicomparser.domain.model.ParsedStudyMetadata(
                        "P-1", null, null, null, null, null, null, null, null, null, null)),
                "0 行=令牌被接管，调用方按 fencing 整体回滚");
    }

    @Test
    void updateStudyMetadataNullStudyIsNoOpSuccess() {
        assertTrue(repository.updateStudyMetadata(7L, "tok", null),
                "纯附件批无检查级载荷：不算失败，事务照常推进");
        verify(mapper, never()).updateStudyMetadata(anyLong(), anyString(), any());
    }

    // ==================== 可领性镜像（领取窗饿死根治批） ====================

    @Test
    void markNextEligibleConvertsInstantWithClockZone() {
        repository.markNextEligible(9L, NOW.plusSeconds(600));

        // Instant 按注入 clock 的 zone 落 DATETIME(3)——与租约到期同一换算口径
        verify(mapper).markNextEligible(9L, LocalDateTime.ofInstant(
                NOW.plusSeconds(600), ZoneId.systemDefault()));
    }

    @Test
    void markNextEligibleToleratesNullArguments() {
        repository.markNextEligible(null, NOW);
        repository.markNextEligible(9L, null);
        verify(mapper, never()).markNextEligible(anyLong(), any());
    }

    @Test
    void clearNextEligibilityDelegatesAndToleratesNull() {
        repository.clearNextEligibility(9L);
        verify(mapper).clearNextEligible(9L);
        repository.clearNextEligibility(null);
        verify(mapper, Mockito.times(1)).clearNextEligible(anyLong());
    }
}
