package com.ykys.syncmonitor.collect.model;

/** 通用名称-数值对（状态分布、失败原因、存储占比等）。 */
public class NameValue {

    public String name;
    public long value;

    public NameValue() { }

    public NameValue(String name, long value) {
        this.name = name;
        this.value = value;
    }
}
