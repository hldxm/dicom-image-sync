package com.ykys.syncmonitor.collect;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Linux /proc 只读探测（服务状态页数据源）。
 *
 * <p>红线：只 open/read /proc 下的文件，绝不执行系统命令、绝不写任何文件；
 * Windows / 无 /proc 环境下 {@link #supported()} 为 false，调用方据此降级隐藏区块。
 * 解析函数与文件读取分离（入参为文本），便于在本机单测。
 */
final class LinuxProc {

    private LinuxProc() { }

    /** Linux USER_HZ 几乎恒为 100，仅作兜底可配（进程 CPU 换算用） */
    static final long CLK_TCK = 100;

    static boolean supported() {
        return read("/proc/stat") != null;
    }

    /** 读小文本文件；失败返回 null（调用方一律当"取不到"处理，不抛异常） */
    static String read(String path) {
        try {
            byte[] bytes = Files.readAllBytes(Paths.get(path));
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- /proc/stat：整机 CPU（含所有核） ----------

    /** 只取 aggregate cpu 的 user..steal；guest 已包含在 user/nice 中，不能重复加。 */
    static long[] cpuTicks(String statContent) {
        long idle = 0;
        long total = 0;
        if (statContent == null) { return null; }
        for (String line : statContent.split("\n")) {
            String[] parts = line.trim().split("\\s+");
            if (!"cpu".equals(parts[0])) { continue; }
            if (parts.length < 5) { return null; }
            try {
                for (int i = 1; i < Math.min(parts.length, 9); i++) {
                    long value = Long.parseLong(parts[i]);
                    if (value < 0) { return null; }
                    total += value;
                }
                idle = Long.parseLong(parts[4]) + (parts.length > 5 ? Long.parseLong(parts[5]) : 0);
                return new long[]{idle, total};
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** 两次采样间的 CPU 使用率（%）；间隔为零或数据异常返回 -1 */
    static double cpuPercentBetween(long[] a, long[] b) {
        if (a == null || b == null) { return -1; }
        long idleDelta = b[0] - a[0];
        long totalDelta = b[1] - a[1];
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) { return -1; }
        return Math.round((1.0 - (double) idleDelta / totalDelta) * 1000) / 10.0;
    }

    /** 逻辑 CPU 数（cpu0..cpuN 行计数） */
    static int cpuCores(String statContent) {
        if (statContent == null) { return 0; }
        int cores = 0;
        for (String line : statContent.split("\n")) {
            if (line.startsWith("cpu") && !line.startsWith("cpu ")) { cores++; }
        }
        return cores;
    }

    // ---------- /proc/meminfo ----------

    /** 解析为 kB 值表（键不含冒号）；缺项即无该键 */
    static Map<String, Long> meminfo(String content) {
        Map<String, Long> map = new TreeMap<String, Long>();
        if (content == null) { return map; }
        for (String line : content.split("\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) { continue; }
            String[] tail = line.substring(colon + 1).trim().split("\\s+");
            try {
                map.put(line.substring(0, colon), Long.parseLong(tail[0]));
            } catch (Exception ignore) { }
        }
        return map;
    }

    // ---------- /proc/loadavg ----------

    /** {1min, 5min, 15min}；解析失败返回 null */
    static double[] loadavg(String content) {
        if (content == null) { return null; }
        String[] parts = content.trim().split("\\s+");
        try {
            return new double[]{Double.parseDouble(parts[0]), Double.parseDouble(parts[1]), Double.parseDouble(parts[2])};
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- /proc/uptime ----------

    static double uptimeSeconds(String content) {
        if (content == null) { return -1; }
        try {
            return Double.parseDouble(content.trim().split("\\s+")[0]);
        } catch (Exception e) {
            return -1;
        }
    }

    // ---------- /proc/diskstats：物理盘扇区聚合 ----------

    private static final Pattern WHOLE_DISK = Pattern.compile("^(sd[a-z]+|vd[a-z]+|hd[a-z]+|xvd[a-z]+|nvme\\d+n\\d+)$");

    /** 聚合物理整盘（跳过分区/loop/ram/dm）；无法读取或无匹配返回 null。 */
    static long[] diskSectors(String content) {
        long read = 0;
        long written = 0;
        boolean seen = false;
        if (content != null) {
            for (String line : content.split("\n")) {
                String[] f = line.trim().split("\\s+");
                if (f.length < 10 || !WHOLE_DISK.matcher(f[2]).matches()) { continue; }
                try {
                    read += Long.parseLong(f[5]);      // 第 6 列：读完成扇区数
                    written += Long.parseLong(f[9]);   // 第 10 列：写完成扇区数
                    seen = true;
                } catch (NumberFormatException invalid) { return null; }
            }
        }
        return seen && read >= 0 && written >= 0 ? new long[]{read, written} : null;
    }

    // ---------- /proc/net/dev：除 lo 外收发字节聚合 ----------

    /** {rxBytes, txBytes}（不含 lo） */
    static long[] netBytes(String content) {
        long rx = 0;
        long tx = 0;
        boolean seen = false;
        if (content != null) {
            for (String line : content.split("\n")) {
                int bar = line.indexOf(':');
                if (bar <= 0) { continue; }
                String ifname = line.substring(0, bar).trim();
                if ("lo".equals(ifname)) { continue; }
                String[] f = line.substring(bar + 1).trim().split("\\s+");
                if (f.length < 9) { continue; }
                try {
                    rx += Long.parseLong(f[0]);
                    tx += Long.parseLong(f[8]);
                    seen = true;
                } catch (NumberFormatException invalid) { return null; }
            }
        }
        return seen && rx >= 0 && tx >= 0 ? new long[]{rx, tx} : null;
    }

    // ---------- /proc/&lt;pid&gt;：进程探测 ----------

    /** 当前可见的全部 PID（/proc 下纯数字目录名） */
    static List<Integer> pids() {
        List<Integer> pids = new ArrayList<Integer>();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) { return pids; }
        for (File entry : entries) {
            String name = entry.getName();
            if (!entry.isDirectory() || name.length() > 10 || !isDigits(name)) { continue; }
            try {
                pids.add(Integer.parseInt(name));
            } catch (NumberFormatException ignore) { }
        }
        return pids;
    }

    /** NUL 分隔的命令行；读不到（进程退出/权限）返回 null 或空串 */
    static String cmdlineOf(int pid) {
        String content = rawCmdlineOf(pid);
        if (content == null || content.isEmpty()) { return content; }
        return content.replace('\0', ' ').trim();
    }

    /** 展示前脱敏必须使用原始 argv；扁平化仅用于进程匹配。 */
    static String rawCmdlineOf(int pid) {
        return read("/proc/" + pid + "/cmdline");
    }

    /** 进程 CPU tick（utime+stime，第 14+15 列）；解析失败返回 -1 */
    static long procTicks(String statContent) {
        String after = afterComm(statContent);
        if (after == null) { return -1; }
        String[] f = after.split("\\s+");
        // afterComm 从第 3 字段（state）起：f[0]=state，故第 N 字段 = f[N-3]
        // utime（14）= f[11]，stime（15）= f[12]
        try {
            return Long.parseLong(f[11]) + Long.parseLong(f[12]);
        } catch (Exception e) {
            return -1;
        }
    }

    /** 进程启动 tick（1 起第 22 列）；解析失败返回 -1 */
    static long procStartTick(String statContent) {
        String after = afterComm(statContent);
        if (after == null) { return -1; }
        String[] f = after.split("\\s+");
        try {
            return Long.parseLong(f[19]);
        } catch (Exception e) {
            return -1;
        }
    }

    /** comm 可含空格与括号，以最后一个 ')' 为界切分；返回其后字段串（自第 3 字段 state 起） */
    private static String afterComm(String statContent) {
        if (statContent == null) { return null; }
        int close = statContent.lastIndexOf(')');
        return close < 0 || close + 1 >= statContent.length() ? null : statContent.substring(close + 1).trim();
    }

    /** /proc/&lt;pid&gt;/status 里的指定字段值（kB 数值）；缺字段返回 -1 */
    static long statusKb(String statusContent, String field) {
        if (statusContent == null) { return -1; }
        String prefix = field + ":";
        for (String line : statusContent.split("\n")) {
            if (line.startsWith(prefix)) {
                try {
                    return Long.parseLong(line.substring(prefix.length()).trim().split("\\s+")[0]);
                } catch (Exception e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /** 按命令行特征串找 PID：取 cmdline 包含特征的前若干个进程；无匹配返回 null */
    static Integer findPidByPattern(String pattern) {
        if (pattern == null || pattern.isEmpty()) { return null; }
        for (Integer pid : pids()) {
            String cmd = cmdlineOf(pid);
            if (cmd != null && !cmd.isEmpty() && cmd.contains(pattern)) { return pid; }
        }
        return null;
    }

    /** /proc 下是否存在任何可读 cmdline（全不可读 ≈ hidepid/用户隔离，missing 会是误报） */
    static boolean anyCmdlineReadable() {
        for (Integer pid : pids()) {
            String cmd = cmdlineOf(pid);
            if (cmd != null && !cmd.isEmpty()) { return true; }
        }
        return false;
    }

    /** 机器开机时刻（epoch 秒）；取不到返回 -1 */
    static double bootEpochSeconds() {
        double uptime = uptimeSeconds(read("/proc/uptime"));
        return uptime < 0 ? -1 : System.currentTimeMillis() / 1000.0 - uptime;
    }

    /** boot_id 文本 → 开机标识（解析侧，便于单测）；null/空白返回 null */
    static String bootId(String content) {
        if (content == null) { return null; }
        String id = content.trim();
        return id.isEmpty() ? null : id;
    }

    /** 本次开机的稳定标识（/proc/sys/kernel/random/boot_id，重启才换）；
     *  与 bootEpochSeconds 的"当次墙钟−uptime 重估"不同，它不随时钟采样抖动，
     *  用于判定"同一个开机周期"这类身份问题；读不到返回 null */
    static String bootId() {
        return bootId(read("/proc/sys/kernel/random/boot_id"));
    }

    static String processIdentity(String boot, long startTick) {
        String id = bootId(boot);
        return id == null || startTick < 0 ? null : id + ":" + startTick;
    }

    private static boolean isDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) { return false; }
        }
        return !s.isEmpty();
    }
}
