package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import lombok.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 前后两次快照比较（代码设计 4.2 / 6.4）。
 * 判据：文件键集合一致；每文件大小一致；mtime 只有判定可信时才参与；
 * 存在可信远端摘要时摘要必须参与（摘要不同即源已变化）；目录项不计入。
 * 结论字段固定命名 observedWindowStable——只能证明两次遍历之间稳定，
 * 不得出现 sourceComplete 一类过度承诺命名。
 */
@Component
public class BatchStabilityPolicy {

    public StabilityDecision compare(BatchSnapshot before, BatchSnapshot after, boolean trustedModifiedTime) {
        List<String> differences = new ArrayList<>();

        Map<RemoteFileKey, RemoteFileSnapshot> beforeFiles = regularFilesOf(before);
        Map<RemoteFileKey, RemoteFileSnapshot> afterFiles = regularFilesOf(after);

        Set<RemoteFileKey> added = new TreeSet<>(
                java.util.Comparator.comparing(RemoteFileKey::toString));
        added.addAll(afterFiles.keySet());
        added.removeAll(beforeFiles.keySet());
        for (RemoteFileKey key : added) {
            differences.add("新增: " + key.getRemoteRelativePath());
        }

        Set<RemoteFileKey> removed = new TreeSet<>(
                java.util.Comparator.comparing(RemoteFileKey::toString));
        removed.addAll(beforeFiles.keySet());
        removed.removeAll(afterFiles.keySet());
        for (RemoteFileKey key : removed) {
            differences.add("消失: " + key.getRemoteRelativePath());
        }

        Set<RemoteFileKey> common = new LinkedHashSet<>(beforeFiles.keySet());
        common.retainAll(afterFiles.keySet());
        for (RemoteFileKey key : common) {
            RemoteFileSnapshot b = beforeFiles.get(key);
            RemoteFileSnapshot a = afterFiles.get(key);
            if (b.getSize() != a.getSize()) {
                differences.add("大小变化: " + key.getRemoteRelativePath()
                        + " " + b.getSize() + " -> " + a.getSize());
            }
            if (trustedModifiedTime) {
                if (b.getModifiedTime() == null || a.getModifiedTime() == null) {
                    // mtime 被判定可信却缺失：无法证明稳定，宁可判不稳定
                    differences.add("mtime 缺失: " + key.getRemoteRelativePath());
                } else if (!b.getModifiedTime().equals(a.getModifiedTime())) {
                    differences.add("mtime 变化: " + key.getRemoteRelativePath());
                }
            }
            String bd = b.getRemoteDigest();
            String ad = a.getRemoteDigest();
            if (bd != null || ad != null) {
                if (bd == null || ad == null || !bd.equals(ad)) {
                    // 快照只在可信时携带摘要：单侧缺失或不同都视为源文件变化
                    differences.add("远端摘要变化: " + key.getRemoteRelativePath());
                }
            }
        }

        return new StabilityDecision(differences.isEmpty(), differences,
                before.getObservedAt(), after.getObservedAt());
    }

    /** 目录项不计入文件数量比较（代码设计 4.2）；目录遍历失败在上游已是整批失败 */
    private Map<RemoteFileKey, RemoteFileSnapshot> regularFilesOf(BatchSnapshot snapshot) {
        Map<RemoteFileKey, RemoteFileSnapshot> files = new java.util.HashMap<>();
        for (Map.Entry<RemoteFileKey, RemoteFileSnapshot> entry : snapshot.getFiles().entrySet()) {
            if (!entry.getValue().isDirectory()) {
                files.put(entry.getKey(), entry.getValue());
            }
        }
        return files;
    }

    @Value
    public static class StabilityDecision {

        /** 只表示两次遍历之间的本次观察窗口稳定 */
        boolean observedWindowStable;

        List<String> differences;

        Instant observedAtBefore;

        Instant observedAtAfter;
    }
}
