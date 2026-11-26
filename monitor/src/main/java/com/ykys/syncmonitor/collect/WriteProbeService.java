package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.config.MonitorProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

/**
 * 存储写入可用性探针（live 独有）：每 interval-minutes 分钟向
 * &lt;mount-point&gt;/.sync-monitor-probe/ 写一批小文件（逐文件 fsync 到存储）再全部删除，
 * 任一写/删失败即一轮失败——抓"剩余空间充足但写入全失败"的历史故障形态，
 * 这是 df 水位与 SeaweedFS 槽位配额都看不见的一层。
 *
 * 对只读监控原则的唯一刻意例外：只写该探测目录内本轮随机名、CREATE_NEW
 * 原子新建的文件（不覆盖任何既有目录项），写后即删、中途失败也删已登记文件，
 * 不碰任何业务路径。默认关闭，env 显式开启。
 *
 * 调度形态对齐 SnapshotScheduler：@Scheduled 只做轻量 tick（间隔判断 + 防重入），
 * 探测本体在专用单线程 daemon 执行器上跑，绝不占 Spring 调度线程。
 */
@org.springframework.stereotype.Component
@ConditionalOnProperty(prefix = "sync-monitor", name = "mode", havingValue = "live")
public class WriteProbeService {

    private static final Logger log = LoggerFactory.getLogger(WriteProbeService.class);

    /** 调度心跳：只判断间隔是否到期，不承载探测本体 */
    private static final long TICK_MS = 60_000L;

    private final MonitorProperties properties;
    private final WriteProbeStatus status;
    private final Executor probeExecutor;
    private final LongSupplier clock;

    /** 上一轮探测的启动时刻（ms）；0=还没起过轮 */
    private long lastStartedAt = 0L;
    /** 探测在执行器上在跑（tick 防重入；提交失败回滚允许下个 tick 重试） */
    private volatile boolean running = false;

