package com.ykys.syncmonitor.collect.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 服务状态页吞吐趋势：整机磁盘读写 + 网络收发四条速率序列的三档载荷
 * （raw=10 秒原始 24h / minute=1 分钟 avg 14d / hour=小时聚合 180d）。
 *
 * <p>live 由 ThroughputSampler 每 10 分钟服务端时钟算好发布，页面请求只读
 * 现成载荷（零查询零计算）；mock 为确定性合成序列（同一时刻任何一轮计算
 * 结果一致）。points 每点 [tsMs, netRx, netTx, diskRead, diskWrite]，速率单位 B/s。
 */
public class ThroughputData {

    public String generatedAt;
    /** 键固定 raw / minute / hour（LinkedHashMap 保序） */
    public Map<String, Tier> tiers;

    public static class Tier {
        /** 该档覆盖的回看窗口（"24h" / "14d" / "180d"，展示用） */
        public String span;
        public List<double[]> points;
    }

    /** 首轮预热完成前的空壳（保持三档形态，页面渲染空态） */
    public static ThroughputData empty() {
        ThroughputData data = new ThroughputData();
        data.tiers = new LinkedHashMap<String, Tier>();
        for (String[] tier : new String[][]{{"raw", "24h"}, {"minute", "14d"}, {"hour", "180d"}}) {
            Tier t = new Tier();
            t.span = tier[1];
            t.points = new ArrayList<double[]>();
            data.tiers.put(tier[0], t);
        }
        return data;
    }
}
