package com.ykys.dicomparser.application.discovery;

import com.ykys.dicomparser.config.SyncDiscoveryProperties;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.port.RemoteFileRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 块枚举器（v6.1）：从发现根走活树到第 chunkDepth 层产出块清单。
 * 中间层列表走 TTL 缓存；status=SPLIT 的块下钻一层继续枚举
 * （劈分把消化责任交给子块，父块本身不再扫描）。
 * 枚举层文件计入 loose 观测（深度 &lt; studyDirDepth，与整树扫描口径一致）。
 * 一级目录白名单（top-dir-include）在根层过滤：白名单外的一级子树
 * 不下钻、不 LIST（缓存不进），报告目录与静态残堆从根上挡在树外。
 * 中间层单目录 LIST 失败只跳过该子树（本轮其余块照常，失败不进缓存
 * 下轮自然重试）；根层失败仍医院级上抛——端点/凭据/根不存在是全院信号。
 */
@Component
public class ChunkEnumerator {

    private static final Logger log = LoggerFactory.getLogger(ChunkEnumerator.class);

    private final RemoteFileRepository remoteFileRepository;
    private final ChunkEnumerationCache cache;
    private final SyncDiscoveryProperties properties;
    private final Clock clock;
    private final SyncEventRepository eventRepository;

    /** 目录级失败节流计数（键=缓存键）：首 1 次+每 50 次打事件，成功即清零 */
    private final ConcurrentHashMap<String, AtomicInteger> dirFailureCounts =
            new ConcurrentHashMap<String, AtomicInteger>();

    public ChunkEnumerator(RemoteFileRepository remoteFileRepository,
                           ChunkEnumerationCache cache,
                           SyncDiscoveryProperties properties, Clock clock,
                           SyncEventRepository eventRepository) {
        this.remoteFileRepository = remoteFileRepository;
        this.cache = cache;
        this.properties = properties;
        this.clock = clock;
        this.eventRepository = eventRepository;
    }

    /** 兼容形态：不带一级目录白名单（空集 = 全部下钻） */
    public Enumeration enumerate(String hospitalCode, FtpEndpoint endpoint,
                                 String rootAbsolute, int chunkDepth,
                                 int studyDirDepth, Set<String> splitChunkPaths) {
        return enumerate(hospitalCode, endpoint, rootAbsolute, chunkDepth,
                studyDirDepth, splitChunkPaths, Collections.<String>emptySet());
    }

    /**
     * @param topDirInclude 发现根下一级目录白名单：空集 = 全部下钻（现网缺省）；
     *                      配置后白名单外的一级子树不下钻也不 LIST（列举缓存
     *                      不进）。匹配为目录名精确等值、区分大小写。
     */
    public Enumeration enumerate(String hospitalCode, FtpEndpoint endpoint,
                                 String rootAbsolute, int chunkDepth,
                                 int studyDirDepth, Set<String> splitChunkPaths,
                                 Set<String> topDirInclude) {
        Set<String> include = topDirInclude == null
                ? Collections.<String>emptySet() : topDirInclude;
        List<ChunkRef> chunks = new ArrayList<ChunkRef>();
        int loose = walk(hospitalCode, endpoint, rootAbsolute, "", 0, chunkDepth,
                studyDirDepth, splitChunkPaths, include, chunks);
        chunks.sort(Comparator.comparing(ChunkRef::getPath));
        return new Enumeration(Collections.unmodifiableList(chunks), loose);
    }

    /**
     * @return 本子树枚举层 loose 文件数（含下层递归）；块清单累加进 chunks
     */
    private int walk(String hospitalCode, FtpEndpoint endpoint, String absoluteDir,
                     String relativeDir, int depth, int chunkDepth, int studyDirDepth,
                     Set<String> splitChunkPaths, Set<String> topDirInclude,
                     List<ChunkRef> chunks) {
        if (depth >= studyDirDepth) {
            return 0; // 防御：枚举永不深入检查层（块深≤检查深由启动校验保证）
        }
        ChunkEnumerationCache.DirectoryListing listing;
        try {
            listing = cache.getOrLoad(cacheKey(endpoint, absoluteDir),
                    ttlFor(relativeDir), () -> listOnce(endpoint, absoluteDir));
        } catch (RuntimeException e) {
            if (depth == 0) {
                throw e; // 根层失败=医院级（端点/凭据/根不存在），维持整轮失败语义
            }
            noteDirectoryFailure(hospitalCode, endpoint, absoluteDir,
                    relativeDir, e);
            return 0; // 跳过该子树本轮；失败未进缓存，下轮重试
        }
        dirFailureCounts.remove(cacheKey(endpoint, absoluteDir)); // 成功即清零
        if (depth == 0 && !topDirInclude.isEmpty()) {
            // 生效可观测面（复审 20260914-续）：目录名拼错（如 ct≠CT，区分大小写）
            // 为静默半生效，启动校验只拦语法不拦语义——根层命中数给直接读数；
            // 命中 0 且根有目录 = 疑似全拼错（本轮零块产出），升级 warn
            int rootDirs = listing.getDirectories().size();
            int hits = 0;
            for (ChunkEnumerationCache.DirectoryEntry entry : listing.getDirectories()) {
                if (topDirInclude.contains(entry.getName())) {
                    hits++;
                }
            }
            if (hits == 0 && rootDirs > 0) {
                log.warn("hospital={} 一级目录白名单命中 0/{}（{}）——目录名疑似拼错（区分大小写）",
                        hospitalCode, rootDirs, topDirInclude);
            } else {
                log.debug("hospital={} 一级目录白名单命中 {}/{}（{}）",
                        hospitalCode, hits, rootDirs, topDirInclude);
            }
        }
        int loose = listing.getFileCount();
        for (ChunkEnumerationCache.DirectoryEntry entry : listing.getDirectories()) {
            String name = entry.getName();
            if (depth == 0 && !topDirInclude.isEmpty() && !topDirInclude.contains(name)) {
                continue; // 一级白名单：白名单外子树不下钻不产块（连 LIST 都不发生）
            }
            String relative = relativeDir.isEmpty() ? name : relativeDir + "/" + name;
            boolean split = splitChunkPaths.contains(relative);
            if (split || depth + 1 >= chunkDepth) {
                if (split) {
                    // 劈分下钻：子目录是更深层的块（子块自身可能再 SPLIT，递归同规则）
                    loose += walk(hospitalCode, endpoint, absoluteDir + "/" + name, relative,
                            depth + 1, chunkDepth, studyDirDepth, splitChunkPaths,
                            topDirInclude, chunks);
                } else {
                    chunks.add(new ChunkRef(relative, depth + 1, entry.getModifiedTime()));
                }
            } else {
                loose += walk(hospitalCode, endpoint, absoluteDir + "/" + name, relative,
                        depth + 1, chunkDepth, studyDirDepth, splitChunkPaths,
                        topDirInclude, chunks);
            }
        }
        return loose;
    }

