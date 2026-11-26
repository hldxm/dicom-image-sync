package com.ykys.syncmonitor.collect;

/**
 * 红绿灯判定（mock / live 共用，保证演示与真实口径一致）。
 * 返回 green | yellow | red；storage 另有 grey = 探测失败/未知。
 */
public final class StatusLights {

    private StatusLights() { }

    /**
     * 同步灯 = 扫描心跳与失败的最差值（失败灯并入本灯，卡片不再单列）。
     * 失败位是全量口径（失败检查 + 失败文件存量清单，走 idx_state）：
     * 绿灯 = 扫描新鲜且无失败。未知灰不能被绿色覆盖，已知红色仍优先。
     */
    public static String sync(String activity, String failure) {
        return rank(failure) > rank(activity) ? failure : activity;
    }

    private static int rank(String state) {
        if ("red".equals(state)) { return 3; }
        if ("grey".equals(state)) { return 2; }
        if ("yellow".equals(state)) { return 1; }
        return 0;
    }

    /** 扫描心跳：2 小时无扫描 → 红；1 小时 → 黄 */
    public static String activity(long lastScanMinutesAgo) {
        if (lastScanMinutesAgo > 120) { return "red"; }
        if (lastScanMinutesAgo > 60) { return "yellow"; }
        return "green";
    }

    /** 积压：最老在途 > 24h → 红；> 8h → 黄 */
    public static String backlog(double oldestPendingHours) {
        if (oldestPendingHours > 24) { return "red"; }
        if (oldestPendingHours > 8) { return "yellow"; }
        return "green";
    }

    /** 失败灯只答一个问题（20261014 二订贯彻）：失败明细页里有没有失败——
     *  输入=失败文件存量（state='FAILED' 工件、失败明细同源同排除口径，只增不减
     *  直到人工处置）。检查级异常（FTP_BLOCKED/下载面隔离等文件未入库形态）不再
     *  点灯：这类件在失败明细页没有对应行，点灯会复现「角标说存在失败、详情页
     *  扑空」的矛盾（4d5c510 口径），改由总览告警文案与详情环图「隔离」类承载。 */
    public static String failure(int failedFiles) {
        if (failedFiles >= 100) { return "red"; }
        if (failedFiles > 0) { return "yellow"; }
        return "green";
    }

    /** 存储：达到停摆红线 → 红；达到预警线 → 黄；探测失败（<0）→ 灰（未知，绝不显示绿灯） */
    public static String storage(double usedPercent, int redline, int warnline) {
        if (usedPercent < 0) { return "grey"; }
        if (usedPercent >= redline) { return "red"; }
        if (usedPercent >= warnline) { return "yellow"; }
        return "green";
    }
}
