package com.ykys.dicomparser.domain.model;

/**
 * sync_job 判死/观察计数列（代码设计 4.6/6.2）。持久化保证观察进度跨重启不丢；
 * 递增与清零都带令牌守卫（被接管的旧持有者写不进来）。
 * reviveTerminal 复活时五列统一清零（source_missing_count 连带其集合指纹
 * source_missing_fingerprint 一并清空）。
 */
public enum JobCounter {

    /** 观察轮数（OBSERVING 等待类消息累计，运维可见性） */
    OBSERVE("observe_count"),

    /** FTP 持续故障确认计数（FTP_BLOCKED 判定输入；任一成功连接清零） */
    FTP_FAILURE("ftp_failure_count"),

    /** 空目录连续观察计数（EMPTY_SOURCE 判定输入；任一非空快照清零） */
    EMPTY_OBSERVATION("empty_observation_count"),

    /** 源删悬行连续缺失观察计数（SOURCE_VANISHED 除名判定输入；悬行全回归或除名执行后清零）。
     *  证据口径=同一缺失集合才连续——source_missing_fingerprint 变化即重置（2026-09-23 审 F2） */
    SOURCE_MISSING("source_missing_count"),

    /** 非终态解析失败计数（连续失败告警阈值输入） */
    PARSE_FAILURE("parse_failure_count");

    private final String column;

    JobCounter(String column) {
        this.column = column;
    }

    /** 数据库列名（MyBatis 映射用；SQL 内以 choose 硬编码，不做字符串拼接） */
    public String column() {
        return column;
    }
}
