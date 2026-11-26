package com.ykys.dicomparser.domain.model;

import com.ykys.dicomparser.common.IntegrityDigest;
import lombok.Value;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.SortedMap;

/**
 * 一次 FTP 递归扫描得到的批次快照（代码设计 4.2，v6 6.4）。
 * 只能证明“本次观察窗口稳定”，禁止命名或注释为 sourceComplete / 源端完成。
 */
@Value
public class BatchSnapshot {

    /** v6 台账作业键（原 ExamKey 随介质表退场） */
    StudyJobKey jobKey;

    /** 检查目录（相对端点根）——v6 扫描根与最终路径推导的基准 */
    String remoteStudyRoot;

    /** 按 RemoteFileKey 排序，扫描方必须已排序生成 */
    SortedMap<RemoteFileKey, RemoteFileSnapshot> files;

    Instant observedAt;

    /** 快照内普通文件数量（目录项不计） */
    public long fileCount() {
        return files.values().stream().filter(f -> !f.isDirectory()).count();
    }

    /**
     * 普通文件中最新的 mtime；任一文件缺 mtime 或无文件时返回 empty。
     * 供可信 mtime 静默判据使用：不可信医院不得调用本方法下结论。
     */
    public Optional<Instant> latestModifiedTime() {
        return files.values().stream()
                .filter(f -> !f.isDirectory())
                .map(RemoteFileSnapshot::getModifiedTime)
                .filter(t -> t != null)
                .max(Instant::compareTo);
    }

    /**
     * 规范化快照摘要：路径 + 大小恒参与；可信 mtime 与可信远端摘要按参数参与。
     * 供 SourceObservationRegistry 跨调度比较使用（代码设计 6.2）。
     */
    public String digest(boolean trustedModifiedTime) {
        StringBuilder sb = new StringBuilder();
        for (RemoteFileSnapshot f : files.values()) {
            if (f.isDirectory()) {
                continue;
            }
            sb.append(f.getKey().getRemoteRelativePath())
              .append('|').append(f.getSize());
            if (trustedModifiedTime) {
                sb.append('|').append(f.getModifiedTime());
            }
            if (f.getRemoteDigest() != null) {
                sb.append('|').append(f.getRemoteDigest());
            }
            sb.append('\n');
        }
        return IntegrityDigest.sha256(sb.toString().getBytes(StandardCharsets.UTF_8));
    }
}
