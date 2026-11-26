package com.ykys.syncmonitor.collect.model;

import java.util.List;

/**
 * SeaweedFS 集群存储状态（口径 = master /dir/status 的 Topology 槽位）。
 *
 * <p>水位双轨：本模型只承载"卷槽位"口径（Topology Max/Free，8 月事故即 Free=0）；
 * 字节口径（挂载端 statfs 报告，不保证等于底层物理余量）由 StorageData.filesystems 承载，
 * 页面并列对照——槽位是卷配额口径，卷数多寡不代表空间可用性。
 * 不逐台轮询 volume server（生产分散九台存储机，不归监控责任田）。
 */
public class SeaweedData {

    /** master 是否有主（/cluster/status 能选出当任 Leader） */
    public boolean leaderOk;
    /** 当任 Leader 地址（host:port） */
    public String leader;
    /** 集群卷槽位总数（Topology.Max） */
    public long slotMax;
    /** 集群可用卷槽位（Topology.Free；8 月事故形态 = 0，写入将失败） */
    public long slotFree;
    /** DataNodes 在册台数（Topology 递归数出，只计数不取卷数） */
    public Integer dataNodes;
    /** 采集时的降级说明；随结果一起缓存 */
    public List<String> notes;
}
