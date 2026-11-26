package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.config.MonitorProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/** 存储写入探针：写删全链路成功判定、失败不静默、间隔节奏与开关，以及挂载
 *  校验/不覆盖既有目录项/首轮卡死标记三项边界。全部用同步执行器 + 可拨时钟
 *  （SnapshotScheduler 测试同法），探测在 drive 内完成。
 *
 * <p>挂载校验用 spy 注入放行（{@code mountCheck} 钩子返回固定身份 token）：JUnit
 * 临时目录在 Linux 上不是挂载点、会被真实校验拦下，写删行为测试须与挂载判定解耦
 * （挂载判定归 FilesystemProbeTest 的 mountinfo 解析测试）；"挂载点缺失"用例
 * 保留真实校验——缺失路径在两种平台都过不了 toRealPath。 */
class WriteProbeServiceTest {

    @TempDir
    File mount;

    private static MonitorProperties props(File mount, boolean enabled) {
        MonitorProperties p = new MonitorProperties();
        p.setMountPoint(mount.getAbsolutePath());
        p.getWriteProbe().setEnabled(enabled);
        return p;
    }

    private static MonitorProperties props(String mountPath, boolean enabled) {
        MonitorProperties p = new MonitorProperties();
        p.setMountPoint(mountPath);
        p.getWriteProbe().setEnabled(enabled);
        return p;
    }

    /** 挂载校验放行的被测服务（写删行为测试用；首轮卡死测试不需要） */
    private static WriteProbeService service(MonitorProperties p, WriteProbeStatus status,
                                             java.util.function.LongSupplier clock) {
        WriteProbeService service = spy(new WriteProbeService(p, status, Runnable::run, clock));
        doReturn(passed("39/0:21//weed:nfs/fuse.seaweedfs")).when(service).mountCheck(anyString());
        return service;
    }

    private static WriteProbeService.MountCheck passed(String identity) {
        return new WriteProbeService.MountCheck(identity, null);
    }

    /** 健康：写满 8 个文件逐个 fsync、全删净、目录无残留 */
    @Test
    void writesFsyncsAndDeletesProbeFilesLeavingNoResidue() {
        WriteProbeStatus status = new WriteProbeStatus();
        service(props(mount, true), status, () -> 1_000_000L).drive();
        WriteProbeStatus.Result r = status.last();
        assertNotNull(r);
        assertTrue(r.ok, r.error);
        assertEquals(8, r.filesWritten);
        assertEquals(8, r.filesDeleted);
        assertTrue(r.durationMs >= 0);
        File dir = new File(mount, WriteProbeStatus.PROBE_DIR_NAME);
        assertTrue(dir.isDirectory(), "探测目录应已创建");
        assertEquals(0, dir.listFiles().length, "探测文件随写随删，不留残留");
    }

    /** 探测目录建不起来（路径被同名文件占住）：必须失败上报，绝不能静默通过 */
    @Test
    void unwritableProbeDirReportsFailureNotSilentPass() throws IOException {
        File blocker = new File(mount, WriteProbeStatus.PROBE_DIR_NAME);
        assertTrue(blocker.createNewFile(), "夹具：同名文件占住探测目录路径");
        WriteProbeStatus status = new WriteProbeStatus();
        service(props(mount, true), status, () -> 1_000_000L).drive();
        WriteProbeStatus.Result r = status.last();
        assertNotNull(r);
        assertFalse(r.ok);
        assertNotNull(r.error);
        assertTrue(r.error.contains("探测目录"), r.error);
        assertEquals(0, r.filesWritten);
    }

    /** 间隔节奏：间隔内 tick 不重探（结果不变），跨间隔重探；开关关闭整段静默 */
    @Test
    void driveRespectsIntervalAndDisabledConfig() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        MonitorProperties p = props(mount, true);
        WriteProbeStatus status = new WriteProbeStatus();
        WriteProbeService service = service(p, status, clock::get);
        service.drive();
        long firstRun = status.last().finishedAt;

