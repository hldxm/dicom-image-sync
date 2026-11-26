package com.ykys.syncmonitor.collect.model;

import java.util.List;

/** 医院详情页数据。 */
public class HospitalDetailData {

    public String code;
    public String name;
    /** live 模式下查询降级的提示（页面黄条展示），mock 恒为空 */
    public List<String> warnings;
    /** 台账 14 态官方中文标签 × 数量（只列数量 > 0 的态，按链路时序定序） */
    public List<NameValue> stateCounts;
    /** 成功 / 执行中 / 无影像 / 失败 四类汇总（环图与图例顺序） */
    public List<NameValue> categoryCounts;
    /** [tsMillis, pending] 近 7 天逐小时积压曲线 */
    public List<long[]> backlogSeries;
    public List<ThroughputDay> daily;
    public List<NameValue> failureReasons;
    /** 失败文件存量（文件级终局，sync_artifact.state=FAILED；= 失败原因分布合计） */
    public Integer failedFiles;
    public ChunkProgress scan;

    public static class ThroughputDay {
        public String day;
        public long discovered;
        public long completed;
        public long files;
        public double bytesGb;
    }

    public static class ChunkProgress {
        public Long done;
        public Long total;
        public Long failed;
        public double etaHours;
        /** 最近一次扫描推进时刻（last_ok，"MM-dd HH:mm"）；无记录为 null */
        public String lastOk;
    }
}
