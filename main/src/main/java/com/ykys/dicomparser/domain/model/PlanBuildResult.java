package com.ykys.dicomparser.domain.model;

import lombok.Value;

/**
 * 注册计划构造结果（代码设计 7.1 / 7.2，v6）：三分支——
 * 计划就绪（isReady + plan）、保持等待（!isReady + shortMessage）与
 * 防御终局（isTerminal：数据已发布但注册侧判确定性非法，交人工裁决，
 * 不再无限等待重领——PR-V6c，测试集 C04 黑盒证据）。
 *
 * <p>v6 不再有"既有负码投影"分支：旧 -40/-11（DWD Study 缺失）随介质表
 * 退役整体消失；-31 前移到解析门禁；-22 前移到发布门禁；"无可注册影像"
 * 在下载段按 EMPTY_SOURCE 终态处理。注册段一切"不满足"都是保持
 * REGISTERING 等待（防御行）或交还调度（fencing），绝不产生新负码。
 */
@Value
public class PlanBuildResult {

    boolean ready;
    boolean terminal;
    RegistrationPlan plan;
    String shortMessage;

    /** 计划就绪（Oracle 行集完整，可进单事务） */
    public static PlanBuildResult ready(RegistrationPlan plan) {
        return new PlanBuildResult(true, false, plan, null);
    }

    /** 保持 REGISTERING 等待（防御行/文件待核查/数据冲突告警，短消息进台账 message） */
    public static PlanBuildResult waiting(String shortMessage) {
        return new PlanBuildResult(false, false, null, shortMessage);
    }

    /** 就绪但无可执行计划（v3.67 uk 认领跳过批）：影像全部被认领——image360
     *  在他检查名下、Oracle 已有数据，本计划无行可写，注册＝no-op 完成而非
     *  插入。plan 恒 null，消费方（RegistrationExamService）按 plan==null
     *  分流直转 REGISTERED；shortMessage 含「uk 认领」供 grep。 */
    public static PlanBuildResult readyNoOp(String shortMessage) {
        return new PlanBuildResult(true, false, null, shortMessage);
    }

    /** 防御终局（REGISTERING→QUARANTINED，人工裁决）：理论不可达的防御被实测打穿时 */
    public static PlanBuildResult terminal(String shortMessage) {
        return new PlanBuildResult(false, true, null, shortMessage);
    }

    public boolean isReady() {
        return ready;
    }
}