        clock.addAndGet(10 * 60_000L);   // 10 分钟 < 30 分钟间隔：不得重探
        service.drive();
        assertEquals(firstRun, status.last().finishedAt, "间隔内 tick 不得覆盖结果");

        clock.addAndGet(25 * 60_000L);   // 累计 35 分钟 ≥ 30：重探
        service.drive();
        long secondRun = status.last().finishedAt;
        assertTrue(secondRun > firstRun, "跨间隔须重探");

        p.getWriteProbe().setEnabled(false);
        clock.addAndGet(60 * 60_000L);
        service.drive();
        assertEquals(secondRun, status.last().finishedAt, "关闭后不得再探");
    }

    /** 审核 M1（20260920）：挂载点缺失/配错时绝不主动创建路径、绝不探测宿主盘报绿。
     *  本用例保留真实挂载校验——缺失路径在 Windows/Linux 都过不了 toRealPath */
    @Test
    void missingMountPointFailsWithoutCreatingIt() {
        File ghost = new File(mount, "no-such-mount");
        WriteProbeStatus status = new WriteProbeStatus();
        new WriteProbeService(props(ghost.getAbsolutePath(), true), status,
                Runnable::run, () -> 1_000_000L).drive();
        WriteProbeStatus.Result r = status.last();
        assertNotNull(r);
        assertFalse(r.ok);
        assertTrue(r.error.contains("挂载点"), r.error);
        assertFalse(ghost.exists(), "绝不主动创建缺失的挂载点路径");
        assertEquals(0, r.filesWritten);
    }

    /** 审核 M1：挂载点是普通文件不是目录 → 拒绝探测（挂载校验 spy 放行，
     *  单测"不是目录"分支本身） */
    @Test
    void mountPointMustBeDirectory() throws IOException {
        File notADir = File.createTempFile("not-a-mount", ".txt", mount);
        WriteProbeStatus status = new WriteProbeStatus();
        service(props(notADir.getAbsolutePath(), true), status, () -> 1_000_000L).drive();
        WriteProbeStatus.Result r = status.last();
        assertNotNull(r);
        assertFalse(r.ok);
        assertTrue(r.error.contains("不是目录"), r.error);
    }

    /** 审核 M2（20260920）：旧固定名 probe-0.bin 预置成指向业务文件的硬链接——
     *  原实现截断覆盖会把受害者清零；随机名 CREATE_NEW 后链接不被触碰、
     *  预置目录项也不被删（不做覆盖式自愈） */
    @Test
    void preexistingEntriesAreNeverOverwritten() throws IOException {
        WriteProbeStatus status = new WriteProbeStatus();
        WriteProbeService probe = service(props(mount, true), status, () -> 1_000_000L);
        probe.drive();   // 首轮：创建探针目录
        assertTrue(status.last().ok, status.last().error);

        File dir = new File(mount, WriteProbeStatus.PROBE_DIR_NAME);
        File victim = new File(mount, "victim.bin");
        byte[] original = "业务文件内容不许被动到 23B".getBytes("UTF-8");
        Files.write(victim.toPath(), original);
        File bait = new File(dir, "probe-0.bin");
        Files.createLink(bait.toPath(), victim.toPath());   // NTFS/ext4 硬链接均可

        probe.drive();   // 第二轮：新实现下诱饵不可见、不可碰
        WriteProbeStatus.Result second = status.last();
        assertTrue(second.ok, second.error);
        assertEquals(8, second.filesWritten);
        assertArrayEquals(original, Files.readAllBytes(victim.toPath()), "预置链接目标绝不被改写");
        assertTrue(bait.exists(), "预置目录项不删（不做覆盖式自愈）");
        File[] residue = dir.listFiles();
        assertEquals(1, residue != null ? residue.length : -1, "探测自身文件随写随删，仅剩预置诱饵");
    }

    /** 审核 M2：探针目录本身是符号链接（指向别处）→ 拒绝写入；本机无符号链接
     *  权限时跳过（Windows 需开发者模式/管理员） */
    @Test
    void symbolicProbeDirIsRejected() throws IOException {
        File elsewhere = new File(mount, "elsewhere");
        assumeTrue(elsewhere.mkdirs() || elsewhere.isDirectory());
        Path link = new File(mount, WriteProbeStatus.PROBE_DIR_NAME).toPath();
        try {
            Files.createSymbolicLink(link, elsewhere.toPath());
        } catch (IOException | UnsupportedOperationException unavailable) {
            assumeTrue(false, "本机无符号链接权限，跳过: " + unavailable.getMessage());
            return;
        }
        WriteProbeStatus status = new WriteProbeStatus();
        service(props(mount, true), status, () -> 1_000_000L).drive();
        WriteProbeStatus.Result r = status.last();
        assertNotNull(r);
        assertFalse(r.ok);
        assertTrue(r.error.contains("符号链接"), r.error);
        assertEquals(0, r.filesWritten);
    }

    /** 审核 M3（20260920）：首轮探测卡死（任务提交后永不返回）——提交即标记
     *  attemptStartedAt 供告警侧算超时；卡死期间 tick 不再堆积新任务 */
    @Test
    void hungAttemptMarksStartAndBlocksRetries() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        List<Runnable> swallowed = new ArrayList<Runnable>();
        WriteProbeStatus status = new WriteProbeStatus();
        WriteProbeService service = new WriteProbeService(props(mount, true), status,
                swallowed::add, clock::get);
        service.drive();
        assertEquals(1, swallowed.size(), "只提交一次探测任务");
        assertNull(status.last(), "卡死期间永远没有完成结果");
        assertTrue(status.attemptStartedAt() > 0, "提交即标记开始时刻");
        clock.addAndGet(200 * 60_000L);
        service.drive();
        assertEquals(1, swallowed.size(), "卡死期间不得再提交（防 I/O 未退出无限堆积）");
    }

    /** 写后复验（身份比对）：写前写后校验都通过，但已不是同一个挂载实例——校验-
     *  写入窗口内脱挂、写删落宿主盘同名目录、复验前重挂（新 mount ID）。只比
     *  "此刻是否挂载"会漏掉这个形态，必须比对身份 token 判红 */
    @Test
    void remountDuringRunFailsRedDespiteBothChecksPassing() {
        WriteProbeStatus status = new WriteProbeStatus();
        WriteProbeService probe = spy(new WriteProbeService(props(mount, true), status,
                Runnable::run, () -> 1_000_000L));
        // 两次校验都"通过"，但重挂后 mount ID 变了：连续桩
        doReturn(passed("39/0:21//weed:nfs/fuse.seaweedfs"),
                passed("77/0:22//weed:nfs/fuse.seaweedfs"))
                .when(probe).mountCheck(anyString());
        probe.drive();
        WriteProbeStatus.Result r = status.last();
        assertNotNull(r);
        assertFalse(r.ok, "探测期间卸载重挂不得报绿");
        assertTrue(r.error.contains("写入后挂载身份变化"), r.error);
        File dir = new File(mount, WriteProbeStatus.PROBE_DIR_NAME);
        assertTrue(dir.isDirectory());
        assertEquals(0, dir.listFiles().length, "写删动作本身完成，不留残留");
    }

    /** 写后复验（脱挂未恢复）：第二次校验直接失败——写删可能已落宿主盘，判红 */
    @Test
    void unmountedAtRecheckFailsRed() {
        WriteProbeStatus status = new WriteProbeStatus();
        WriteProbeService probe = spy(new WriteProbeService(props(mount, true), status,
                Runnable::run, () -> 1_000_000L));
        doReturn(passed("39/0:21//weed:nfs/fuse.seaweedfs"),
                new WriteProbeService.MountCheck(null,
                        "挂载点校验失败 " + mount + ": 配置路径未确认是当前进程可见的挂载点"))
                .when(probe).mountCheck(anyString());
        probe.drive();
        WriteProbeStatus.Result r = status.last();
        assertNotNull(r);
        assertFalse(r.ok);
        assertTrue(r.error.contains("写入后挂载复验失败"), r.error);
    }
}
