package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.SyncJob;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 注册静默窗口判定（代码设计 7.2，v6；旧 5.11.1 两策略审批溶解为逐院旋钮）。
 *
 * <p>到期锚点 = 台账 stable_since（发现层最后一次确认"该检查源端无新增文件"
 * 的时间）。窗口内不领取、不写消息（9.2 矩阵：保持 PARSED 静默跳过）；
 * 锚点为 NULL 表示尚未被锚定轮确认（源端刚变化或新目录），同样不领取——
 * 锚定候选已扩全非终态，下一轮无变化扫描会锚定。
 *
 * <p>时钟口径：stable_since 由 MySQL NOW(3) 写入（库钟），本判定用应用钟——
 * 两钟差异会等比偏移窗口，部署要求 NTP 对齐（与 claim_expires_at 租约同前提）。
 * 迟到文件不再是异常而是普通增量：发现层 diff 出新文件即清锚点、REGISTERED
 * 转 APPENDING 走完整下载链后回到注册队列，窗口顺延，注册自然等到文件齐。
 */
public final class QuietWindowPolicy {

    public enum Outcome {
        /** 锚点尚未建立（源端刚变化/新目录）：等锚定轮，不领取不写消息 */
        NO_ANCHOR,
        /** 窗口未到期：静默跳过（9.2：保持 PARSED，不领取不写消息） */
        WINDOW_ACTIVE,
        /** 窗口已到期：可领取注册（PARSED→REGISTERING） */
        EXPIRED
    }

    private QuietWindowPolicy() {
    }

    public static Outcome evaluate(SyncJob job, HospitalProfile profile, Instant now) {
        LocalDateTime anchor = job.getStableSince();
        if (anchor == null) {
            return Outcome.NO_ANCHOR;
        }
        Duration window = profile.getQuietWindow();
        if (window == null || window.isNegative() || window.isZero()) {
            // 配置缺省回落由 Profile 层保证；运行中拿到空值按已到期处理不饿死
            return Outcome.EXPIRED;
        }
        Instant anchoredAt = anchor.atZone(ZoneId.systemDefault()).toInstant();
        return now.isBefore(anchoredAt.plus(window)) ? Outcome.WINDOW_ACTIVE : Outcome.EXPIRED;
    }
}
