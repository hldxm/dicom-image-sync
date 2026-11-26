package com.ykys.dicomparser.application.discovery;

import com.ykys.dicomparser.application.discovery.ChunkEnumerator.ChunkRef;
import com.ykys.dicomparser.config.SyncDiscoveryProperties;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.port.RemoteFileRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.testsupport.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 块枚举器（v6.1）：假仓储只答 listDirectory 单层——
 * 块产出深度（平面 K=1 / 深树 K=3）、SPLIT 下钻、loose 文件计数、
 * 枚举永不深入检查层、缓存 TTL 命中、目录级失败隔离与节流（P2-1）、
 * 一级目录白名单（空 = 全部，根层过滤不下钻不缓存）。
 */
class ChunkEnumeratorTest {

    private static final FtpEndpoint ENDPOINT = FtpEndpoint.builder()
            .endpointId("ftp1").host("ftp.test").port(21)
            .username("u").password("p").build();
    private static final FtpEndpoint OTHER_ENDPOINT = FtpEndpoint.builder()
            .endpointId("ftp2").host("ftp.test").port(21)
            .username("u").password("p").build();

    private FakeRemoteRepository remote;
    private MutableClock clock;
    private ChunkEnumerationCache cache;
    private RecordingEvents events;
    private ChunkEnumerator enumerator;

    @BeforeEach
    void setUp() {
        remote = new FakeRemoteRepository();
        clock = new MutableClock(Instant.parse("2026-09-07T02:00:00Z"));
        cache = new ChunkEnumerationCache(clock);
        events = new RecordingEvents();
        enumerator = new ChunkEnumerator(remote, cache, new SyncDiscoveryProperties(),
                clock, events);
    }

    @Test
    void flatTreeProducesDepthOneChunks() {
        // 平面型（xxx3/xxx5/xxx11，chunkDepth=1）：根下每个日期目录即块
        remote.addDirectory("/data", dir("20260905"), dir("20260906"), file("README.txt"));

        ChunkEnumerator.Enumeration result = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 1, 1, Collections.emptySet());

