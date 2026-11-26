package com.ykys.dicomparser.contract;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 一张被冻结的外部表契约：表名、所属数据源、新系统依赖/写入的列集合。
 *
 * <p>列集合来自当前生产代码的 Mapper XML 与实体（以代码为准），
 * 是“新旧系统共享的外部契约”——字段增删必须走业务变更，不允许静默修改。
 */
public final class FrozenTable {

    private final String name;
    private final String datasource;
    private final String mapperXml;
    private final Set<String> columns;
    /** Mapper 是否显式枚举列（false = 生产查询用 select *，XML 不含列名） */
    private final boolean mapperEnumeratesColumns;

    public FrozenTable(String name, String datasource, String mapperXml, String... columns) {
        this(name, datasource, mapperXml, true, columns);
    }

    public FrozenTable(String name, String datasource, String mapperXml,
                       boolean mapperEnumeratesColumns, String... columns) {
        this.name = name;
        this.datasource = datasource;
        this.mapperXml = mapperXml;
        this.mapperEnumeratesColumns = mapperEnumeratesColumns;
        Set<String> set = new LinkedHashSet<String>();
        for (String c : columns) {
            if (c == null || c.trim().isEmpty()) {
                throw new ContractViolationException("表 " + name + " 存在空列名");
            }
            set.add(c);
        }
        this.columns = Collections.unmodifiableSet(set);
    }

    public String name() {
        return name;
    }

    public String datasource() {
        return datasource;
    }

    public String mapperXml() {
        return mapperXml;
    }

    public Set<String> columns() {
        return columns;
    }

    /** Mapper 是否显式枚举列（false = 生产查询用 select *，契约列来自实体映射） */
    public boolean mapperEnumeratesColumns() {
        return mapperEnumeratesColumns;
    }
}
