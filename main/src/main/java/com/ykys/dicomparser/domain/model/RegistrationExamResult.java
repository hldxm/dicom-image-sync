package com.ykys.dicomparser.domain.model;

import lombok.Value;

/**
 * 单检查注册处理结果（代码设计 7.1，v6）。只用于调度方统计与日志，
 * 不进入数据库、不构成新状态。v6 无 BUSINESS_REJECTED——注册段不再
 * 产生既有负码；令牌被接管是独立结果（fencing：立即停写，不解释）。
 */
@Value
public class RegistrationExamResult {

    Type type;

    public enum Type {
        /** Oracle 事务提交成功且 REGISTERING→REGISTERED CAS 命中 */
        COMPLETED,
        /** 防御终局：注册侧判确定性非法，REGISTERING→QUARANTINED 交人工裁决 */
        BUSINESS_REJECTED,
        /** 暂不满足注册条件（防御行/文件待核查等），保持 REGISTERING */
        RETRYABLE,
        /** 令牌被接管（fencing）：立即停写，本轮让位，租约到期后由同态接管重做 */
        CLAIM_LOST,
        /** CAS 未命中且非令牌问题（状态被并发修改），本次执行整体让位 */
        CONCURRENT_CHANGE
    }

    public static RegistrationExamResult completed() {
        return new RegistrationExamResult(Type.COMPLETED);
    }

    public static RegistrationExamResult businessRejected() {
        return new RegistrationExamResult(Type.BUSINESS_REJECTED);
    }

    public static RegistrationExamResult retryable() {
        return new RegistrationExamResult(Type.RETRYABLE);
    }

    public static RegistrationExamResult claimLost() {
        return new RegistrationExamResult(Type.CLAIM_LOST);
    }

    public static RegistrationExamResult concurrentChange() {
        return new RegistrationExamResult(Type.CONCURRENT_CHANGE);
    }

    public boolean isCompleted() {
        return type == Type.COMPLETED;
    }
}
