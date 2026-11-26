package com.ykys.syncmonitor.collect.model;

/** 存储写入可用性探针的展示数据（存储页卡片 + 总览告警同源）。 */
public class WriteProbeData {

    /** 探测是否开启（关闭=灰，页面不判红） */
    public boolean enabled;
    /** 开启后是否已跑过至少一轮（刚启动未出首轮结果时不判红） */
    public boolean ran;
    /** 最近一次已提交探测的开始时刻（ms）；ran=false 且该值超看门狗阈值 =
     *  首轮卡死（页面黄"首轮卡死"，与总览告警同口径）；0=无在途探测 */
    public long attemptStartedAtMs;
    public boolean ok;
    /** 最近一轮完成时刻（展示字符串 + 毫秒值供前端算"x 分钟前"） */
    public String finishedAt;
    public long finishedAtMs;
    public long durationMs;
    public int filesWritten;
    public int filesDeleted;
    public int intervalMinutes;
    /** 失败原因（首轮具体写/删错误）；成功为 null */
    public String error;
}
