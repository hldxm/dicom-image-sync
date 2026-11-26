package com.ykys.dicomparser.domain.model;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

/**
 * 一天内的夜间窗（HH:mm-HH:mm，如 "20:00-07:00" 跨午夜）——下载限速
 * 白天/夜间分档的档位判据（2026-09）。边界闭开：20:00:00 起算夜、
 * 07:00:00 起算白天。起止同刻 = 非法（空窗与全天两可，语义歧义启动即拦）。
 * 不可变值对象，线程安全。
 */
public final class NightWindow {

    private final int startMinuteOfDay;
    private final int endMinuteOfDay;

    private NightWindow(int startMinuteOfDay, int endMinuteOfDay) {
        this.startMinuteOfDay = startMinuteOfDay;
        this.endMinuteOfDay = endMinuteOfDay;
    }

    /**
     * 解析 "HH:mm-HH:mm"。格式错/越界（时 0-23、分 0-59）/起止同刻
     * 抛 IllegalArgumentException——由配置层包装为带配置键的启动失败。
     */
    public static NightWindow parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException("夜间窗为空（HH:mm-HH:mm）");
        }
        int dash = raw.indexOf('-');
        if (dash < 0 || raw.indexOf('-', dash + 1) >= 0) {
            throw new IllegalArgumentException("夜间窗必须恰有一个 '-': " + raw);
        }
        int start = parseHHmm(raw.substring(0, dash));
        int end = parseHHmm(raw.substring(dash + 1));
        if (start == end) {
            throw new IllegalArgumentException("夜间窗起止不得同刻（空窗与全天两可）: " + raw);
        }
        return new NightWindow(start, end);
    }

    /** 该时刻是否落在夜间窗（按业务时区取当天时刻；分钟粒度判读） */
    public boolean isNight(long epochMillis, ZoneId zone) {
        LocalTime time = LocalTime.from(Instant.ofEpochMilli(epochMillis).atZone(zone));
        int minute = time.getHour() * 60 + time.getMinute();
        if (startMinuteOfDay < endMinuteOfDay) {
            // 同日窗（如 01:00-05:00）
            return minute >= startMinuteOfDay && minute < endMinuteOfDay;
        }
        // 跨午夜窗（如 20:00-07:00）：夜在一天的头尾两段
        return minute >= startMinuteOfDay || minute < endMinuteOfDay;
    }

    private static int parseHHmm(String part) {
        String trimmed = part == null ? "" : part.trim();
        int colon = trimmed.indexOf(':');
        if (colon <= 0) {
            throw new IllegalArgumentException("时刻必须为 HH:mm: " + part);
        }
        int hour;
        int minute;
        try {
            hour = Integer.parseInt(trimmed.substring(0, colon).trim());
            minute = Integer.parseInt(trimmed.substring(colon + 1).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("时刻必须为数字 HH:mm: " + part);
        }
        if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            throw new IllegalArgumentException("时刻越界（时 0-23、分 0-59）: " + part);
        }
        return hour * 60 + minute;
    }

    @Override
    public String toString() {
        return String.format("%02d:%02d-%02d:%02d",
                startMinuteOfDay / 60, startMinuteOfDay % 60,
                endMinuteOfDay / 60, endMinuteOfDay % 60);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof NightWindow)) {
            return false;
        }
        NightWindow that = (NightWindow) other;
        return startMinuteOfDay == that.startMinuteOfDay && endMinuteOfDay == that.endMinuteOfDay;
    }

    @Override
    public int hashCode() {
        return 31 * startMinuteOfDay + endMinuteOfDay;
    }
}
