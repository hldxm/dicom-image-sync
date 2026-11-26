package com.ykys.dicomparser.domain.model;

/**
 * updateMessageIfChanged 的三态+成功语义（代码设计 5.1/8.2）：
 * UPDATE 0 行不得笼统判为"状态被并发修改"，必须重查后区分。
 */
public enum MessageUpdateResult {

    /** UPDATE 影响 1 行，消息已更新 */
    UPDATED,

    /** 当前消息与规范化新消息相同（内存比较或重查确认），未发送/未生效 UPDATE */
    ALREADY_SAME,

    /** 重查发现 dcm_parse_status 已不是期望状态（被并发/人工修改） */
    STATUS_CHANGED,

    /** 状态相同、消息确实不同，但 UPDATE 未生效（如驱动 changed-rows 语义），进入有限重试/告警 */
    UPDATE_NOT_APPLIED
}
