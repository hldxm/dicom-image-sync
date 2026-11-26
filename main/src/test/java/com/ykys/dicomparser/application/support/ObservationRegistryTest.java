package com.ykys.dicomparser.application.support;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 观察骨架生命周期规则（代码设计 3.2 末段）：
 * 类型隔离、终态清理、适用状态核对（人工改状态重抽即丢弃）、过期清理。
 */
class ObservationRegistryTest {

    private final ObservationRegistry registry = new ObservationRegistry();
    private final Instant t0 = Instant.parse("2026-08-25T10:00:00Z");

    @Test
    void typesAreIsolatedFromEachOther() {
        registry.record(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1", t0, 0);
        registry.record(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1", t0.plusSeconds(60), 0);
        registry.record(ObservationRegistry.Type.EMPTY_SOURCE, "d:1", t0, 0);

        registry.clear(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1");

        assertFalse(registry.current(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1").isPresent(),
                "清除只作用于对应类型");
        assertTrue(registry.current(ObservationRegistry.Type.EMPTY_SOURCE, "d:1").isPresent(),
                "其他类型不受污染");
    }

    @Test
    void terminalClearsAllTypesForScope() {
        registry.record(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1", t0, 0);
        registry.record(ObservationRegistry.Type.EMPTY_SOURCE, "d:1", t0, 0);
        registry.record(ObservationRegistry.Type.SOURCE_UNSTABLE, "d:1", t0, 0);

        registry.clearAllFor("d:1");

        assertFalse(registry.current(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1").isPresent());
        assertFalse(registry.current(ObservationRegistry.Type.EMPTY_SOURCE, "d:1").isPresent());
        assertFalse(registry.current(ObservationRegistry.Type.SOURCE_UNSTABLE, "d:1").isPresent());
    }

    @Test
    void statusMismatchDropsRecordForReobservation() {
        registry.record(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1", t0, 0);
        registry.record(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1", t0.plusSeconds(60), 0);
        assertEquals(2, registry.current(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1").get().count());

        // 人工 SQL 改状态/重抽为 2：下载类观察（适用 0）全部丢弃
        assertFalse(registry.verifyApplicable("d:1", 2), "不匹配即丢弃");
        assertFalse(registry.current(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1").isPresent());
    }

    @Test
    void statusMatchKeepsRecord() {
        registry.record(ObservationRegistry.Type.DWD_MISSING_STUDY, "d:1", t0, 2);
        assertTrue(registry.verifyApplicable("d:1", 2), "注册类观察适用状态 2");
        assertTrue(registry.current(ObservationRegistry.Type.DWD_MISSING_STUDY, "d:1").isPresent());
    }

    @Test
    void applicableStatusChangeRestartsCount() {
        registry.record(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1", t0, 0);
        registry.record(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1", t0.plusSeconds(60), 0);
        // 同键换适用状态记录（重抽后）：从 1 重新累计
        ObservationRegistry.Observation restarted =
                registry.record(ObservationRegistry.Type.DWD_MISSING_SERIES, "d:1", t0.plusSeconds(120), 2);
        assertEquals(1, restarted.count(), "适用状态变化后重新累计");
    }

    @Test
    void purgeExpiredRemovesStaleRecordsOnly() {
        registry.record(ObservationRegistry.Type.EMPTY_SOURCE, "stale", t0, 0);
        registry.record(ObservationRegistry.Type.EMPTY_SOURCE, "fresh", t0.plus(Duration.ofHours(3)), 0);

        int removed = registry.purgeExpired(t0.plus(Duration.ofHours(2)));

        assertEquals(1, removed);
        assertFalse(registry.current(ObservationRegistry.Type.EMPTY_SOURCE, "stale").isPresent());
        assertTrue(registry.current(ObservationRegistry.Type.EMPTY_SOURCE, "fresh").isPresent());
    }

    @Test
    void spanAndCountAccumulate() {
        registry.record(ObservationRegistry.Type.FTP_OUTAGE, "endpoint:x", t0, 0);
        ObservationRegistry.Observation obs = registry.record(
                ObservationRegistry.Type.FTP_OUTAGE, "endpoint:x", t0.plus(Duration.ofHours(2)), 0);
        assertEquals(2, obs.count());
        assertEquals(Duration.ofHours(2), obs.span());
    }
}
