package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 一轮扫描归组后的检查目录快照（代码设计 4.4）：
 * key = 检查目录（相对医院发现根的路径，台账 remote_study_root 口径），
 * value = 该目录下的全部文件事实。归组规则由 StudyDirectoryPolicy 冻结。
 */
@Value
public class StudyScan {

    String hospitalCode;

    /** 医院发现根（端点内绝对路径），归组基准 */
    String discoveryRoot;

    /** 检查目录 → 文件事实（按路径排序） */
    Map<String, List<StudyFileFact>> studies;

    /** 归不进任何检查目录的散落文件数（如直接躺在发现根下的文件），只计数入事件 */
    int looseFileCount;

    /** 本轮扫描到的最大检查目录路径（字典序），水位推进候选 */
    public Optional<String> maxStudyRoot() {
        return studies.keySet().stream().max(String::compareTo);
    }

    public int totalFiles() {
        return studies.values().stream().mapToInt(List::size).sum();
    }
}
