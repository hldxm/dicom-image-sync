package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StudyFileFact;
import com.ykys.dicomparser.domain.model.StudyScan;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检查目录归组策略单测（4.4）：深度切分、发现根前缀剥离、
 * 散落文件计数、越界条目隔离、目录占位跳过。
 */
class StudyDirectoryPolicyTest {

    private final StudyDirectoryPolicy policy = new StudyDirectoryPolicy();

    private static final Instant T1 = Instant.parse("2026-08-28T01:00:00Z");

    @Test
    void groupsByFirstLevelDirectoryAtDepthOne() {
        StudyScan scan = policy.group("xxx12", "incoming", 1, Arrays.asList(
                file("incoming/S1/f1.dcm", 10L, T1),
                file("incoming/S1/series2/f2.dcm", 20L, T1),
                file("incoming/S2/f3.dcm", 30L, T1),
                file("incoming/loose.txt", 5L, T1)));

        assertEquals(2, scan.getStudies().size());
        assertEquals(2, scan.getStudies().get("S1").size());
        assertEquals("f1.dcm", scan.getStudies().get("S1").get(0).getRelativePath());
        assertEquals("series2/f2.dcm", scan.getStudies().get("S1").get(1).getRelativePath());
        assertEquals(1, scan.getStudies().get("S2").size());
        assertEquals(1, scan.getLooseFileCount());
        assertEquals(3, scan.totalFiles());
        assertEquals("S2", scan.maxStudyRoot().get());
    }

    @Test
    void groupsBySecondLevelDirectoryAtDepthTwo() {
        StudyScan scan = policy.group("xxx12", "incoming", 2, Arrays.asList(
                file("incoming/day1/S1/f1.dcm", 10L, T1),
                file("incoming/day1/S1/f2.dcm", 11L, T1),
                file("incoming/day2/S2/f3.dcm", 30L, T1),
                // 深度不足：躺在 day1 目录本身上的文件
                file("incoming/day1/readme.txt", 1L, T1)));

        assertEquals(2, scan.getStudies().size());
        assertEquals(2, scan.getStudies().get("day1/S1").size());
        assertEquals("f3.dcm", scan.getStudies().get("day2/S2").get(0).getRelativePath());
        assertEquals(1, scan.getLooseFileCount());
    }

    @Test
    void entriesOutsideDiscoveryRootAreIgnored() {
        StudyScan scan = policy.group("xxx12", "incoming", 1, Arrays.asList(
                file("incoming/S1/f1.dcm", 10L, T1),
                file("archive/S9/f9.dcm", 90L, T1)));

        assertEquals(1, scan.getStudies().size());
        assertFalse(scan.getStudies().containsKey("S9"));
        assertEquals(0, scan.getLooseFileCount());
    }

    @Test
    void emptyDiscoveryRootScansWholeEndpoint() {
        StudyScan scan = policy.group("xxx12", "", 1, Arrays.asList(
                file("S1/f1.dcm", 10L, T1),
                file("S2/f2.dcm", 20L, T1)));

        assertEquals(2, scan.getStudies().size());
    }

    @Test
    void directoryPlaceholdersAreSkipped() {
        StudyScan scan = policy.group("xxx12", "incoming", 1, Arrays.asList(
                directory("incoming/S1"),
                file("incoming/S1/f1.dcm", 10L, T1)));

        assertEquals(1, scan.getStudies().size());
        assertEquals(1, scan.getStudies().get("S1").size());
    }

    @Test
    void emptiedCheckDepthDirectoryKeepsEmptyBucket() {
        // E13：目录被清空后只剩目录条目——检查层空桶让"目录存在但无文件"
        // 对后续 diff 可见，否则 REGISTERED 作业对源端清空零反应
        StudyScan scan = policy.group("xxx12", "incoming", 2, Arrays.asList(
                directory("incoming/day1/S1"),
                file("incoming/day2/S2/f3.dcm", 30L, T1)));

        assertEquals(2, scan.getStudies().size());
        assertTrue(scan.getStudies().containsKey("day1/S1"));
        assertTrue(scan.getStudies().get("day1/S1").isEmpty());
        assertEquals(1, scan.getStudies().get("day2/S2").size());
    }

    @Test
    void intermediateDepthDirectoriesGetNoBucket() {
        // 中间层/更深层目录不建桶：预建的空日期目录不造零文件检查条目
        StudyScan scan = policy.group("xxx12", "incoming", 2, Arrays.asList(
                directory("incoming/day1"),
                directory("incoming/day1/S1/series-x"),
                file("incoming/day2/S2/f3.dcm", 30L, T1)));

        assertFalse(scan.getStudies().containsKey("day1"));
        assertFalse(scan.getStudies().containsKey("day1/S1/series-x"));
        assertEquals(1, scan.getStudies().size());
    }

    @Test
    void keepsFileFactsIntact() {
        StudyScan scan = policy.group("xxx12", "incoming", 1,
                Arrays.asList(file("incoming/S1/f1.dcm", 10L, T1)));
        StudyFileFact fact = scan.getStudies().get("S1").get(0);
        assertEquals(10L, fact.getSize());
        assertEquals(T1, fact.getModifiedTime());
    }

    @Test
    void nonPositiveDepthIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> policy.group("xxx12", "incoming", 0,
                        new ArrayList<RemoteFileSnapshot>()));
    }

    private static RemoteFileSnapshot file(String path, long size, Instant mtime) {
        return new RemoteFileSnapshot(new RemoteFileKey("ftp1", path),
                new TreeSet<String>(), null, size, mtime, null, false);
    }

    private static RemoteFileSnapshot directory(String path) {
        return new RemoteFileSnapshot(new RemoteFileKey("ftp1", path),
                new TreeSet<String>(), null, 0L, null, null, true);
    }
}
