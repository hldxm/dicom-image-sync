package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.time.Instant;
import java.util.SortedSet;

/**
 * 单个远端文件/目录的快照条目（代码设计 4.2）。
 * modifiedTime：FTP 不提供时为 null，可信性由医院 Profile 的 source-fingerprint 决定。
 * remoteDigest：只有医院端明确提供且经验证可信时才允许非空。
 * directory=true 表示目录占位条目，目录项不计入文件数量比较。
 */
@Value
public class RemoteFileSnapshot {

    RemoteFileKey key;

    /** DWD 中指向该路径（含祖先目录）的全部候选 Series UID，已排序去重 */
    SortedSet<String> candidateSeriesInstanceUids;

    /** DWD SERIESPATH 原值（生成该文件的候选集时使用） */
    String seriesPath;

    long size;

    Instant modifiedTime;

    String remoteDigest;

    boolean directory;
}
