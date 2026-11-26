package com.ykys.dicomparser.application.discovery;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 块路径日历解析（v6.1）：只有解析出日历语义的块才享受新鲜窗整块重扫。
 * 已勘形逐一钉住——分段日历（月份无补零）、紧凑/连字日期带 _N 分院锚段、
 * GUID/检查号块必须返回空（防漏不依赖命名，速度优化才依赖命名）。
 */
class ChunkCalendarTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 9, 7);

    // ==================== 分段日历 ====================

    @Test
    void dayGranularitySegmentedCalendarParsesWithOrWithoutZeroPadding() {
        assertEquals(Optional.of(LocalDate.of(2026, 9, 7)),
                ChunkCalendar.chunkEndDate("CC/2026/9/7"), "医院1无补零月份");
        assertEquals(Optional.of(LocalDate.of(2026, 8, 27)),
                ChunkCalendar.chunkEndDate("CC/2026/08/27"), "医院2补零月份");
    }

    @Test
    void monthGranularityChunkTakesMonthEndAsRepresentativeDate() {
        // xxx1 chunk-depth=3 月块：月末代表——月末仍在窗内 ⇒ 整月新鲜
        assertEquals(Optional.of(LocalDate.of(2026, 9, 30)),
                ChunkCalendar.chunkEndDate("CC/2026/9"));
        assertEquals(Optional.of(LocalDate.of(2024, 2, 29)),
                ChunkCalendar.chunkEndDate("MR/2024/2"), "闰月月末");
    }

    @Test
    void yearGranularityChunkTakesYearEnd() {
        assertEquals(Optional.of(LocalDate.of(2026, 12, 31)),
                ChunkCalendar.chunkEndDate("CC/2026"));
        assertEquals(Optional.of(LocalDate.of(2026, 12, 31)),
                ChunkCalendar.chunkEndDate("2026"));
    }

    // ==================== 紧凑/连字日期（平面型医院） ====================

    @Test
    void compactAndDashedDateSegmentsParseWithBranchSuffix() {
        assertEquals(Optional.of(LocalDate.of(2026, 9, 7)),
                ChunkCalendar.chunkEndDate("20260907"), "医院3/医院11紧凑日期");
        assertEquals(Optional.of(LocalDate.of(2026, 9, 7)),
                ChunkCalendar.chunkEndDate("20260907_2"), "_N 分院锚段剥离");
        assertEquals(Optional.of(LocalDate.of(2026, 9, 7)),
                ChunkCalendar.chunkEndDate("2026-09-07_12"), "连字日期带锚段");
        assertEquals(Optional.of(LocalDate.of(2026, 9, 7)),
                ChunkCalendar.chunkEndDate("2026_09_07"));
    }

    // ==================== 非日历块必须返回空 ====================

    @Test
    void guidAndExamNumberBlocksAreNotCalendarChunks() {
        assertFalse(ChunkCalendar.chunkEndDate("1a2b3c4d-9999-4f6e-a1b2-c3d4e5f6a7b8").isPresent(),
                "GUID 检查目录不是日历块");
        assertFalse(ChunkCalendar.chunkEndDate("A/1736232").isPresent(),
                "纯数字检查号（7 位）不是日历块");
        assertFalse(ChunkCalendar.chunkEndDate("").isPresent());
        assertFalse(ChunkCalendar.chunkEndDate(null).isPresent());
    }

    @Test
    void pseudoDatesAndOutOfRangeYearsAreRejected() {
        assertFalse(ChunkCalendar.chunkEndDate("CC/2026/2/30").isPresent(),
                "2 月 30 日伪日期不硬造");
        assertFalse(ChunkCalendar.chunkEndDate("CC/1234").isPresent(),
                "年份低于下限");
        assertFalse(ChunkCalendar.chunkEndDate("CC/2150").isPresent(),
                "年份高于上限");
        assertFalse(ChunkCalendar.chunkEndDate("17362321").isPresent(),
                "8 位检查号落年值域外不算紧凑日期");
    }

    @Test
    void illegalMonthSegmentsAreNotCalendarChunks() {
        // 手误月份/两位批次号落月份槽：异常不穿透（否则医院级整轮扫描失败），
        // 按非日历块对待交首扫/和解（2026-09-10 审核 P1-1）
        assertFalse(ChunkCalendar.chunkEndDate("CT/2026/13").isPresent(),
                "月份 13 越界");
        assertFalse(ChunkCalendar.chunkEndDate("CC/2026/0").isPresent(),
                "月份 0 越界");
        assertFalse(ChunkCalendar.chunkEndDate("CC/2026/99").isPresent(),
                "两位批次号落月份槽不算月份");
    }

    // ==================== 新鲜窗 ====================

    @Test
    void freshnessWindowIncludesBoundaryDayAndFuture() {
        LocalDate today = LocalDate.of(2026, 9, 7);
        assertTrue(ChunkCalendar.isFresh(today.minusDays(30), today, 30),
                "窗口边界当日仍新鲜");
        assertFalse(ChunkCalendar.isFresh(today.minusDays(31), today, 30),
                "跨出窗口即过期（交和解队列兜底）");
        assertTrue(ChunkCalendar.isFresh(today.plusDays(3), today, 30),
                "未来日期视同新鲜（预建目录/时钟偏移）");
        assertTrue(ChunkCalendar.isFresh(today, today, 0), "零窗=仅当日");
        assertFalse(ChunkCalendar.isFresh(today.minusDays(1), today, 0));
    }

    @Test
    void monthEndRepresentativeKeepsWholeMonthFreshAcrossWindow() {
        // 8 月块（月末 8-31）在 9-7 视角：8-31 距今 7 天 < 30 → 整月仍新鲜；
        // 次月同视角下 8-31 距 10-7 已 37 天 → 过期
        assertTrue(ChunkCalendar.isFresh(LocalDate.of(2026, 8, 31),
                LocalDate.of(2026, 9, 7), 30));
        assertFalse(ChunkCalendar.isFresh(LocalDate.of(2026, 8, 31),
                LocalDate.of(2026, 10, 7), 30));
    }
}
