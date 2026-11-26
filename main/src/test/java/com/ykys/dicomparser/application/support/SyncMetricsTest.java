package com.ykys.dicomparser.application.support;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 进程内指标（代码设计 13.2 一期）：键规范化（标签排序）、
 * 增量累加、负增量忽略、快照稳定。
 */
class SyncMetricsTest {

    @Test
    void keyNormalizesLabelsInSortedOrder() {
        SyncMetrics metrics = new SyncMetrics();
        metrics.increment("sync_exam_processed_total",
                "outcome=success", "hospital=xxx2");
        metrics.increment("sync_exam_processed_total",
                "hospital=xxx2", "outcome=success");

        Map<String, Long> snapshot = metrics.snapshot();
        assertEquals(1, snapshot.size());
        assertEquals(Long.valueOf(2L), snapshot.get(
                "sync_exam_processed_total{hospital=xxx2, outcome=success}"));
    }

    @Test
    void differentLabelValuesAreDistinctCounters() {
        SyncMetrics metrics = new SyncMetrics();
        metrics.increment("sync_exam_processed_total", "hospital=xxx2", "outcome=success");
        metrics.increment("sync_exam_processed_total", "hospital=xxx3", "outcome=failure");

        Map<String, Long> snapshot = metrics.snapshot();
        assertEquals(2, snapshot.size());
        assertEquals(Long.valueOf(1L), snapshot.get(
                "sync_exam_processed_total{hospital=xxx3, outcome=failure}"));
    }

    @Test
    void addAccumulatesDeltaAndIgnoresNegative() {
        SyncMetrics metrics = new SyncMetrics();
        metrics.add("sync_file_transfer_bytes_total", 1024L, "hospital=xxx2");
        metrics.add("sync_file_transfer_bytes_total", 512L, "hospital=xxx2");
        metrics.add("sync_file_transfer_bytes_total", -100L, "hospital=xxx2"); // 忽略

        assertEquals(Long.valueOf(1536L), metrics.snapshot().get(
                "sync_file_transfer_bytes_total{hospital=xxx2}"));
    }

    @Test
    void snapshotWithoutLabelIsPlainMetricName() {
        SyncMetrics metrics = new SyncMetrics();
        metrics.increment("sync_ftp_list_entries");
        assertEquals(Long.valueOf(1L), metrics.snapshot().get("sync_ftp_list_entries"));
    }

    @Test
    void emptySnapshotIsEmpty() {
        SyncMetrics metrics = new SyncMetrics();
        assertFalse(metrics.snapshot().entrySet().iterator().hasNext());
    }
}
