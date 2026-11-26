package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StudyFileFact;
import com.ykys.dicomparser.domain.model.StudyScan;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 检查目录归组策略（代码设计 4.4，PR-V2）：
 * 递归快照（相对端点根）按医院发现根 + 目录深度归组成"检查目录 → 文件事实"。
 * 深度 N：文件路径去掉发现根前缀后的第 1..N 段拼接 = 检查目录（台账 remote_study_root 口径，
 * 相对发现根、无前后斜杠）；不足 N+1 段的散落文件只计数不归组。
 * 深度逐院在 §21 #24 盘点后冻结，本策略不做任何按内容猜测的归并。
 */
@Component
public class StudyDirectoryPolicy {

    public StudyScan group(String hospitalCode,
                           String discoveryRoot,
                           int studyDirDepth,
                           List<RemoteFileSnapshot> scan) {
        if (studyDirDepth <= 0) {
            throw new IllegalArgumentException("studyDirDepth 必须为正数: " + studyDirDepth);
        }
        String prefix = discoveryRoot == null || discoveryRoot.isEmpty()
                ? "" : discoveryRoot + "/";
        Map<String, List<StudyFileFact>> studies = new TreeMap<String, List<StudyFileFact>>();
        int loose = 0;
        for (RemoteFileSnapshot entry : scan) {
            if (entry.isDirectory()) {
                // 检查层深度的目录建空桶（v3.11）：归组是文件驱动的，目录被清空后
                // 零文件条目、后续 diff 链路整体失明——REGISTERED 作业对源端清空
                // 零反应（E13）。空桶让"目录存在但无文件"可见；有文件时桶先建
                // 空再被文件填充，与原结果一致。中间层/更深层目录不建桶（检查
                // 目录必然以目录条目出现在其父清单里，不会只以孙辈文件暗示存在）。
                String dirWithin = stripPrefix(entry.getKey().getRemoteRelativePath(), prefix);
                if (dirWithin != null && !dirWithin.isEmpty()
                        && dirWithin.split("/").length == studyDirDepth
                        && !studies.containsKey(dirWithin)) {
                    studies.put(dirWithin, new ArrayList<StudyFileFact>());
                }
                continue;
            }
            String path = entry.getKey().getRemoteRelativePath();
            String within = stripPrefix(path, prefix);
            if (within == null) {
                continue; // 其他发现根/越界条目：本根不归组（多根共端点时由各自扫描处理）
            }
            String[] segments = within.split("/");
            if (segments.length <= studyDirDepth) {
                loose++; // 深度不足：躺在发现根或检查目录层本身上的文件
                continue;
            }
            StringBuilder root = new StringBuilder();
            for (int i = 0; i < studyDirDepth; i++) {
                if (i > 0) {
                    root.append('/');
                }
                root.append(segments[i]);
            }
            StringBuilder rel = new StringBuilder();
            for (int i = studyDirDepth; i < segments.length; i++) {
                if (i > studyDirDepth) {
                    rel.append('/');
                }
                rel.append(segments[i]);
            }
            List<StudyFileFact> facts = studies.get(root.toString());
            if (facts == null) {
                facts = new ArrayList<StudyFileFact>();
                studies.put(root.toString(), facts);
            }
            facts.add(new StudyFileFact(rel.toString(),
                    entry.getModifiedTime(), entry.getSize()));
        }
        return new StudyScan(hospitalCode, discoveryRoot, studies, loose);
    }

    /** 去掉发现根前缀；路径不在该根下返回 null（"" 表示就是根本身） */
    private static String stripPrefix(String path, String prefix) {
        if (prefix.isEmpty()) {
            return path;
        }
        if (!path.startsWith(prefix)) {
            return null;
        }
        return path.substring(prefix.length());
    }

    /**
     * 台账 root（相对发现根）→ 相对端点根口径（group 的逆运算）：
     * image360 source_document_path 与下载扫描根等消费侧统一走本方法拼回，
     * 不各自手写换算。discoveryRoot 空/空白 = 无发现根分层，恒等返回。
     */
    public static String prependDiscoveryRoot(String discoveryRoot,
                                              String rootRelativeToDiscovery) {
        String root = discoveryRoot == null ? "" : discoveryRoot
                .replace('\\', '/').replaceAll("^/+", "").replaceAll("/+$", "").trim();
        if (root.isEmpty()) {
            return rootRelativeToDiscovery;
        }
        return root + "/" + rootRelativeToDiscovery;
    }
}
