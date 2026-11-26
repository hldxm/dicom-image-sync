package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.domain.model.ClaimLostException;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.MessageUpdateResult;
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 台账状态写入器（代码设计 6.2 / 8.2）：CAS 结果四分类只放行
 * SUCCEEDED/ALREADY_SAME，其余抛 ClaimLostException（停写不补偿）；
 * keepAndExplain 同消息不写放大 + 0 行有限重试；计数递增回填内存快照。
 */
class LedgerStatusWriterTest {

    private SyncJobRepository repository;
    private LedgerStatusWriter writer;
    private SyncJob job;

    @BeforeEach
    void setUp() {
        repository = mock(SyncJobRepository.class);
        writer = new LedgerStatusWriter(repository);
        job = new SyncJob();
        job.setId(7L);
        job.setHospitalCode("xxx3");
        job.setRemoteStudyRoot("2026/0101/A");
        job.setState("OBSERVING");
        job.setClaimToken("token-1");
        job.setMessage("旧消息");
    }

    @Test
    void keepAndExplainWritesOnlyWhenMessageDiffers() {
        when(repository.updateMessageIfChanged(7L, SyncJobState.OBSERVING, "旧消息", "新消息"))
                .thenReturn(MessageUpdateResult.UPDATED);

        writer.keepAndExplain(job, "新消息");

        assertEquals("新消息", job.getMessage());
        verify(repository).updateMessageIfChanged(7L, SyncJobState.OBSERVING, "旧消息", "新消息");
    }

    @Test
    void keepAndExplainRetriesOnceWhenNotApplied() {
        when(repository.updateMessageIfChanged(7L, SyncJobState.OBSERVING, "旧消息", "新消息"))
                .thenReturn(MessageUpdateResult.UPDATE_NOT_APPLIED);
        when(repository.updateMessageIfChanged(7L, SyncJobState.OBSERVING, null, "新消息"))
                .thenReturn(MessageUpdateResult.UPDATED);

        writer.keepAndExplain(job, "新消息");

        verify(repository).updateMessageIfChanged(eq(7L), eq(SyncJobState.OBSERVING),
                isNull(), eq("新消息"));
    }

    @Test
    void transitionSuccessSyncsInMemoryView() {
        when(repository.compareAndSetState(7L, SyncJobState.OBSERVING, SyncJobState.READY,
                "token-1", "静默达标", false))
                .thenReturn(StateTransitionResult.SUCCEEDED);

        writer.transition(job, SyncJobState.OBSERVING, SyncJobState.READY, "静默达标", false);

        assertEquals("READY", job.getState());
        assertEquals("静默达标", job.getMessage());
        assertEquals("token-1", job.getClaimToken());
    }

    @Test
    void transitionWithClaimClearDropsTokenInView() {
        when(repository.compareAndSetState(7L, SyncJobState.STAGED, SyncJobState.PARSED,
                "token-1", null, true))
                .thenReturn(StateTransitionResult.SUCCEEDED);

        writer.transition(job, SyncJobState.STAGED, SyncJobState.PARSED, null, true);

        assertEquals("PARSED", job.getState());
        assertNull(job.getClaimToken());
        assertNull(job.getClaimExpiresAt());
    }

    @Test
    void alreadySameIsIdempotentSuccess() {
        when(repository.compareAndSetState(any(Long.class), any(SyncJobState.class),
                any(SyncJobState.class), any(String.class), any(String.class), eq(true)))
                .thenReturn(StateTransitionResult.ALREADY_SAME);

        writer.toTerminal(job, SyncJobState.OBSERVING, SyncJobState.EMPTY_SOURCE, "源空");

        assertEquals("EMPTY_SOURCE", job.getState());
        assertNull(job.getClaimToken());
    }

    @Test
    void claimLostStopsWriting() {
        when(repository.compareAndSetState(any(Long.class), any(SyncJobState.class),
                any(SyncJobState.class), any(String.class), any(String.class), eq(true)))
                .thenReturn(StateTransitionResult.CLAIM_LOST);

        assertThrows(ClaimLostException.class,
                () -> writer.toTerminal(job, SyncJobState.OBSERVING,
                        SyncJobState.EMPTY_SOURCE, "源空"));
    }

