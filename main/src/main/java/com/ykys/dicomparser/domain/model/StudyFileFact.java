package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.time.Instant;

/**
 * 发现层视角的单个远端文件事实（相对检查目录的路径 + FTP 报告的 mtime/大小）。
 * mtime 可能为 null（FTP 不返回或医院不信任），只作记录与观察参考，
 * 新文件证据判定只看路径是否新出现（见 SnapshotDiffService）。
 */
@Value
public class StudyFileFact {

    /** 相对检查目录的路径+文件名，分隔符 '/'，无前后斜杠 */
    String relativePath;

    Instant modifiedTime;

    long size;
}
