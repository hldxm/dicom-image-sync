package com.ykys.syncmonitor.collect;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 台账状态口径单一定源（SyncJobState 14 态的监控侧镜像）。
 * 主服务状态集演进时这里是唯一需要同步的锚点，SyncStatesTest 钉住标签完整性。
 */
public final class SyncStates {

    /** 14 态监控呈现标签（下载视角口径，20261018 注册概念退出监控呈现——与
     *  jar 侧 SyncJobState.chineseLabel 有意分叉：REGISTERED 在停放模式下＝
     *  下载完成收尾，按注册措辞呈现会误导） */
    public static final Map<String, String> STATE_LABELS;

    /** 真正在途七态。PARSED/REGISTERED 是成功稳态——计入会让老成功任务永远算"积压"，灯常红（误报） */
    public static final String IN_FLIGHT = "('DISCOVERED','OBSERVING','READY','TRANSFERRING',"
            + "'STAGED','REGISTERING','APPENDING')";

    /** 成功侧四态（文件已传输及之后）：今日同步量口径——以 last_state_changed_at
     *  落在当日近似"当日完成下载/全流程推进"（下载完成入 PARSED、存量接管直入
     *  REGISTERED、注册推进都刷新该列，老 first_seen 检查因此不漏；first_seen
     *  口径会整段漏计存量排空期，20260923 审核 P1）。文件级再排除 FAILED——
     *  逐文件成功标记（PUBLISHED/REUSED）尚未落库（主服务 V3 扩面），四态检查
     *  的 PENDING 行即已处置成功（20260923 审核 N1）。失败/隔离/取消类不计入 */
    public static final String DOWNLOADED = "('PARSED','REGISTERING','REGISTERED','APPENDING')";

    static {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("DISCOVERED", "已发现");
        m.put("OBSERVING", "静默判稳中");
        m.put("READY", "待下载");
        m.put("TRANSFERRING", "下载解析中");
        m.put("STAGED", "暂存待发布");
        m.put("PARSED", "文件已传输");
        m.put("REGISTERING", "收尾中");
        m.put("REGISTERED", "已收尾（下载完成）");
        m.put("APPENDING", "追加中");
        m.put("FTP_BLOCKED", "FTP持续不可达");
        m.put("EMPTY_SOURCE", "无影像文件");
        m.put("UNPARSEABLE", "确定性解析失败");
        m.put("QUARANTINED", "已隔离");
        m.put("CANCELLED", "已取消");
        STATE_LABELS = Collections.unmodifiableMap(m);
    }

    private SyncStates() { }
}