    @Autowired
    public WriteProbeService(MonitorProperties properties, WriteProbeStatus status) {
        this(properties, status, Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "write-probe");
            thread.setDaemon(true);
            return thread;
        }), System::currentTimeMillis);
    }

    /** 测试构造：同步执行器让探测在 drive 内完成，可拨时钟钉间隔节奏 */
    WriteProbeService(MonitorProperties properties, WriteProbeStatus status,
                      Executor probeExecutor, LongSupplier clock) {
        this.properties = properties;
        this.status = status;
        this.probeExecutor = probeExecutor;
        this.clock = clock;
    }

    @Scheduled(fixedDelay = TICK_MS, initialDelay = 30_000)
    public void drive() {
        MonitorProperties.WriteProbe config = properties.getWriteProbe();
        if (!config.isEnabled() || running) {
            return;
        }
        long now = clock.getAsLong();
        if (lastStartedAt != 0L && now - lastStartedAt < config.getIntervalMinutes() * 60_000L) {
            return;
        }
        lastStartedAt = now;
        running = true;
        // 提交即标记开始时刻：首轮探测若永久卡死没有完成结果，告警侧也要有
        // 超时依据（审核 20260920 M3），不能永远灰着"等待首轮"
        status.beginAttempt(now);
        try {
            probeExecutor.execute(() -> {
                try {
                    status.record(runOnce(config));
                } catch (RuntimeException unexpected) {
                    status.record(WriteProbeStatus.failure(clock.getAsLong(), 0L,
                            "探测异常中断: " + unexpected));
                    log.warn("写入探针异常中断", unexpected);
                } finally {
                    running = false;
                }
            });
        } catch (RuntimeException rejected) {
            running = false;
            lastStartedAt = 0L;   // 提交失败不消耗间隔，下个心跳重试
            status.beginAttempt(0L);   // 任务未上路，不留卡死假标记
            log.warn("写入探针任务提交失败（下个心跳重试）: {}", rejected.getMessage());
        }
    }

    /**
     * 一轮探测：挂载校验 → 建探针子目录 → 以随机名 CREATE_NEW 原子新建 files 个
     * file-size-kb 文件（逐文件 force 落盘——只写进页面缓存不算写入成功）→ 全部删除。
     * 任一写/删失败即失败；删除阶段即使前面已失败也尽力清理已登记文件，失败原因
     * 保留下游第一现场。
     *
     * <p>安全边界（审核 20260920 M1/M2）：① 探测对象必须是当前真实挂载点
     * （FilesystemProbe.mountIdentity，不以"目录存在"代替"已挂载"），脱挂/配错时
     * 一个字节都不写、直接失败——绝不探测宿主盘还报绿，也绝不主动创建缺失的
     * 挂载路径；写前记录挂载身份、写后比对，token 不同（含重挂成新实例）判红，
     * token 相同是尽力确认（mount ID 卸载后可复用）；
     * ② 不用固定名+截断覆盖（会跟随预置硬链接/符号链接改写探针目录
     * 之外的文件），随机名 CREATE_NEW 保证只写本轮原子新建的文件，探针目录
     * 本身是符号链接也拒绝——该边界面向脱挂/配置错误等故障形态，不承诺对抗
     * 同机并发替换目录项的恶意行为（损害面限于新增文件且写后即删）。
     */
    WriteProbeStatus.Result runOnce(MonitorProperties.WriteProbe config) {
        long start = clock.getAsLong();
        String mount = properties.getMountPoint();
        Path mountDir = Paths.get(mount);
        MountCheck before = mountCheck(mount);
        if (before.identity == null) {
            return WriteProbeStatus.failure(clock.getAsLong(), clock.getAsLong() - start, before.error);
        }
        if (!Files.isDirectory(mountDir)) {
            return WriteProbeStatus.failure(clock.getAsLong(), clock.getAsLong() - start,
                    "挂载点不是目录: " + mount);
        }
        Path dir = mountDir.resolve(WriteProbeStatus.PROBE_DIR_NAME);
        if (Files.isSymbolicLink(dir)) {
            return WriteProbeStatus.failure(clock.getAsLong(), clock.getAsLong() - start,
                    "探测目录是符号链接，拒绝写入: " + dir);
        }
        try {
            // 挂载点已确认存在，这里只会创建探针子目录一级
            Files.createDirectories(dir);
        } catch (IOException e) {
            return WriteProbeStatus.failure(clock.getAsLong(), clock.getAsLong() - start,
                    "探测目录创建失败 " + dir + ": " + e.getMessage());
        }
        List<Path> created = new ArrayList<Path>();
        int written = 0;
        int deleted = 0;
        String error = null;
        ByteBuffer block = ByteBuffer.allocate(config.getFileSizeKb() * 1024);
        for (int i = 0; i < config.getFiles() && error == null; i++) {
            Path file = dir.resolve("probe-" + UUID.randomUUID() + ".bin");
            try (FileChannel channel = FileChannel.open(file,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                created.add(file);   // 新建成功即登记：写/force 中途失败也照样清理
                while (block.hasRemaining()) {
                    channel.write(block);
                }
                channel.force(true);
                block.rewind();
                written++;
            } catch (IOException e) {
                error = "写入 " + file.getFileName() + " 失败: " + e.getMessage();
            }
        }
        for (Path file : created) {
            try {
                Files.delete(file);
                deleted++;
            } catch (IOException e) {
                if (error == null) {
                    error = "删除 " + file.getFileName() + " 失败: " + e.getMessage();
                }
            }
        }
        // 写后复验（TOCTOU 兜底）：校验与写入之间挂载掉线/被卸载（存储抖动恰恰是
        // 探针最需要看准的时刻）时写删可能已落到宿主盘同名目录——只比"此刻是否
        // 挂载"会漏掉短暂脱挂后重挂的形态，必须比对挂载身份：token 不同即不同
        // 挂载实例，判红；token 相同是尽力确认（mount ID 卸载后可能被复用，同
        // 来源快速卸载/重挂仍可能得到相同 token），收窄而非消除残余窗口
        MountCheck after = mountCheck(mount);
        if (error == null && after.identity == null) {
            error = "写入后挂载复验失败（探测期间存储脱挂未恢复）: " + after.error;
        } else if (error == null && !after.identity.equals(before.identity)) {
            error = "写入后挂载身份变化（探测期间卸载/重挂）: " + before.identity + " → " + after.identity;
        }
        long end = clock.getAsLong();
        boolean ok = error == null && written == config.getFiles() && deleted == written;
        return new WriteProbeStatus.Result(end, ok, written, deleted, end - start, error);
    }

    /**
     * 挂载校验 + 身份（identity 非空=通过，token 供写前/写后比对同一挂载实例）：
     * 不以"目录存在"代替"已挂载"。抽成钩子供测试注入——Linux 上 JUnit 临时目录
     * 不是挂载点会在此失败，单测用 spy 隔离写删行为，挂载判定本身归
     * FilesystemProbeTest 的 mountinfo 解析测试。
     */
    MountCheck mountCheck(String mount) {
        try {
            return new MountCheck(FilesystemProbe.mountIdentity(mount), null);
        } catch (IOException e) {
            return new MountCheck(null, "挂载点校验失败 " + mount + ": " + e.getMessage());
        }
    }

    /** 不可变校验结果：identity 与 error 恰一非空 */
    static final class MountCheck {
        final String identity;
        final String error;

        MountCheck(String identity, String error) {
            this.identity = identity;
            this.error = error;
        }
    }

    @PreDestroy
    public void shutdown() {
        if (probeExecutor instanceof java.util.concurrent.ExecutorService) {
            ((java.util.concurrent.ExecutorService) probeExecutor).shutdownNow();
        }
    }
}
