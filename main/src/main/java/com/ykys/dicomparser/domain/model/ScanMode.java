package com.ykys.dicomparser.domain.model;

/**
 * 每院扫描模式（代码设计 4.4/11.2）：INCREMENTAL=水位内只做快照比对、
 * 水位外新目录入账（99% 常态）；FULL=bootstrap 回填，全部目录按新目录入账
 * （uk 幂等，已存在目录只走快照比对）。逐院配置，切换是运维操作。
 */
public enum ScanMode {

    INCREMENTAL,

    FULL;

    public static ScanMode parse(String value) {
        for (ScanMode mode : values()) {
            if (mode.name().equalsIgnoreCase(value)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("未知扫描模式: " + value + "（只允许 INCREMENTAL|FULL）");
    }
}
