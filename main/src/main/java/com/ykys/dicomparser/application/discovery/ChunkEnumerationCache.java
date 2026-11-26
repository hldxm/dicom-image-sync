package com.ykys.dicomparser.application.discovery;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 块枚举的目录列表缓存（v6.1，进程内）。深树医院逐轮枚举要 LIST
 * 根/模态/年三层共几十个目录——新鲜路径短 TTL、历史路径长 TTL
 * （enumeration-short/long-ttl-seconds 可配，缺省 10 分钟/4 小时），
 * 均摊后每轮个位数 LIST。缓存只省"目录存在性"的枚举 LIST；
 * 块内扫描（文件内容比对）永不走缓存，防漏不依赖缓存新鲜度：
 * 新块最迟在 TTL 过期后被枚举到，老块内变化由和解重扫兜底。
 */
@Component
public class ChunkEnumerationCache {

    /** 上限护栏：超过后逐项淘汰，避免一个大院清空所有医院的热缓存 */
    private static final int DEFAULT_MAX_ENTRIES = 20_000;

    private final Clock clock;
    private final int maxEntries;

    /**
     * 一个键只保留一个快照，淘汰顺序和快照更新在同一把锁下完成。
     * 这样 TTL 刷新不会在辅助队列里留下旧快照，也不会让旧目录列表被队列强引用。
     */
    private final Map<String, Cached> cache = new LinkedHashMap<String, Cached>();

    /** 生产入口：类里有两个构造器时 Spring 不会自动挑这个，必须显式标注，
     *  否则组件扫描回落无参实例化，主工程启动即 NoSuchMethodException。 */
    @Autowired
    public ChunkEnumerationCache(Clock clock) {
        this(clock, DEFAULT_MAX_ENTRIES);
    }

    /** 包可见构造器供小容量测试验证逐项淘汰语义。 */
    ChunkEnumerationCache(Clock clock, int maxEntries) {
        this.clock = clock;
        this.maxEntries = maxEntries <= 0 ? DEFAULT_MAX_ENTRIES : maxEntries;
    }

    public DirectoryListing getOrLoad(String key, Duration ttl, Supplier<DirectoryListing> loader) {
        Instant now = clock.instant();
        synchronized (cache) {
            Cached hit = cache.get(key);
            if (hit != null && Duration.between(hit.cachedAt, now).compareTo(ttl) < 0) {
                return hit.listing;
            }
        }

        DirectoryListing fresh = loader.get();
        synchronized (cache) {
            // 加载在锁外执行；若并发线程已经完成了更新，保留它较新的快照。
            Cached current = cache.get(key);
            if (current != null
                    && Duration.between(current.cachedAt, now).compareTo(ttl) < 0) {
                return current.listing;
            }
            cache.remove(key);
            cache.put(key, new Cached(fresh, now));
            Iterator<Map.Entry<String, Cached>> entries = cache.entrySet().iterator();
            while (cache.size() > maxEntries && entries.hasNext()) {
                entries.next();
                entries.remove();
            }
        }
        return fresh;
    }

    /**
     * 单层列表视图：排序的子目录条目（段名 + 目录 mtime）+ 文件计数
     * （枚举层文件均为 loose 观测项）。mtime 随列表快照同进同出缓存——
     * 缓存命中拿到的是 TTL 窗口开始时的目录指纹，这是插队车道检出延迟
     * 的上限来源（当年路径 10 分钟、历史路径 4 小时）。
     */
    public static final class DirectoryListing {

        private final List<DirectoryEntry> directories;
        private final int fileCount;

        public DirectoryListing(List<DirectoryEntry> directories, int fileCount) {
            this.directories = Collections.unmodifiableList(directories);
            this.fileCount = fileCount;
        }

        public List<DirectoryEntry> getDirectories() {
            return directories;
        }

        public int getFileCount() {
            return fileCount;
        }
    }

    /** 目录条目：段名 + LIST 自带的目录 mtime（FTP 未提供时 null） */
    public static final class DirectoryEntry {

        private final String name;
        private final Instant modifiedTime;

        public DirectoryEntry(String name, Instant modifiedTime) {
            this.name = name;
            this.modifiedTime = modifiedTime;
        }

        public String getName() {
            return name;
        }

        public Instant getModifiedTime() {
            return modifiedTime;
        }
    }

    private static final class Cached {

        private final DirectoryListing listing;
        private final Instant cachedAt;

        private Cached(DirectoryListing listing, Instant cachedAt) {
            this.listing = listing;
            this.cachedAt = cachedAt;
        }
    }

}
