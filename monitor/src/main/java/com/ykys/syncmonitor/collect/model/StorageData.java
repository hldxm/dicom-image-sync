package com.ykys.syncmonitor.collect.model;

import java.util.List;

/** 存储水位页数据。 */
public class StorageData {

    public String mode;
    public String generatedAt;

    /** live 模式下查询降级的提示（页面黄条展示），mock 恒为空 */
    public List<String> warnings;
    public List<FsUsage> filesystems;
    /** 各院累计占用（GB），横向条形 */
    public List<NameValue> shares;
    public Projection projection;
    /** SeaweedFS 集群状态（sync-monitor.seaweed.enabled=true 时采集；mock 恒有演示数据） */
    public SeaweedData cluster;
    /** 存储写入可用性探针（live：WriteProbeService 最新一轮写/删实测；mock 演示健康结果） */
    public WriteProbeData probe;

    public static class FsUsage {
        public String mount;
        public String filesystemType;
        public String source;
        public double totalGb;
        public double usedGb;
        public double freeGb;
        public double percent;
        public int redline;
        public int warnline;
    }

    public static class Projection {
        /** 未取得可靠趋势时为 null，不以 0 天冒充已满。 */
        public Double daysLeft;
        public Double usedPercent;
        public Double growthGbPerDay7d;
        public int sampleCount;
        public Double observedHours;
        public String sampledFrom;
        public String sampledTo;
        public String status;
        public String note;
    }
}
