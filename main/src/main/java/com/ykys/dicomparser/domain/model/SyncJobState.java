package com.ykys.dicomparser.domain.model;

/**
 * 台账 14 态状态字典（代码设计 9.1，唯一合法状态集）。
 * 业务类不得散落魔法字符串；合法转移表冻结在 {@link com.ykys.dicomparser.domain.policy.LedgerTransitionPolicy}。
 *
 * <p>状态分类（领取与围栏语义，9.1）：
 * 终态 = 五个墓碑态；其中 FTP_BLOCKED/EMPTY_SOURCE/UNPARSEABLE 允许自动复活
 * （发现层快照比对出证据即回 OBSERVING），QUARANTINED/CANCELLED 只能人工。
 * 可停驻领取态 = 工作段中途的停靠状态（OBSERVING/TRANSFERRING/STAGED/APPENDING/REGISTERING），
 * 崩溃后租约过期可被同态重新领取接管（15 章崩溃矩阵）。
 */
public enum SyncJobState {

    DISCOVERED("已发现"),
    OBSERVING("静默判稳中"),
    READY("待下载"),
    TRANSFERRING("下载解析中"),
    STAGED("暂存待发布"),
    PARSED("文件已传输"),
    REGISTERING("注册中"),
    REGISTERED("影像文件已注册"),
    APPENDING("追加中"),
    FTP_BLOCKED("FTP持续不可达"),
    EMPTY_SOURCE("无可注册影像"),
    UNPARSEABLE("确定性解析失败"),
    QUARANTINED("已隔离"),
    CANCELLED("已取消");

    private final String chineseLabel;

    SyncJobState(String chineseLabel) {
        this.chineseLabel = chineseLabel;
    }

    /** 固定中文含义（运维查询口径，9.3）；不得拼接内部执行阶段或英文枚举 */
    public String chineseLabel() {
        return chineseLabel;
    }

    /** 五个真终态；REGISTERED 不算终态——发现层仍可转 APPENDING 追加 */
    public boolean isTerminal() {
        return this == FTP_BLOCKED || this == EMPTY_SOURCE || this == UNPARSEABLE
                || this == QUARANTINED || this == CANCELLED;
    }

    /** 终态中允许发现层自动复活的那部分（RevivalPolicy 判定证据，9.1） */
    public boolean isAutoRevivable() {
        return this == FTP_BLOCKED || this == EMPTY_SOURCE || this == UNPARSEABLE;
    }

    /** 工作段中途停靠态：租约过期后可同态重新领取（acquireLease）接管 */
    public boolean isParkedWorkState() {
        return this == OBSERVING || this == TRANSFERRING || this == STAGED
                || this == APPENDING || this == REGISTERING;
    }

    public static SyncJobState parse(String value) {
        for (SyncJobState state : values()) {
            if (state.name().equals(value)) {
                return state;
            }
        }
        throw new IllegalArgumentException("未知台账状态: " + value);
    }
}
