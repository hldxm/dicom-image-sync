package com.ykys.syncmonitor.collect.model;

import java.util.List;

/** 总览页数据。字段直接序列化为 JSON，供前端卡片/磁贴渲染。 */
public class OverviewData {

    public String generatedAt;
    public String mode;
    /** 主程序进程：running | missing | unknown。与本次总览快照一起采集。 */
    public String mainServiceState = "unknown";
    /** live 模式下查询降级的提示（页面黄条展示），mock 恒为空 */
    public List<String> warnings;
    public List<AlertItem> alerts;
    public Kpi kpi;
    public List<HospitalCard> hospitals;

    /** 顶部 KPI 磁贴 */
    public static class Kpi {
        public Integer executing = 0;
        public Integer success = 0;
        public Integer abnormal = 0;
        /** 失败文件合计（失败明细页同源口径，20261014）：与「查看失败明细」
         *  链接落到的页面行数必然相等 */
        public Integer failedFiles = 0;
        /** 今日同步文件数（当日书签行 + 实时小窗）；书签尚未建立（部署首个采样日前）为 null，页面显示 — */
        public Long filesToday;
        public Double bytesTodayGb;
        public double storagePercent;
        public int redline;
        public int warnline;
    }

    /** 每院一张卡：同步/积压双灯 + 今日同步量/累计同步量两个数据位 + 关键数字 + 积压迷你趋势 */
    public static class HospitalCard {
        public String code;
        public String name;
        public String sync;         // green | yellow | red | grey（grey=未接入/未知）；= worst(心跳, 失败)
        public String backlog;
        // 同步灯的两个成分灯（与 sync 同阈值、服务端算好下发）：角标红文案按维度
        // 区分——失败红=「存在失败」、仅心跳红=「扫描中断」；黄/绿不单列文案
        public String activity;
        public String failure;
        /** false = 新链台账无任何数据（医院未接入）：双灯灰、不出告警、不拖灰全局健康横幅 */
        public boolean onboarded = true;
        /** null 表示相应查询失败，不能用 0 代替。 */
        public Integer lastScanMinutesAgo;
        public Integer newJobs24h;
        public Integer executing;
        public Integer success;
        public Integer abnormal;
        public Integer empty;
        public Double oldestPendingHours;
        /** 失败文件存量（FAILED 终局待治理清单，只增不减直到人工处置；非 24 小时窗口） */
        public Integer failedFiles;
        /** 今日同步量（GB，读自建库当日行，小时级累加 ≤1h 滞后）；当日行尚未建立为 null，页面显示 — */
        public Double todayGb;
        /** 累计同步量（TB，全部入账字节口径：影子期≈已扫描量，切换后≈落盘占用）；基线未结算为 null */
        public Double totalTb;
        /** [tsMillis, value] 序列，近 7 天逐小时积压 */
        public List<long[]> backlogSpark;
    }

    public static class AlertItem {
        /** failure / service 参与运行告警；metric 仅作指标参考。 */
        public String kind = "metric";
        public String level;   // red | yellow
        public String text;
        public String since;
    }
}