    private ChunkEnumerationCache.DirectoryListing listOnce(FtpEndpoint endpoint,
                                                            String absoluteDir) {
        List<ChunkEnumerationCache.DirectoryEntry> directories =
                new ArrayList<ChunkEnumerationCache.DirectoryEntry>();
        int files = 0;
        for (RemoteFileSnapshot entry : remoteFileRepository.listDirectory(endpoint, absoluteDir)) {
            if (entry.isDirectory()) {
                directories.add(new ChunkEnumerationCache.DirectoryEntry(
                        lastSegment(entry), entry.getModifiedTime()));
            } else {
                files++;
            }
        }
        directories.sort(Comparator.comparing(
                ChunkEnumerationCache.DirectoryEntry::getName));
        return new ChunkEnumerationCache.DirectoryListing(directories, files);
    }

    /** 单层列举的键即段名（相对所列目录） */
    private static String lastSegment(RemoteFileSnapshot entry) {
        String path = entry.getKey().getRemoteRelativePath();
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private String cacheKey(FtpEndpoint endpoint, String absoluteDir) {
        return endpoint.getEndpointId() + "|" + absoluteDir;
    }

    /** 目录级失败节流（对齐块级口径）：首 1 次+每 50 次打事件留痕 */
    private void noteDirectoryFailure(String hospitalCode, FtpEndpoint endpoint,
                                      String absoluteDir, String relativeDir,
                                      RuntimeException e) {
        int fails = dirFailureCounts.computeIfAbsent(cacheKey(endpoint, absoluteDir),
                k -> new AtomicInteger()).incrementAndGet();
        if (fails == 1 || fails % 50 == 0) {
            eventRepository.record(null, hospitalCode, SyncEventTypes.ENUMERATION_DIR_FAILED,
                    "dir=" + relativeDir + " reason=" + e.getClass().getSimpleName()
                            + " failCount=" + fails);
        }
    }

    /** 根与含当年年份段的路径短 TTL（新鲜数据落点），历史路径长 TTL——
     *  双值可配（enumeration-short/long-ttl-seconds，缺省 10 分钟/4 小时；
     *  非日历路径（如测试树 cases 层）落长 TTL 槽位，配小即秒级重列） */
    private Duration ttlFor(String relativeDir) {
        if (relativeDir.isEmpty()) {
            return Duration.ofSeconds(properties.getEnumerationShortTtlSeconds());
        }
        String currentYear = String.valueOf(LocalDate.now(clock).getYear());
        for (String segment : relativeDir.split("/")) {
            if (currentYear.equals(segment)) {
                return Duration.ofSeconds(properties.getEnumerationShortTtlSeconds());
            }
        }
        return Duration.ofSeconds(properties.getEnumerationLongTtlSeconds());
    }

    /** 枚举产物的一个块：相对发现根路径 + 层数（1 起；SPLIT 劈深后为更深层）
     *  + LIST 自带的目录 mtime（FTP 未提供时 null，分诊插队车道弃用） */
    public static final class ChunkRef {

        private final String path;
        private final int depth;
        private final Instant modifiedTime;

        ChunkRef(String path, int depth) {
            this(path, depth, null);
        }

        ChunkRef(String path, int depth, Instant modifiedTime) {
            this.path = path;
            this.depth = depth;
            this.modifiedTime = modifiedTime;
        }

        public String getPath() {
            return path;
        }

        public int getDepth() {
            return depth;
        }

        public Instant getModifiedTime() {
            return modifiedTime;
        }
    }

    /** 枚举结果：字典序排序的块清单 + 枚举层 loose 文件数（观测口径） */
    public static final class Enumeration {

        private final List<ChunkRef> chunks;
        private final int looseFileCount;

        Enumeration(List<ChunkRef> chunks, int looseFileCount) {
            this.chunks = chunks;
            this.looseFileCount = looseFileCount;
        }

        public List<ChunkRef> getChunks() {
            return chunks;
        }

        public int getLooseFileCount() {
            return looseFileCount;
        }
    }
}
