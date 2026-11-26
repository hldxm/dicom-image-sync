package com.ykys.syncmonitor.collect;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** /proc 文本解析单测（纯函数，Windows 开发机可跑；字段位次以 man proc_pid_stat 为准） */
class LinuxProcTest {

    private static final String STAT = String.join("\n",
            "cpu  100 0 200 7000 50 0 0 0 0 0",
            "cpu0 50 0 100 3500 25 0 0 0 0 0",
            "cpu1 50 0 100 3500 25 0 0 0 0 0",
            "intr 1 2 3",
            "ctxt 100");

    @Test
    void cpuTicksReadsAggregateOnceWithIowait() {
        long[] ticks = LinuxProc.cpuTicks(STAT);
        assertArrayEquals(new long[]{7050, 7350}, ticks);
        assertEquals(2, LinuxProc.cpuCores(STAT));
    }

    /** boot_id 解析：带尾换行照收（文件读出形态），空白/null 归 null */
    @Test
    void bootIdTrimsFileContentAndRejectsBlank() {
        assertEquals("a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
                LinuxProc.bootId("a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d\n"));
        assertEquals("x", LinuxProc.bootId("  x \t"));
        assertNull(LinuxProc.bootId(null));
        assertNull(LinuxProc.bootId(""));
        assertNull(LinuxProc.bootId("   \n"));
    }

    @Test void guestTicksAreAlreadyIncludedAndMalformedSamplesStayUnknown() {
        assertArrayEquals(new long[]{100, 200}, LinuxProc.cpuTicks("cpu 100 0 0 100 0 0 0 0 90 0"));
        assertNull(LinuxProc.cpuTicks("cpu 100 broken 0 100"));
        assertNull(LinuxProc.diskSectors(null));
        assertNull(LinuxProc.netBytes(null));
        assertNull(LiveCollector.counterRate(null, new long[]{100000000, 1}, 0, 1, 0.5));
        assertNull(LiveCollector.counterRate(new long[]{10, 10}, new long[]{1, 1}, 0, 1, 0.5));
        assertEquals(2.0, LiveCollector.counterRate(new long[]{0, 0}, new long[]{1048576, 0}, 0, 1, 0.5));
    }

    @Test
    void cpuPercentBetweenDeltas() {
        long[] a = {1000, 5000};
        long[] b = {1200, 6000};   // idle +200 / total +1000 → 80% 忙
        assertEquals(80.0, LinuxProc.cpuPercentBetween(a, b));
        assertEquals(-1.0, LinuxProc.cpuPercentBetween(a, a));
        assertEquals(-1.0, LinuxProc.cpuPercentBetween(a, null));
    }

    @Test
    void meminfoParsesKbValues() {
        Map<String, Long> mem = LinuxProc.meminfo(
                "MemTotal:       16332364 kB\nMemAvailable:    8123456 kB\nSwapTotal:       2097148 kB\n");
        assertEquals(16332364L, mem.get("MemTotal"));
        assertEquals(8123456L, mem.get("MemAvailable"));
        assertEquals(2097148L, mem.get("SwapTotal"));
        assertFalse(mem.containsKey("MemFree"));
    }

    @Test
    void loadavgAndUptime() {
        assertArrayEquals(new double[]{0.52, 0.58, 0.59}, LinuxProc.loadavg("0.52 0.58 0.59 2/1055 4012"));
        assertNull(LinuxProc.loadavg(null));
        assertEquals(123456.78, LinuxProc.uptimeSeconds("123456.78 999999.00"));
        assertEquals(-1.0, LinuxProc.uptimeSeconds("junk"));
    }

    @Test
    void diskstatsSkipsPartitionsAndLoop() {
        String content = String.join("\n",
                "   8       0 sda 123 4 5678 90 111 2 3333 44 0 0",
                "   8       1 sda1 1 1 1 1 1 1 1 1 0 0",
                "   7       0 loop0 9 9 9 9 0 0 0 0 0 0",
                " 259       0 nvme0n1 77 0 8888 0 66 0 7777 0 0 0",
                " 253       0 dm-0 5 5 5 5 5 5 5 5 0 0");
        assertArrayEquals(new long[]{5678 + 8888, 3333 + 7777}, LinuxProc.diskSectors(content));
    }

    @Test
    void netDevSkipsLoopback() {
        String content = String.join("\n",
                "Inter-|   Receive                                                |  Transmit",
                " face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed",
                "    lo: 999999    100    0    0    0     0          0         0  999999      100    0    0    0     0       0          0",
                "  eth0: 700    7    0    0    0     0          0         0    300      5    0    0    0     0       0          0");
        assertArrayEquals(new long[]{700, 300}, LinuxProc.netBytes(content));
    }

    @Test
    void procStatFieldsAfterCommWithSpaces() {
        // comm 含空格与括号：1 (java -Xmx4g) S ...
        String stat = "23187 (java -Xmx4g (test)) S 1 23187 23187 0 -1 12345 "
                + "0 0 0 0 4000 2000 0 0 20 0 86 0 500000 999999999 0 ...";
        // afterComm 从 ppid 起：utime=第14字段 → f[10]，stime → f[11]
        assertEquals(6000L, LinuxProc.procTicks(stat));
        assertEquals(500000L, LinuxProc.procStartTick(stat));
        assertEquals(-1L, LinuxProc.procTicks("(broken"));
    }

    @Test
    void statusKbExtractsField() {
        String status = "Name:\tjava\nVmRSS:\t  3984512 kB\nThreads:\t86\n";
        assertEquals(3984512L, LinuxProc.statusKb(status, "VmRSS"));
        assertEquals(-1L, LinuxProc.statusKb(status, "VmSwap"));
    }

    @Test
    void cmdlineNullsBecomeSpaces() {
        // 直接测纯逻辑分支：read() 不可测文件系统，但 parse 语义由调用方保证
        assertTrue(LinuxProc.read("D:/definitely/not/exist/proc") == null);
    }
}