    @Test
    void statusChangedAlsoStopsWriting() {
        // 状态被人工/其他路径流转：与令牌丢失同处置——停写放弃本轮
        when(repository.compareAndSetState(any(Long.class), any(SyncJobState.class),
                any(SyncJobState.class), any(String.class), any(String.class), eq(false)))
                .thenReturn(StateTransitionResult.STATUS_CHANGED);

        assertThrows(ClaimLostException.class,
                () -> writer.transition(job, SyncJobState.OBSERVING,
                        SyncJobState.READY, null, false));
    }

    @Test
    void incrementCounterReturnsNextValueAndWritesBack() {
        job.setFtpFailureCount(5);
        when(repository.incrementJobCounter(7L, "token-1", JobCounter.FTP_FAILURE))
                .thenReturn(true);

        assertEquals(6, writer.incrementCounter(job, JobCounter.FTP_FAILURE));
        assertEquals(Integer.valueOf(6), job.getFtpFailureCount());
    }

    @Test
    void incrementCounterWithoutTokenBackfillFences() {
        when(repository.incrementJobCounter(7L, "token-1", JobCounter.EMPTY_OBSERVATION))
                .thenReturn(false);

        assertThrows(ClaimLostException.class,
                () -> writer.incrementCounter(job, JobCounter.EMPTY_OBSERVATION));
    }

    @Test
    void clearCounterResetsInView() {
        job.setEmptyObservationCount(4);
        when(repository.clearJobCounter(7L, "token-1", JobCounter.EMPTY_OBSERVATION))
                .thenReturn(true);

        writer.clearCounter(job, JobCounter.EMPTY_OBSERVATION);

        assertEquals(Integer.valueOf(0), job.getEmptyObservationCount());
        verify(repository, never()).incrementJobCounter(any(Long.class), any(String.class),
                any(JobCounter.class));
    }

    @Test
    void recordSourceMissingObservationSameFingerprintIncrements() {
        job.setSourceMissingCount(2);
        job.setSourceMissingFingerprint("fp-a");
        when(repository.recordSourceMissingObservation(7L, "token-1", 3, "fp-a"))
                .thenReturn(true);

        assertEquals(3, writer.recordSourceMissingObservation(job, "fp-a"));

        assertEquals(Integer.valueOf(3), job.getSourceMissingCount());
        assertEquals("fp-a", job.getSourceMissingFingerprint());
    }

    @Test
    void recordSourceMissingObservationNewFingerprintResetsToOne() {
        // 审 F2：缺失集合轮换（A 两轮后 B 首缺）——指纹变化即证据对象更换，
        // 计数保守重置为 1，不跨集合继承
        job.setSourceMissingCount(2);
        job.setSourceMissingFingerprint("fp-a");
        when(repository.recordSourceMissingObservation(7L, "token-1", 1, "fp-b"))
                .thenReturn(true);

        assertEquals(1, writer.recordSourceMissingObservation(job, "fp-b"));

        assertEquals(Integer.valueOf(1), job.getSourceMissingCount());
        assertEquals("fp-b", job.getSourceMissingFingerprint());
    }

    @Test
    void recordSourceMissingObservationFirstRoundStartsAtOne() {
        // 重启/复活后无计数无指纹：首观察即 1
        when(repository.recordSourceMissingObservation(7L, "token-1", 1, "fp-a"))
                .thenReturn(true);

        assertEquals(1, writer.recordSourceMissingObservation(job, "fp-a"));
    }

    @Test
    void recordSourceMissingObservationWithoutTokenBackfillFences() {
        when(repository.recordSourceMissingObservation(any(Long.class), any(String.class),
                org.mockito.ArgumentMatchers.anyInt(), any(String.class)))
                .thenReturn(false);

        assertThrows(ClaimLostException.class,
                () -> writer.recordSourceMissingObservation(job, "fp-a"));
    }

    @Test
    void clearSourceMissingCounterAlsoClearsFingerprintInView() {
        // 集合证据随计数一并清：残留指纹会让清零后的新缺失集合被误判"轮换"
        job.setSourceMissingCount(3);
        job.setSourceMissingFingerprint("fp-a");
        when(repository.clearJobCounter(7L, "token-1", JobCounter.SOURCE_MISSING))
                .thenReturn(true);

        writer.clearCounter(job, JobCounter.SOURCE_MISSING);

        assertEquals(Integer.valueOf(0), job.getSourceMissingCount());
        assertNull(job.getSourceMissingFingerprint());
    }
}
