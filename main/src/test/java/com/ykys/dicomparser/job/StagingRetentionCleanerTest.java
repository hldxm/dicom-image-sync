package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.support.ProcessingTraceFactory;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncFilesystemProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 暂存 TTL 清理器（异常场景清单 G1）：只回收过期的
 * .sync-staging/&lt;examKey&gt;/&lt;traceId&gt; 工作区；traceId 形态不符、
 * 未过期、医院不在下载角色覆盖内的都不动。
 */
class StagingRetentionCleanerTest {

    @TempDir
    Path root;

    @Test
    void removesOnlyExpiredTraceDirectories() throws Exception {
        Instant now = Instant.parse("2026-08-26T12:00:00Z");
        Path staging = root.resolve(".sync-staging/exam");
        Path stale = staging.resolve("dl-cdf36c1-1");
        Path fresh = staging.resolve("dl-cdf36c1-2");
        Path foreign = staging.resolve("not-a-trace-id");
        Files.createDirectories(stale);
        Files.createDirectories(fresh);
        Files.createDirectories(foreign);
        Files.write(stale.resolve("old.part"), new byte[]{1});
        Files.write(fresh.resolve("new.part"), new byte[]{2});
        Files.write(foreign.resolve("keep.txt"), new byte[]{3});
        setTreeTime(stale, FileTime.from(now.minusSeconds(7200)));
        setTreeTime(fresh, FileTime.from(now.minusSeconds(60)));
        setTreeTime(foreign, FileTime.from(now.minusSeconds(7200)));

        newCleaner(now, 1, "xxx3", null).cleanupOnce();

        assertFalse(Files.exists(stale), "过期工作区回收");
        assertTrue(Files.exists(fresh), "未到期的工作区保留");
        assertTrue(Files.exists(foreign), "非任务形态的目录一律不动");
    }

    @Test
    void removesEmptyExamHuskWhenAllTracesGone() throws Exception {
        Instant now = Instant.parse("2026-08-26T12:00:00Z");
        Path exam = root.resolve(".sync-staging/exam");
        Path stale = exam.resolve("dl-cdf36c1-7");
        Files.createDirectories(stale);
        Files.write(stale.resolve("old.ready"), new byte[]{1});
        setTreeTime(stale, FileTime.from(now.minusSeconds(7200)));

        newCleaner(now, 1, "xxx3", null).cleanupOnce();

        assertFalse(Files.exists(stale));
        assertFalse(Files.exists(exam), "任务清空后 examKey 空壳一并移除");
        assertTrue(Files.exists(root.resolve(".sync-staging")), "暂存根本身不动");
    }

    @Test
    void acceptsProcessingTraceFactoryFormat() throws Exception {
        // 契约钉子：清理器只认 ProcessingTraceFactory 的真实产物形态；
        // 工厂格式漂移时清理器安全停摆（宁可不删不可误删），本测试负责暴露漂移
        Instant now = Instant.parse("2026-08-26T12:00:00Z");
        ProcessingTraceFactory factory = new ProcessingTraceFactory();
        Path trace = staleTrace(root, factory.create(null), now);
        Path second = staleTrace(root, factory.create(null), now);

        newCleaner(now, 1, "xxx3", null).cleanupOnce();

        assertFalse(Files.exists(trace), "工厂真实 traceId 形态必须被识别并回收");
        assertFalse(Files.exists(second));
    }

    @Test
    void doesNotCleanHospitalOutsideDownloadOwnership() throws Exception {
        Instant now = Instant.parse("2026-08-26T12:00:00Z");
        Path ownedRoot = root.resolve("owned");
        Path foreignRoot = root.resolve("foreign");
        Path ownedTrace = staleTrace(ownedRoot, "dl-cdf36c1-11", now);
        Path foreignTrace = staleTrace(foreignRoot, "dl-cdf36c1-12", now);

        newCleaner(now, 1, "xxx3", "xxx1")
                .withHospitals(ownedRoot, foreignRoot)
                .cleanupOnce();

        assertFalse(Files.exists(ownedTrace));
        assertTrue(Files.exists(foreignTrace), "角色未覆盖的医院目录不动");
    }

    // ==================== 夹具 ====================

    private CleanerFixture newCleaner(Instant now, int retentionHours,
                                      String ownedHospital, String foreignHospital) {
        return new CleanerFixture(now, retentionHours, ownedHospital, foreignHospital);
    }

    /** 两段构造：医院根目录按测试需要延迟注入（单院用例不传第二根） */
    private final class CleanerFixture {
        private final Instant now;
        private final int retentionHours;
        private final String ownedHospital;
        private final String foreignHospital;
        private Path ownedRoot;
        private Path foreignRoot;

        private CleanerFixture(Instant now, int retentionHours,
                               String ownedHospital, String foreignHospital) {
            this.now = now;
            this.retentionHours = retentionHours;
            this.ownedHospital = ownedHospital;
            this.foreignHospital = foreignHospital;
            this.ownedRoot = root;
        }

        private CleanerFixture withHospitals(Path ownedRoot, Path foreignRoot) {
            this.ownedRoot = ownedRoot;
            this.foreignRoot = foreignRoot;
            return this;
        }

        private void cleanupOnce() {
            HospitalProfileProperties profiles = new HospitalProfileProperties();
            Map<String, HospitalProfileProperties.Overrides> hospitals =
                    new LinkedHashMap<String, HospitalProfileProperties.Overrides>();
            HospitalProfileProperties.Overrides owned = new HospitalProfileProperties.Overrides();
            owned.setFinalRoot(ownedRoot.toString());
            hospitals.put(ownedHospital, owned);
            if (foreignHospital != null) {
                HospitalProfileProperties.Overrides foreign = new HospitalProfileProperties.Overrides();
                foreign.setFinalRoot(foreignRoot.toString());
                hospitals.put(foreignHospital, foreign);
            }
            profiles.setHospitals(hospitals);

            SyncFilesystemProperties filesystem = new SyncFilesystemProperties();
            filesystem.setStagingRetentionHours(retentionHours);

            RoleOwnershipProperties roles = new RoleOwnershipProperties();
            roles.getDownload().setEnabled(true);
            roles.getDownload().setHospitals(Collections.singletonList(ownedHospital));

            new StagingRetentionCleaner(profiles, filesystem, roles,
                    Clock.fixed(now, ZoneOffset.UTC)).cleanupOnce();
        }
    }

    private Path staleTrace(Path hospitalRoot, String traceId, Instant now) throws Exception {
        Path trace = hospitalRoot.resolve(".sync-staging/exam").resolve(traceId);
        Files.createDirectories(trace);
        Files.write(trace.resolve("old.part"), new byte[]{1});
        setTreeTime(trace, FileTime.from(now.minusSeconds(7200)));
        return trace;
    }

    private void setTreeTime(Path path, FileTime time) throws Exception {
        try (java.util.stream.Stream<Path> paths = Files.walk(path)) {
            for (Path item : (Iterable<Path>) paths::iterator) {
                Files.setLastModifiedTime(item, time);
            }
        }
    }
}
