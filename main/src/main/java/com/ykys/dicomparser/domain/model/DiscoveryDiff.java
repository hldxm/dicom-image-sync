package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一轮扫描与台账比对的结果（代码设计 4.4 / 9.1）：
 * 新目录（水位外且台账无行）→ 入账 DISCOVERED；
 * 已知目录新路径文件 → 按状态分流（REGISTERED→APPENDING / 复活 / 只补 artifact+重置锚点）；
 * 未变化目录 → stable_since 为空时锚定本轮时间。
 * 同路径不同 mtime/size 不算新证据（pathReuse 计数），内容冲突由下载段 SHA-256/no-replace 把守。
 */
@Value
public class DiscoveryDiff {

    /** 新检查目录 → 全部文件事实 */
    Map<String, List<StudyFileFact>> newStudies;

    /** 已知目录 → 新路径文件事实（不含 QUARANTINED/CANCELLED 目录——那两态不自动处理） */
    Map<String, List<StudyFileFact>> changedStudies;

    /** 已知且本轮无新文件的目录（候选锚定名单） */
    List<String> unchangedRoots;

    /** 已知但被策略排除的目录数（QUARANTINED/CANCELLED 收到新文件） */
    int manuallyHeldCount;

    /** 同路径不同 mtime/size 的文件数（只观察不处理） */
    int pathReuseCount;

    /**
     * 源删除名工件同名回归的触发目录（2026-09-23 审 F1）：FAILED/SOURCE_VANISHED
     * 的路径在快照里重新出现（出现本身即复位证据，mtime/size 是否变化不影响判据），
     * 且目录无任何新路径、作业停 REGISTERED——changedStudies 的载荷=回归文件事实
     * （非 freshPaths）。落账侧 CAS 转 APPENDING 后经 ODKU 把工件复位 PENDING
     * 重走下载。有新路径并存时不进本集合：载荷=freshPaths（正常追加），回归工件
     * 由下载轮 skipFailedArtifacts 复位（既有窗口）。
     */
    Set<String> vanishedReappearedRoots;
}
