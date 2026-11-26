package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.common.RemoteScanException;
import com.ykys.dicomparser.common.RemoteScanLimitException;
import com.ykys.dicomparser.common.TransferVerificationException;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.TransferReceipt;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.port.RemoteFileRepository;
import org.apache.commons.net.ftp.FTPFile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/**
 * FTP 递归快照与下载适配器（代码设计 6.4 / 5.3）。
 * 一次扫描方法调用独占一个 FtpSession；下载按检查批开 DownloadSession，
 * 批内多文件复用同一条连接（F-06：每文件一次登录在十万文件/日级医院
 * 吃掉过半吞吐）；不通过 changeWorkingDirectory 猜测类型；
 * 符号链接与未知类型按策略拒绝；任一目录列举失败整个快照失败；
 * 结果按 RemoteFileKey 排序。条目的 candidateSeriesInstanceUids 为空——
 * v6 直扫无候选注入：candidateSeriesInstanceUids 恒为空集（归属由 6.3 解析后判定）。
 */
@Component
public class FtpBatchSnapshotAdapter implements RemoteFileRepository {

    private static final int MAX_DEPTH = 64;

    private final FtpSessionFactory sessionFactory;
    private final PathSafetyPolicy pathSafetyPolicy;
    private final com.ykys.dicomparser.application.support.SyncMetrics metrics;
    private final com.ykys.dicomparser.application.support.ScanProgress scanProgress;

    public FtpBatchSnapshotAdapter(FtpSessionFactory sessionFactory,
                                   PathSafetyPolicy pathSafetyPolicy,
                                   com.ykys.dicomparser.application.support.SyncMetrics metrics,
                                   com.ykys.dicomparser.application.support.ScanProgress scanProgress) {
        this.sessionFactory = sessionFactory;
        this.pathSafetyPolicy = pathSafetyPolicy;
        this.metrics = metrics;
        this.scanProgress = scanProgress;
    }

    @Override
    public List<RemoteFileSnapshot> scanTree(FtpEndpoint endpoint, String remoteRoot, int entryLimit) {
        if (entryLimit <= 0) {
            throw new RemoteScanException("扫描条目上限必须为正数: " + entryLimit);
        }
        String[] validated = scanPrefixWithinEndpoint(endpoint, remoteRoot);
        String endpointRoot = validated[0];
        String scanRoot = validated[1];
        // 键 = 相对端点根（代码设计 4.2），同一检查多次序列根扫描也不会键冲突
        String relativePrefix = relativePrefixWithin(endpointRoot, scanRoot);
        List<RemoteFileSnapshot> files = new ArrayList<>();
        long startNanos = System.nanoTime();
        try (FtpSession session = sessionFactory.open(endpoint)) {
            recurse(session, endpoint.getEndpointId(), scanRoot, relativePrefix, files, 1, entryLimit);
            metrics.increment("sync_ftp_list_total",
                    "endpoint=" + endpoint.getEndpointId(), "outcome=success");
        } catch (IOException e) {
            metrics.increment("sync_ftp_list_total",
                    "endpoint=" + endpoint.getEndpointId(), "outcome=failure");
            throw new RemoteScanException("快照扫描失败: " + scanRoot, e);
        }
        metrics.add("sync_ftp_list_entries", files.size(), "endpoint=" + endpoint.getEndpointId());
        metrics.add("sync_ftp_list_duration_ms",
                (System.nanoTime() - startNanos) / 1_000_000L,
                "endpoint=" + endpoint.getEndpointId());
        files.sort(Comparator.comparing(f -> f.getKey().getRemoteRelativePath()));
        return Collections.unmodifiableList(files);
    }

