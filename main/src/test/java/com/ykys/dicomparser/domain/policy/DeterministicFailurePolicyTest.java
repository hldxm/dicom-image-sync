package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.ProcessingFailure;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.model.UnparseableKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 确定性失败投影（代码设计 6.2 / 9.2）：-22 只认 BLANK_SOP_UID，告警阈值判定 */
class DeterministicFailurePolicyTest {

    private SyncRetryProperties retry;
    private DeterministicFailurePolicy policy;

    @BeforeEach
    void setUp() {
        retry = new SyncRetryProperties();
        policy = new DeterministicFailurePolicy(retry);
    }

    @Test
    void blankSopUidProjectsNegative22() {
        List<StagedFileResult> staged = new ArrayList<StagedFileResult>();
        staged.add(failed(ProcessingFailure.Kind.TRANSFER_FAILED));
        staged.add(failed(ProcessingFailure.Kind.BLANK_SOP_UID));
        OptionalInt negative = policy.projectConfirmedExistingStatus(staged);
        assertTrue(negative.isPresent());
        assertEquals(-22, negative.getAsInt());
    }

    @Test
    void otherFailuresDoNotProject() {
        List<StagedFileResult> staged = new ArrayList<StagedFileResult>();
        staged.add(failed(ProcessingFailure.Kind.PARSE_FAILED));
        staged.add(failed(ProcessingFailure.Kind.DETERMINISTIC_INVALID));
        staged.add(failed(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT));
        assertFalse(policy.projectConfirmedExistingStatus(staged).isPresent());
        assertFalse(policy.projectConfirmedExistingStatus(null).isPresent());
        assertFalse(policy.projectConfirmedExistingStatus(
                new ArrayList<StagedFileResult>()).isPresent());
    }

    @Test
    void alertThresholdFromRetryConfig() {
        retry.setDeterministicFailureAlertAfter(3);
        assertFalse(policy.shouldAlert(2));
        assertTrue(policy.shouldAlert(3));
        assertTrue(policy.shouldAlert(10));
    }

    @Test
    void classifyConfirmedMapsDeterministicKindsToUnparseable() {
        List<StagedFileResult> blankSop = new ArrayList<StagedFileResult>();
        blankSop.add(failed(ProcessingFailure.Kind.BLANK_SOP_UID));
        assertEquals(UnparseableKind.SOP_EMPTY, policy.classifyConfirmed(blankSop));

        List<StagedFileResult> invalidSeries = new ArrayList<StagedFileResult>();
        invalidSeries.add(failed(ProcessingFailure.Kind.SERIES_UID_INVALID));
        assertEquals(UnparseableKind.SERIES_UID_INVALID, policy.classifyConfirmed(invalidSeries));

        List<StagedFileResult> corrupt = new ArrayList<StagedFileResult>();
        corrupt.add(failed(ProcessingFailure.Kind.DETERMINISTIC_INVALID));
        assertEquals(UnparseableKind.CORRUPT, policy.classifyConfirmed(corrupt));
    }

    @Test
    void classifyConfirmedKeepsNonTerminalFailuresRetrying() {
        List<StagedFileResult> staged = new ArrayList<StagedFileResult>();
        staged.add(failed(ProcessingFailure.Kind.TRANSFER_FAILED));
        staged.add(failed(ProcessingFailure.Kind.PARSE_FAILED));
        staged.add(failed(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT));
        assertNull(policy.classifyConfirmed(staged));
        assertNull(policy.classifyConfirmed(null));
        assertNull(policy.classifyConfirmed(new ArrayList<StagedFileResult>()));
    }

    @Test
    void shouldQuarantineTripsAtConfiguredThreshold() {
        // PR-V6c（测试集 D 族）：连续确定性失败达到阈值须转 QUARANTINED——
        // 内容级失败重试永无成功，只退避会 TRANSFERRING↔READY 无限振荡
        assertFalse(policy.shouldQuarantine(4), "阈值前保持退避重试");
        assertTrue(policy.shouldQuarantine(5), "缺省阈值 5：到达即人工裁决");
        assertTrue(policy.shouldQuarantine(35), "远超阈值（D05 实测 35 次）更须终局");
    }

    private StagedFileResult failed(ProcessingFailure.Kind kind) {
        return new StagedFileResult(
                new RemoteFileSnapshot(new RemoteFileKey("ftp", "a/1.dcm"),
                        new TreeSet<String>(), "/a", 1L, null, null, false),
                FileCategory.STANDARD_DICOM, true, true, null, null, 0L, null, null, null,
                new ProcessingFailure(kind, "d"),
                new com.ykys.dicomparser.domain.model.ParsedSeriesMetadata("1.9", "FTP"));
    }
}
