package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.testsupport.TestSnapshots;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 16.1 BatchStabilityPolicyTest：
 * 增加、删除、改名、大小变化、mtime 缺失、顺序不同。
 */
class BatchStabilityPolicyTest {

    private static final StudyJobKey KEY = new StudyJobKey("d1", "st/a", 1L);
    private static final Instant T0 = Instant.parse("2026-08-25T02:00:00Z");
    private static final Instant T1 = Instant.parse("2026-08-25T02:10:00Z");

    private final BatchStabilityPolicy policy = new BatchStabilityPolicy();

    @Test
    void identicalSnapshotsAreObservedWindowStable() {
        BatchSnapshot before = snapshot(T0, file("a.dcm", 100, T0.minusSeconds(60)));
        BatchSnapshot after = snapshot(T1, file("a.dcm", 100, T0.minusSeconds(60)));
        assertStable(before, after, true);
    }

    @Test
    void addedFileBreaksStability() {
        BatchSnapshot before = snapshot(T0, file("a.dcm", 100, null));
        BatchSnapshot after = snapshot(T1, file("a.dcm", 100, null), file("b.dcm", 50, null));
        assertStable(before, after, false);
    }

    @Test
    void removedFileBreaksStability() {
        BatchSnapshot before = snapshot(T0, file("a.dcm", 100, null), file("b.dcm", 50, null));
        BatchSnapshot after = snapshot(T1, file("a.dcm", 100, null));
        assertStable(before, after, false);
    }

    @Test
    void renamedFileBreaksStability() {
        // 改名 = 旧键消失 + 新键出现，即使内容（大小）相同
        BatchSnapshot before = snapshot(T0, file("old.dcm", 100, null));
        BatchSnapshot after = snapshot(T1, file("new.dcm", 100, null));
        assertStable(before, after, false);
    }

    @Test
    void sizeChangeBreaksStability() {
        BatchSnapshot before = snapshot(T0, file("a.dcm", 100, null));
        BatchSnapshot after = snapshot(T1, file("a.dcm", 120, null));
        assertStable(before, after, false);
    }

    @Test
    void untrustedModifiedTimeIsNotCompared() {
        // mtime 变化但医院判定不可信：不得据此判不稳定
        BatchSnapshot before = snapshot(T0, file("a.dcm", 100, T0.minusSeconds(30)));
        BatchSnapshot after = snapshot(T1, file("a.dcm", 100, T1.minusSeconds(30)));
        assertStable(before, after, true);
    }

    @Test
    void trustedModifiedTimeChangeBreaksStability() {
        BatchSnapshot before = snapshot(T0, file("a.dcm", 100, T0.minusSeconds(30)));
        BatchSnapshot after = snapshot(T1, file("a.dcm", 100, T1.minusSeconds(30)));
        assertStable(before, after, false, true);
    }

    @Test
    void trustedModifiedTimeMissingBreaksStability() {
        // 声称可信却缺失：无法证明稳定，宁判不稳定
        BatchSnapshot before = snapshot(T0, file("a.dcm", 100, T0.minusSeconds(30)));
        BatchSnapshot after = snapshot(T1, file("a.dcm", 100, null));
        assertStable(before, after, false, true);
    }

    @Test
    void trustedRemoteDigestDifferenceBreaksStability() {
        BatchSnapshot before = snapshot(T0, file("a.dcm", 100, null), digestFile("a.dcm", 100, "aaa"));
        BatchSnapshot after = snapshot(T1, file("a.dcm", 100, null), digestFile("a.dcm", 100, "bbb"));
        assertStable(before, after, false);
    }

    @Test
    void oneSidedDigestBreaksStability() {
        BatchSnapshot before = snapshot(T0, digestFile("a.dcm", 100, "aaa"));
        BatchSnapshot after = snapshot(T1, file("a.dcm", 100, null));
        assertStable(before, after, false);
    }

    @Test
    void digestSameKeepsStability() {
        BatchSnapshot before = snapshot(T0, digestFile("a.dcm", 100, "aaa"));
        BatchSnapshot after = snapshot(T1, digestFile("a.dcm", 100, "aaa"));
        assertStable(before, after, true);
    }

    @Test
    void directoryEntriesAreNotCounted() {
        // 目录项变化不破坏文件级稳定性
        BatchSnapshot before = snapshot(T0, TestSnapshots.directory("e1", "dir1"), file("a.dcm", 100, null));
        BatchSnapshot after = snapshot(T1, file("a.dcm", 100, null));
        assertStable(before, after, true);
    }

    @Test
    void emptySnapshotsAreStable() {
        assertStable(snapshot(T0), snapshot(T1), true);
    }

    @Test
    void insertionOrderDoesNotAffectComparison() {
        // SortedMap 保证顺序无关；乱序插入构建的相同集合仍稳定
        BatchSnapshot before = snapshot(T0,
                file("a.dcm", 1, null), file("b.dcm", 2, null), file("c.dcm", 3, null));
        BatchSnapshot after = snapshot(T1,
                file("c.dcm", 3, null), file("a.dcm", 1, null), file("b.dcm", 2, null));
        assertStable(before, after, true);
    }

    // ==================== helpers ====================

    private void assertStable(BatchSnapshot before, BatchSnapshot after, boolean expected) {
        assertStable(before, after, expected, false);
    }

    private void assertStable(BatchSnapshot before, BatchSnapshot after, boolean expected,
                              boolean trustedModifiedTime) {
        BatchStabilityPolicy.StabilityDecision decision =
                policy.compare(before, after, trustedModifiedTime);
        if (expected) {
            assertTrue(decision.isObservedWindowStable(),
                    "应稳定: " + decision.getDifferences());
        } else {
            assertFalse(decision.isObservedWindowStable(),
                    "不应稳定，但判稳了: trustedMtime=" + trustedModifiedTime);
        }
    }

    private static RemoteFileSnapshot file(String path, long size, Instant mtime) {
        return TestSnapshots.file("e1", path, size, mtime, null);
    }

    private static RemoteFileSnapshot digestFile(String path, long size, String digest) {
        return TestSnapshots.file("e1", path, size, null, digest);
    }

    private static BatchSnapshot snapshot(Instant at, RemoteFileSnapshot... files) {
        TestSnapshots.Builder builder = TestSnapshots.builder(KEY, at);
        for (RemoteFileSnapshot file : files) {
            builder.add(file);
        }
        return builder.build();
    }
}