    @Override
    public List<RemoteFileSnapshot> listDirectory(FtpEndpoint endpoint, String absoluteDir) {
        // 单层枚举（v6.1 块枚举）：与 scanTree 同一套校验与键口径（相对端点根）——
        // 绝对目录规范化、端点根越界拒绝、./.. 过滤、符号链接/未知类型拒绝
        String[] validated = scanPrefixWithinEndpoint(endpoint, absoluteDir);
        String relativePrefix = relativePrefixWithin(validated[0], validated[1]);
        List<RemoteFileSnapshot> entries = new ArrayList<>();
        try (FtpSession session = sessionFactory.open(endpoint)) {
            for (FTPFile entry : session.listFiles(validated[1])) {
                String name = entry.getName();
                if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)) {
                    continue;
                }
                validateNameSegment(name, validated[1]);
                String relative = relativePrefix.isEmpty() ? name : relativePrefix + "/" + name;
                entries.add(toSnapshot(endpoint.getEndpointId(), validated[1], relative, entry));
            }
        } catch (IOException e) {
            throw new RemoteScanException("目录列举失败: " + absoluteDir, e);
        }
        entries.sort(Comparator.comparing(f -> f.getKey().getRemoteRelativePath()));
        return Collections.unmodifiableList(entries);
    }

    /** 扫描/列举目录相对端点根的路径前缀（无前导斜杠；端点根本身返回空串） */
    private static String relativePrefixWithin(String endpointRoot, String scanRoot) {
        if (scanRoot.equals(endpointRoot)) {
            return "";
        }
        if ("/".equals(endpointRoot)) {
            return scanRoot.substring(1); // 只去前导斜杠
        }
        return scanRoot.substring(endpointRoot.length() + 1);
    }

    /** 校验并折算扫描根：[0]=端点根，[1]=规范化后的绝对扫描根 */
    private String[] scanPrefixWithinEndpoint(FtpEndpoint endpoint, String remoteRoot) {
        String endpointRoot = validateAbsoluteDirectory(endpoint.getRemoteRoot());
        String scanRoot = validateAbsoluteDirectory(remoteRoot);
        boolean insideEndpointRoot = "/".equals(endpointRoot)
                || scanRoot.equals(endpointRoot)
                || scanRoot.startsWith(endpointRoot + "/");
        if (!insideEndpointRoot) {
            throw new RemoteScanException("扫描根越出端点根: " + scanRoot + " 不在 " + endpointRoot + " 内");
        }
        return new String[]{endpointRoot, scanRoot};
    }

    @Override
    public RemoteFileRepository.DownloadSession openDownloadSession(FtpEndpoint endpoint) {
        return new BatchDownloadSession(endpoint);
    }

    /**
     * 批下载会话（F-06）：一批一登录，首个下载触发惰性建连；
     * IO 失效（服务端空闲回收连接/中途断开）重连一次重传当前文件，
     * 再失败按原语义抛 TransferVerificationException——重连登录失败
     * 抛 InitialFtpException 走连接级故障策略，与单发下载一致。
     */
    private final class BatchDownloadSession implements RemoteFileRepository.DownloadSession {

        private final FtpEndpoint endpoint;
        private FtpSession session;

        BatchDownloadSession(FtpEndpoint endpoint) {
            this.endpoint = endpoint;
        }

        @Override
        public TransferReceipt download(RemoteFileSnapshot source, Path partFile) {
            String base = validateAbsoluteDirectory(endpoint.getRemoteRoot());
            String absolutePath = ("/".equals(base) ? "" : base) + "/"
                    + pathSafetyPolicy.normalizeRemoteRelativePath(
                            source.getKey().getRemoteRelativePath());
            try {
                return ensureOpen().downloadTo(absolutePath, partFile);
            } catch (IOException e) {
                closeSessionQuietly();
                try {
                    return ensureOpen().downloadTo(absolutePath, partFile);
                } catch (IOException retry) {
                    retry.addSuppressed(e);
                    throw new TransferVerificationException(
                            "下载失败（整批将重试）: " + absolutePath, retry);
                }
            }
        }

        private FtpSession ensureOpen() {
            if (session == null) {
                session = sessionFactory.open(endpoint);
            }
            return session;
        }

        private void closeSessionQuietly() {
            if (session != null) {
                session.close();
                session = null;
            }
        }

        @Override
        public void close() {
            closeSessionQuietly();
        }
    }

    private void recurse(FtpSession session, String endpointId, String absoluteDir,
                         String relativeDir, List<RemoteFileSnapshot> out, int depth,
                         int entryLimit) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new RemoteScanException("远端目录嵌套超过上限 " + MAX_DEPTH + ": " + absoluteDir);
        }
        if (out.size() > entryLimit) {
            // v6.1：超限从"整批拒绝"改为可恢复信号——调用方 SPLIT 劈子目录块
            throw new RemoteScanLimitException(
                    "远端扫描条目超过上限 " + entryLimit + ": " + absoluteDir, entryLimit);
        }
        FTPFile[] entries = session.listFiles(absoluteDir);
        // 进展心跳（外审 R10）：一个目录列举完成＝一个推进事实——块并行轮的
        // 停滞看门狗据此放行慢而正常的大检查；本线程无绑定时为空操作
        scanProgress.touch();
        for (FTPFile entry : entries) {
            String name = entry.getName();
            if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)) {
                continue;
            }
            validateNameSegment(name, absoluteDir);
            String relative = relativeDir.isEmpty() ? name : relativeDir + "/" + name;
            RemoteFileSnapshot snapshot = toSnapshot(endpointId, absoluteDir, relative, entry);
            if (snapshot.isDirectory()) {
                out.add(snapshot);
                if (out.size() > entryLimit) {
                    throw new RemoteScanLimitException(
                            "远端扫描条目超过上限 " + entryLimit + ": " + absoluteDir, entryLimit);
                }
                recurse(session, endpointId, absoluteDir + "/" + name, relative, out,
                        depth + 1, entryLimit);
            } else {
                out.add(snapshot);
                if (out.size() > entryLimit) {
                    throw new RemoteScanLimitException(
                            "远端扫描条目超过上限 " + entryLimit + ": " + absoluteDir, entryLimit);
                }
            }
        }
    }

    /**
     * FTPFile → 快照条目（递归与单层列举共用）。./.. 由调用方先行跳过；
     * SYMBOLIC_LINK / UNKNOWN 按配置拒绝，不盲目跟随（代码设计 6.4 步骤 4）。
     */
    private RemoteFileSnapshot toSnapshot(String endpointId, String listingDir,
                                          String relative, FTPFile entry) {
        if (entry.isDirectory()) {
            // 目录 mtime 供块枚举的插队车道消费（v6.2）；文件级判据不走目录条目
            return new RemoteFileSnapshot(
                    new RemoteFileKey(endpointId,
                            pathSafetyPolicy.normalizeRemoteRelativePath(relative)),
                    new TreeSet<String>(),
                    listingDir,
                    0L,
                    toModifiedTime(entry),
                    null,
                    true);
        }
        if (entry.isFile()) {
            return new RemoteFileSnapshot(
                    new RemoteFileKey(endpointId,
                            pathSafetyPolicy.normalizeRemoteRelativePath(relative)),
                    new TreeSet<String>(),
                    listingDir,
                    entry.getSize(),
                    toModifiedTime(entry),
                    null, // 远端摘要：只有医院端明确提供且经验证可信时才由聚合方补充
                    false);
        }
        throw new RemoteScanException("远端存在符号链接或未知类型条目，整批拒绝: "
                + listingDir + "/" + entry.getName() + " type=" + entry.getType());
    }

    /**
     * FTPFile.getTimestamp 的时区语义依赖服务器返回值；此转换只用于
     * 可信 mtime 静默/比较判据，是否可信由医院 Profile 决定，不影响键与大小。
     */
    private Instant toModifiedTime(FTPFile entry) {
        return entry.getTimestamp() == null
                ? null
                : entry.getTimestamp().toInstant();
    }

    /** 校验绝对远端目录：反斜杠统一、折叠斜杠、保留单个前导斜杠、拒绝 .. 与控制字符；"/" 合法 */
    private String validateAbsoluteDirectory(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new RemoteScanException("远端根目录为空");
        }
        String candidate = raw.replace('\\', '/');
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (c == '\0' || c == '\n' || c == '\r' || c < 0x20 || c == 0x7f) {
                throw new RemoteScanException("远端根目录含控制字符: " + raw);
            }
        }
        if (candidate.replaceAll("/+", "").isEmpty()) {
            return "/"; // 服务器根
        }
        try {
            // 规范化段（去前导/重复斜杠）后再加回单个前导斜杠
            return "/" + pathSafetyPolicy.normalizeRemoteDirectory(candidate);
        } catch (IllegalArgumentException e) {
            throw new RemoteScanException("远端根目录非法: " + raw + " -> " + e.getMessage());
        }
    }

    private void validateNameSegment(String name, String absoluteDir) {
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0
                || "..".equals(name)) {
            throw new RemoteScanException("远端文件名含非法成分: " + absoluteDir + "/" + name);
        }
    }
}
