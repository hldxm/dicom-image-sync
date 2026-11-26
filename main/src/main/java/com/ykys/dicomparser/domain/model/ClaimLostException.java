package com.ykys.dicomparser.domain.model;

/**
 * 围栏信号（代码设计 5.1/8.2）：租约过期被接管（或状态已被其他路径流转），
 * 本持有者必须立即停写、不做任何补偿写。编排统一 catch 后按 CLAIM_LOST 放弃本轮。
 */
public class ClaimLostException extends RuntimeException {

    private final StateTransitionResult reason;

    public ClaimLostException(StateTransitionResult reason, String detail) {
        super("台账写入被围栏拒绝（" + reason + "）：" + detail);
        this.reason = reason;
    }

    public StateTransitionResult getReason() {
        return reason;
    }
}
