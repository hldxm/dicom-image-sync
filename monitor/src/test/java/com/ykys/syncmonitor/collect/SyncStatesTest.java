package com.ykys.syncmonitor.collect;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 钉住状态口径：14 态标签齐全、在途集合不含成功稳态。
 * 主服务状态集演进（加态/改名）时此测试先红，倒逼同步 SyncStates。
 */
class SyncStatesTest {

    @Test
    void stateLabelsCoverFourteenStates() {
        assertEquals(14, SyncStates.STATE_LABELS.size());
        assertEquals("已发现", SyncStates.STATE_LABELS.get("DISCOVERED"));
        assertEquals("已收尾（下载完成）", SyncStates.STATE_LABELS.get("REGISTERED"));
        assertEquals("无影像文件", SyncStates.STATE_LABELS.get("EMPTY_SOURCE"));
        assertEquals("已取消", SyncStates.STATE_LABELS.get("CANCELLED"));
    }

    @Test
    void inFlightExcludesSuccessStates() {
        String[] states = SyncStates.IN_FLIGHT.replace("(", "").replace(")", "").replace("'", "").split(",");
        assertEquals(7, states.length);
        for (String s : states) {
            assertFalse("PARSED".equals(s), "PARSED 是成功稳态，不得计入在途");
            assertFalse("REGISTERED".equals(s), "REGISTERED 是成功稳态，不得计入在途");
        }
    }
}
