package com.ykys.dicomparser.application.discovery;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Optional;

public final class ChunkCalendar {

    private static final int YEAR_FLOOR = 1990;
    private static final int YEAR_CEIL = 2100;

    private ChunkCalendar() {
    }

    /** 块的代表日期（周期末日）；非日历块返回 empty */
    public static Optional<LocalDate> chunkEndDate(String chunkPath) {
        if (chunkPath == null || chunkPath.isEmpty()) {
            return Optional.empty();
        }
        String[] segments = chunkPath.split("/");
        LocalDate date = trailingDayMonthYear(segments);
        if (date == null) {
            date = trailingMonth(segments);
        }
        if (date == null) {
            date = trailingYear(segments);
        }
        if (date == null) {
            date = compactOrDashedDate(segments[segments.length - 1]);
        }
        return Optional.ofNullable(date);
    }

    /** 新鲜窗判定：代表日期不早于 today-window（未来日期视同新鲜——预建目录/时钟偏移） */
    public static boolean isFresh(LocalDate chunkEnd, LocalDate today, int windowDays) {
        return !chunkEnd.isBefore(today.minusDays(Math.max(0, windowDays)));
    }

    /** 尾三段 [年, 月(1-2 位), 日(1-2 位)] → 当日 */
    private static LocalDate trailingDayMonthYear(String[] segments) {
        if (segments.length < 3) {
            return null;
        }
        Integer year = fourDigitYear(segments[segments.length - 3]);
        Integer month = oneOrTwoDigit(segments[segments.length - 2]);
        Integer day = oneOrTwoDigit(segments[segments.length - 1]);
        return ofDate(year, month, day);
    }

    /** 尾两段 [年, 月] → 月末 */
    private static LocalDate trailingMonth(String[] segments) {
        if (segments.length < 2) {
            return null;
        }
        Integer year = fourDigitYear(segments[segments.length - 2]);
        Integer month = oneOrTwoDigit(segments[segments.length - 1]);
        if (year == null || month == null) {
            return null;
        }
        try {
            return YearMonth.of(year, month).atEndOfMonth();
        } catch (java.time.DateTimeException e) {
            return null; // 13/00/99 等非法月份（手误月份、两位批次号）：非日历块对待
        }
    }

    /** 尾一段 [年] → 年末（chunk-depth=2 的医院根下按年切块） */
    private static LocalDate trailingYear(String[] segments) {
        Integer year = fourDigitYear(segments[segments.length - 1]);
        return year == null ? null : LocalDate.of(year, 12, 31);
    }

    /** 20260907[_N] / 2026-09-07[_N] / 2026_09_07 → 当日（_ 后段为分院锚段剥离） */
    private static LocalDate compactOrDashedDate(String segment) {
        int underscore = segment.indexOf('_');
        if (underscore >= 0) {
            // 先按锚段前缀截断试解析（紧凑/连字日期带 _N）；截不出日期
            // 再按整段解析（全下划线分隔的日期，第一个 _ 不是锚段边界）
            LocalDate byHead = plainDate(segment.substring(0, underscore));
            if (byHead != null) {
                return byHead;
            }
        }
        return plainDate(segment);
    }

    private static LocalDate plainDate(String body) {
        if (body.length() == 8 && body.chars().allMatch(Character::isDigit)) {
            return ofDate(fourDigitYear(body.substring(0, 4)),
                    oneOrTwoDigit(body.substring(4, 6)), oneOrTwoDigit(body.substring(6, 8)));
        }
        String[] parts = body.split("[-_.]");
        if (parts.length == 3) {
            return ofDate(fourDigitYear(parts[0]), oneOrTwoDigit(parts[1]), oneOrTwoDigit(parts[2]));
        }
        return null;
    }

    private static LocalDate ofDate(Integer year, Integer month, Integer day) {
        if (year == null || month == null || day == null) {
            return null;
        }
        try {
            return LocalDate.of(year, month, day);
        } catch (java.time.DateTimeException e) {
            return null; // 2 月 30 日之类的伪日期：非日历块对待
        }
    }

    private static Integer fourDigitYear(String segment) {
        if (segment == null || segment.length() != 4
                || !segment.chars().allMatch(Character::isDigit)) {
            return null;
        }
        int year = Integer.parseInt(segment);
        return year >= YEAR_FLOOR && year <= YEAR_CEIL ? year : null;
    }

    private static Integer oneOrTwoDigit(String segment) {
        if (segment == null || segment.isEmpty() || segment.length() > 2
                || !segment.chars().allMatch(Character::isDigit)) {
            return null;
        }
        return Integer.parseInt(segment);
    }
}