        assertEquals(Arrays.asList("20260905", "20260906"),
                pathsOf(result.getChunks()), "平面根：一层目录=块，字典序");
        assertEquals(1, result.getLooseFileCount(), "根上散件计 loose");
        assertEquals(Collections.singletonList("/data"), remote.listedDirs,
                "chunkDepth=1 只列根一次，不进块内部");
    }

    @Test
    void deepTreeProducesDepthThreeChunks() {
        // 深树（xxx1 类，chunkDepth=3）：模态/年/月 三层枚举后产月块
        remote.addDirectory("/data", dir("CC"), dir("MR"));
        remote.addDirectory("/data/CC", dir("2026"));
        remote.addDirectory("/data/CC/2026", dir("8"), dir("9"));
        remote.addDirectory("/data/MR", file("stray.dcm"));

        ChunkEnumerator.Enumeration result = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 3, 4, Collections.emptySet());

        assertEquals(Arrays.asList("CC/2026/8", "CC/2026/9"),
                pathsOf(result.getChunks()), "第 3 层目录=月块（MR 无子层不产块）");
        assertEquals(1, result.getLooseFileCount(), "中间层散件计 loose");
        assertEquals(new HashSet<>(Arrays.asList(
                        "/data", "/data/CC", "/data/CC/2026", "/data/MR")),
                new HashSet<>(remote.listedDirs), "只枚举块以上的中间层");
    }

    @Test
    void splitChunkDrillsOneLevelDeeper() {
        // SPLIT 块退役：枚举见 SPLIT 即下钻，子目录成为更深层的块
        remote.addDirectory("/data", dir("CC"));
        remote.addDirectory("/data/CC", dir("2026"));
        remote.addDirectory("/data/CC/2026", dir("8"));
        remote.addDirectory("/data/CC/2026/8", dir("27"), dir("28"));

        ChunkEnumerator.Enumeration result = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 3, 5,
                Collections.singleton("CC/2026/8"));

        assertEquals(Arrays.asList("CC/2026/8/27", "CC/2026/8/28"),
                pathsOf(result.getChunks()), "劈分下钻产日块（depth=4）");
        assertEquals(4, result.getChunks().get(0).getDepth(), "子块层数=父块+1");
    }

    @Test
    void topDirIncludeFiltersFirstLevelSubtrees() {
        // 一级目录白名单（模态口径，空 = 全部）：白名单外一级子树不产块、
        // 不下钻也不 LIST（缓存不进）——报告目录与静态残堆从根上挡在树外
        remote.addDirectory("/data", dir("CC"), dir("MR"), dir("2025"), dir("REPBL"));
        remote.addDirectory("/data/CC", dir("2026"));
        remote.addDirectory("/data/CC/2026", dir("9"));
        remote.addDirectory("/data/MR", dir("2026"));
        remote.addDirectory("/data/MR/2026", dir("9"));
        remote.addDirectory("/data/2025", file("stale.dcm"));
        remote.addDirectory("/data/REPBL", file("r1.pdf"));

        ChunkEnumerator.Enumeration result = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 3, 4, Collections.<String>emptySet(),
                new HashSet<>(Arrays.asList("CC", "MR")));

        assertEquals(Arrays.asList("CC/2026/9", "MR/2026/9"),
                pathsOf(result.getChunks()), "只有白名单内一级目录产块");
        assertEquals(new HashSet<>(Arrays.asList("/data", "/data/CC",
                        "/data/CC/2026", "/data/MR", "/data/MR/2026")),
                new HashSet<>(remote.listedDirs), "白名单外子树不 LIST（2025/REPBL 根下即断）");
        assertEquals(0, result.getLooseFileCount(), "白名单外散件不计 loose");
    }

    @Test
    void topDirIncludeMatchesCaseSensitivelyAndEmptyMeansAll() {
        // 精确等值、区分大小写：小写 cc 不命中 CC；空集 = 全部下钻（现网缺省）
        remote.addDirectory("/data", dir("CC"), dir("MR"));

        ChunkEnumerator.Enumeration miss = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 1, 1, Collections.<String>emptySet(),
                Collections.singleton("cc"));
        assertTrue(miss.getChunks().isEmpty(), "大小写敏感：cc ≠ CC");

        ChunkEnumerator.Enumeration all = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 1, 1, Collections.<String>emptySet(),
                Collections.<String>emptySet());
        assertEquals(Arrays.asList("CC", "MR"), pathsOf(all.getChunks()),
                "空白名单 = 全部下钻（与六参形态等价）");
    }

    @Test
    void topDirIncludeTakesPrecedenceOverSplitDrill() {
        // 白名单在根层先行：被滤掉的一级目录即便登记为 SPLIT 也不下钻
        remote.addDirectory("/data", dir("CC"), dir("2025"));
        remote.addDirectory("/data/2025", dir("x"));

        ChunkEnumerator.Enumeration result = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 1, 1,
                Collections.singleton("2025"), Collections.singleton("CC"));

        assertEquals(Collections.singletonList("CC"), pathsOf(result.getChunks()),
                "SPLIT 的 2025 不在白名单：不劈分不下钻，只产白名单内的 CC");
    }

    @Test
    void enumerationNeverDescendsIntoStudyLayer() {
        // chunkDepth=studyDirDepth 的医院：块层即检查层，枚举到块即止
        remote.addDirectory("/data", dir("A"), dir("B"));

        ChunkEnumerator.Enumeration result = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 1, 1, Collections.emptySet());

        assertEquals(Arrays.asList("A", "B"), pathsOf(result.getChunks()));
        assertEquals(Collections.singletonList("/data"), remote.listedDirs,
                "块内部（检查层）绝不 LIST");
    }

    @Test
    void cachedDirectoryListingsAreReusedUntilTtlExpires() {
        remote.addDirectory("/data", dir("A"));
        Set<String> noSplit = Collections.emptySet();

        enumerator.enumerate("xxx1", ENDPOINT, "/data", 1, 1, noSplit);
        enumerator.enumerate("xxx1", ENDPOINT, "/data", 1, 1, noSplit);
        assertEquals(1, remote.listCount("/data"),
                "时钟未走：同轮重复枚举命中缓存（根=短 TTL 10 分钟）");

        clock.advance(java.time.Duration.ofMinutes(11)); // 过 10 分钟短 TTL
        enumerator.enumerate("xxx1", ENDPOINT, "/data", 1, 1, noSplit);
        assertEquals(2, remote.listCount("/data"), "TTL 过期重新 LIST");
    }

    @Test
    void cacheCapacityEvictsOldEntryWithoutClearingOtherEndpoint() {
        ChunkEnumerationCache smallCache = new ChunkEnumerationCache(clock, 2);
        ChunkEnumerator bounded = new ChunkEnumerator(remote, smallCache,
                new SyncDiscoveryProperties(), clock, events);
        remote.addDirectory("/a", dir("chunk"));
        remote.addDirectory("/b", dir("chunk"));
        remote.addDirectory("/c", dir("chunk"));

        bounded.enumerate("xxx1", ENDPOINT, "/a", 1, 1, Collections.emptySet());
        bounded.enumerate("xxx3", OTHER_ENDPOINT, "/b", 1, 1, Collections.emptySet());
        bounded.enumerate("xxx1", ENDPOINT, "/c", 1, 1, Collections.emptySet());

        // 达到容量时只淘汰最早条目，另一个端点（医院）的缓存不应被连带重列。
        bounded.enumerate("xxx3", OTHER_ENDPOINT, "/b", 1, 1, Collections.emptySet());
        assertEquals(1, remote.listCount("/b"));
        bounded.enumerate("xxx1", ENDPOINT, "/a", 1, 1, Collections.emptySet());
        assertEquals(2, remote.listCount("/a"), "最早条目被逐项淘汰");
    }

    @Test
    void refreshingEntryReplacesOldVersionWithoutConsumingCapacity() {
        ChunkEnumerationCache smallCache = new ChunkEnumerationCache(clock, 2);
        Duration ttl = Duration.ofSeconds(1);
        AtomicInteger aLoads = new AtomicInteger();
        AtomicInteger bLoads = new AtomicInteger();
        AtomicInteger cLoads = new AtomicInteger();

        smallCache.getOrLoad("a", ttl, () -> listing(aLoads));
        smallCache.getOrLoad("b", ttl, () -> listing(bLoads));
        clock.advance(Duration.ofSeconds(2));
        smallCache.getOrLoad("a", ttl, () -> listing(aLoads));
        smallCache.getOrLoad("c", ttl, () -> listing(cLoads));

        // 刷新 a 只替换原条目，不额外占用一个淘汰槽位；b 才是最早的条目。
        smallCache.getOrLoad("a", ttl, () -> listing(aLoads));
        smallCache.getOrLoad("b", ttl, () -> listing(bLoads));
        assertEquals(2, aLoads.get());
        assertEquals(2, bLoads.get(), "刷新 a 后容量仍为 2，b 被逐项淘汰");
        assertEquals(1, cLoads.get());
    }

    private static ChunkEnumerationCache.DirectoryListing listing(AtomicInteger loads) {
        loads.incrementAndGet();
        return new ChunkEnumerationCache.DirectoryListing(Collections.emptyList(), 0);
    }

    @Test
    void historicalPathServesUnderLongTtlAfterShortWindowPasses() {
        // 历史年目录（不含当年段）长 TTL：根短窗过期后重列，年目录半小时间隔仍命中
        remote.addDirectory("/data", dir("2025"));
        remote.addDirectory("/data/2025", dir("8"));

        enumerator.enumerate("xxx1", ENDPOINT, "/data", 2, 3, Collections.emptySet());
        clock.advance(java.time.Duration.ofMinutes(30)); // 半小时：短 TTL 已过

        ChunkEnumerator.Enumeration again = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 2, 3, Collections.emptySet());
        assertEquals(Collections.singletonList("2025/8"), pathsOf(again.getChunks()));
        assertEquals(1, remote.listCount("/data/2025"),
                "历史年目录（长 TTL 4h）半小时间隔仍命中缓存");
        assertEquals(2, remote.listCount("/data"),
                "根（短 TTL）过期后重新 LIST");
    }

    @Test
    void ttlHonorsConfiguredSecondsForNonCalendarLayer() {
        // TTL 可配（缺省 600/14400 不动生产）：配 1s 后，cases 这类非日历层
        // （原长 TTL 4h 槽位）秒级过期重列——黑盒测试集"每例新建目录"
        // 秒级进枚举的前提；triage 只认枚举产物，枚举不吐新目录一切免谈
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setEnumerationShortTtlSeconds(1);
        properties.setEnumerationLongTtlSeconds(1);
        enumerator = new ChunkEnumerator(remote, cache, properties, clock, events);
        remote.addDirectory("/data", dir("cases"));
        remote.addDirectory("/data/cases", dir("E01-0001"));

        enumerator.enumerate("xxx1", ENDPOINT, "/data", 2, 3, Collections.emptySet());
        remote.addDirectory("/data/cases", dir("E01-0001"), dir("E02-0002"));

        clock.advance(java.time.Duration.ofSeconds(2));
        ChunkEnumerator.Enumeration again = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 2, 3, Collections.emptySet());

        assertEquals(Arrays.asList("cases/E01-0001", "cases/E02-0002"),
                pathsOf(again.getChunks()), "1s TTL：新用例目录重列后进枚举产物");
        assertEquals(2, remote.listCount("/data/cases"),
                "cases 层（长 TTL 槽位）同样被 1s 化");
    }

    @Test
    void nonPositiveTtlFallsBackToDefaults() {
        // 非正值各自回落缺省：不存在"配 0 关缓存"通道（深树每轮全量枚举）
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setEnumerationShortTtlSeconds(0);
        properties.setEnumerationLongTtlSeconds(-1);
        assertEquals(600, properties.getEnumerationShortTtlSeconds());
        assertEquals(14_400, properties.getEnumerationLongTtlSeconds());
    }

    @Test
    void directoryMtimePropagatesToChunkRef() {
        // v6.1.1 插队车道的输入：LIST 自带的目录 mtime 随块清单下发到
        // ChunkRef（块自己的 mtime，不是父层枚举路径的）；FTP 未提供 = null
        Instant monthFresh = Instant.parse("2026-09-07T08:41:00Z");
        remote.addDirectory("/data", dir("CC"), dir("MR"));
        remote.addDirectory("/data/CC", dir("2026", monthFresh));
        remote.addDirectory("/data/CC/2026", dir("9"));

        ChunkEnumerator.Enumeration result = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 3, 4, Collections.emptySet());

        ChunkRef month = result.getChunks().get(0);
        assertEquals("CC/2026/9", month.getPath());
        assertNull(month.getModifiedTime(),
                "中间层 2026 的 mtime 不串位——块只带自己的目录 mtime");
        // 换成块层自证：根下单层树，块目录 mtime 原样透传（字典序 06 在前）
        Instant dayFresh = Instant.parse("2026-09-07T09:00:00Z");
        remote.addDirectory("/flat", dir("20260907", dayFresh), dir("20260906"));
        ChunkEnumerator.Enumeration flat = enumerator.enumerate(
                "xxx1", ENDPOINT, "/flat", 1, 1, Collections.emptySet());
        assertNull(flat.getChunks().get(0).getModifiedTime(),
                "20260906 未提供 mtime（null）");
        assertEquals(dayFresh, flat.getChunks().get(1).getModifiedTime(),
                "20260907 带 mtime");
    }

    @Test
    void midLevelListFailureSkipsSubtreeOnly() {
        // P2-1 目录级隔离：中间层单目录 LIST 失败只跳过该子树，本轮其余
        // 块照常产出；目录级事件留痕（含相对路径与异常类型）；失败不进
        // 缓存——同一时钟立即重枚举即重试（缓存命中不会重 LIST）
        remote.addDirectory("/data", dir("CC"), dir("MR"));
        remote.addDirectory("/data/CC", dir("2026"));
        remote.addDirectory("/data/CC/2026", dir("8"));
        remote.addDirectory("/data/MR", dir("2026"));
        remote.addDirectory("/data/MR/2026", dir("9"));
        remote.failDirs.add("/data/CC/2026");

        ChunkEnumerator.Enumeration result = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 3, 4, Collections.emptySet());

        assertEquals(Collections.singletonList("MR/2026/9"),
                pathsOf(result.getChunks()), "CC 子树跳过，MR 子树照常产块");
        assertEquals(1, events.countOf(SyncEventTypes.ENUMERATION_DIR_FAILED));
        assertTrue(events.lastDetailOf(SyncEventTypes.ENUMERATION_DIR_FAILED)
                        .contains("dir=CC/2026"),
                "事件带相对目录路径: " + events.lastDetailOf(
                        SyncEventTypes.ENUMERATION_DIR_FAILED));

        remote.failDirs.clear(); // 故障恢复：同轮时钟重枚举即重试（无缓存负结果）
        ChunkEnumerator.Enumeration retry = enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 3, 4, Collections.emptySet());
        assertEquals(Arrays.asList("CC/2026/8", "MR/2026/9"),
                pathsOf(retry.getChunks()), "失败未进缓存：恢复后无需等 TTL");
        assertEquals(2, remote.listCount("/data/CC/2026"), "失败目录被重 LIST");
    }

    @Test
    void rootListFailureStillPropagatesHospitalLevel() {
        // 根层失败=医院级（端点/凭据/根不存在）：原样上抛，不吞成空枚举、
        // 不打目录级事件（医院级告警由 scan.failed 承载）
        remote.addDirectory("/data", dir("CC"));
        remote.failDirs.add("/data");

        assertThrows(IllegalStateException.class, () -> enumerator.enumerate(
                "xxx1", ENDPOINT, "/data", 3, 4, Collections.emptySet()));
        assertEquals(0, events.countOf(SyncEventTypes.ENUMERATION_DIR_FAILED),
                "根层失败不打目录级事件");
    }

    @Test
    void dirFailureEventThrottlesAndResetsOnSuccess() {
        // 节流对齐块级口径：首 1 次+每 50 次；成功即清零，再失败重新首告警。
        // 两个 TTL 都配 1s：cases 层落长 TTL 槽位，恢复轮的成功_listing 缓存
        // 4h 会挡住二次故障注入，必须让它秒级过期
        SyncDiscoveryProperties properties = new SyncDiscoveryProperties();
        properties.setEnumerationShortTtlSeconds(1);
        properties.setEnumerationLongTtlSeconds(1);
        enumerator = new ChunkEnumerator(remote, cache, properties, clock, events);
        remote.addDirectory("/data", dir("cases"));
        remote.addDirectory("/data/cases", dir("E01-0001"));
        remote.failDirs.add("/data/cases");

        for (int i = 0; i < 50; i++) {
            enumerator.enumerate("xxx1", ENDPOINT, "/data", 2, 3, Collections.emptySet());
            clock.advance(java.time.Duration.ofSeconds(2)); // 根短 TTL 过期，走真实 LIST
        }
        assertEquals(2, events.countOf(SyncEventTypes.ENUMERATION_DIR_FAILED),
                "首 1 次 + 第 50 次，中间静默");
        assertTrue(events.lastDetailOf(SyncEventTypes.ENUMERATION_DIR_FAILED)
                .contains("failCount=50"), "事件带累计次数");

        remote.failDirs.clear(); // 恢复：成功清零计数
        enumerator.enumerate("xxx1", ENDPOINT, "/data", 2, 3, Collections.emptySet());
        clock.advance(java.time.Duration.ofSeconds(2));
        remote.failDirs.add("/data/cases");
        clock.advance(java.time.Duration.ofSeconds(2));
        enumerator.enumerate("xxx1", ENDPOINT, "/data", 2, 3, Collections.emptySet());
        assertEquals(3, events.countOf(SyncEventTypes.ENUMERATION_DIR_FAILED),
                "成功清零后再失败=新的首告警");
        assertTrue(events.lastDetailOf(SyncEventTypes.ENUMERATION_DIR_FAILED)
                .contains("failCount=1"), "清零后从 1 重新计起");
    }

    // ==================== 夹具 ====================

    private static List<String> pathsOf(List<ChunkRef> chunks) {
        List<String> paths = new ArrayList<String>();
        for (ChunkRef chunk : chunks) {
            paths.add(chunk.getPath());
        }
        return paths;
    }

    private static RemoteFileSnapshot dir(String name) {
        return dir(name, null);
    }

    /** v6.1.1：带目录 mtime 的条目（LIST 自带；null = 服务端未提供） */
    private static RemoteFileSnapshot dir(String name, Instant mtime) {
        return new RemoteFileSnapshot(new RemoteFileKey("ftp1", name),
                new TreeSet<String>(), null, 0L, mtime, null, true);
    }

    private static RemoteFileSnapshot file(String name) {
        return new RemoteFileSnapshot(new RemoteFileKey("ftp1", name),
                new TreeSet<String>(), null, 1L, null, null, false);
    }

    /** 事件记录桩：按类型计数并保留最后一条 detail 供断言 */
    private static final class RecordingEvents implements SyncEventRepository {

        private final List<String> types = new ArrayList<>();
        private final Map<String, String> lastDetails = new HashMap<>();

        @Override
        public void record(Long jobId, String hospitalCode, String eventType, String detail) {
            types.add(eventType);
            lastDetails.put(eventType, detail);
        }

        int countOf(String eventType) {
            int count = 0;
            for (String type : types) {
                if (type.equals(eventType)) {
                    count++;
                }
            }
            return count;
        }

        String lastDetailOf(String eventType) {
            return String.valueOf(lastDetails.get(eventType));
        }
    }

    /** 只实现 listDirectory 的假仓储：记录每次 LIST 供缓存断言；
     *  failDirs 命中的目录抛异常（目录级失败注入） */
    private static final class FakeRemoteRepository implements RemoteFileRepository {

        private final Map<String, List<RemoteFileSnapshot>> directories = new HashMap<>();
        private final Map<String, Integer> listCounts = new HashMap<>();
        private final List<String> listedDirs = new ArrayList<>();
        final Set<String> failDirs = new HashSet<>();

        void addDirectory(String absolutePath, RemoteFileSnapshot... entries) {
            directories.put(absolutePath, Arrays.asList(entries));
        }

        int listCount(String absolutePath) {
            Integer count = listCounts.get(absolutePath);
            return count == null ? 0 : count;
        }

        @Override
        public List<RemoteFileSnapshot> listDirectory(FtpEndpoint endpoint, String absoluteDir) {
            listedDirs.add(absoluteDir);
            listCounts.merge(absoluteDir, 1, Integer::sum);
            if (failDirs.contains(absoluteDir)) {
                throw new IllegalStateException("注入的 LIST 故障: " + absoluteDir);
            }
            List<RemoteFileSnapshot> entries = directories.get(absoluteDir);
            return entries == null
                    ? Collections.<RemoteFileSnapshot>emptyList() : entries;
        }

        @Override
        public List<RemoteFileSnapshot> scanTree(FtpEndpoint endpoint, String remoteRoot,
                                                 int entryLimit) {
            throw new UnsupportedOperationException("枚举测试不走整树扫描");
        }

        @Override
        public RemoteFileRepository.DownloadSession openDownloadSession(FtpEndpoint endpoint) {
            throw new UnsupportedOperationException();
        }
    }
}
