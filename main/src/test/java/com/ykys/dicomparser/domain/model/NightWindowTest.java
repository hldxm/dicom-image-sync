package com.ykys.dicomparser.domain.model;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 夜间窗解析与边界判读（HH:mm-HH:mm 跨午夜；边界闭开：20:00 夜、07:00 白） */
class NightWindowTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static long at(int hour, int minute) {
        return ZonedDateTime.of(2026, 9, 23, hour, minute, 0, 0, ZONE)
                .toInstant().toEpochMilli();
    }

    @Test
    void crossMidnightWindowBoundaries() {
        NightWindow window = NightWindow.parse("20:00-07:00");
        assertFalse(window.isNight(at(19, 59), ZONE)); // 边界前=白天
        assertTrue(window.isNight(at(20, 0), ZONE));   // 起刻即夜（闭）
        assertTrue(window.isNight(at(23, 59), ZONE));
        assertTrue(window.isNight(at(0, 0), ZONE));    // 跨午夜后半段
        assertTrue(window.isNight(at(6, 59), ZONE));
        assertFalse(window.isNight(at(7, 0), ZONE));   // 止刻即白（开）
        assertFalse(window.isNight(at(12, 0), ZONE));
        assertEquals("20:00-07:00", window.toString());
    }

    @Test
    void sameDayWindowBoundaries() {
        NightWindow window = NightWindow.parse("01:00-05:00");
        assertFalse(window.isNight(at(0, 59), ZONE));
        assertTrue(window.isNight(at(1, 0), ZONE));
        assertTrue(window.isNight(at(4, 59), ZONE));
        assertFalse(window.isNight(at(5, 0), ZONE));
    }

    @Test
    void parseNormalizesWhitespace() {
        assertEquals(NightWindow.parse("20:00-07:00"), NightWindow.parse(" 20:00 - 07:00 "));
        // 单数字小时合法（7:00 = 07:00）
        assertEquals(NightWindow.parse("20:00-07:00"), NightWindow.parse("20:00-7:00"));
    }

    @Test
    void malformedWindowsRejected() {
        assertThrows(IllegalArgumentException.class, () -> NightWindow.parse(null));
        assertThrows(IllegalArgumentException.class, () -> NightWindow.parse(""));
        assertThrows(IllegalArgumentException.class, () -> NightWindow.parse("20:00"));
        assertThrows(IllegalArgumentException.class, () -> NightWindow.parse("24:00-07:00"));
        assertThrows(IllegalArgumentException.class, () -> NightWindow.parse("20:60-07:00"));
        assertThrows(IllegalArgumentException.class, () -> NightWindow.parse("abc-07:00"));
        assertThrows(IllegalArgumentException.class, () -> NightWindow.parse("200007:00"));
        // 起止同刻 = 空窗与全天两可，语义歧义即拦
        assertThrows(IllegalArgumentException.class, () -> NightWindow.parse("07:00-07:00"));
    }

    @Test
    void valueEquality() {
        assertEquals(NightWindow.parse("20:00-07:00"), NightWindow.parse("20:00-07:00"));
        assertEquals(NightWindow.parse("20:00-07:00").hashCode(),
                NightWindow.parse("20:00-07:00").hashCode());
    }
}
