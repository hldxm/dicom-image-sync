package com.ykys.dicomparser.domain.model;

/**
 * 带令牌 CAS（compareAndSetState / parkState 类转移）的 0 行判定结果（代码设计 8.2）。
 * 0 行绝不能笼统记成"状态被并发修改"——必须重查区分。
 */
public enum StateTransitionResult {

    /** UPDATE 命中 1 行：转移成功 */
    SUCCEEDED,

    /** 0 行且当前状态已是目标状态：崩溃恢复/重放的幂等命中（如 7.5 Oracle 已提交补转移） */
    ALREADY_SAME,

    /** 0 行且状态不同（既非期望也非目标）：已被其他路径流转，本持有者停写 */
    STATUS_CHANGED,

    /** 0 行且状态仍等于期望状态：仅令牌不匹配——租约过期被接管（fencing 生效） */
    CLAIM_LOST,

    /** 行不存在（理论上不可达；数据被人工删除时兜底，不与 STATUS_CHANGED 混淆） */
    NOT_FOUND
}
