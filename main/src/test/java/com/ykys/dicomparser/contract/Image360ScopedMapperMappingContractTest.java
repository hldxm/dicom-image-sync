package com.ykys.dicomparser.contract;

import com.ykys.dicomparser.domain.model.Image360Record;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.executor.resultset.DefaultResultSetHandler;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ResultMap;
import org.apache.ibatis.mapping.ResultMapping;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.RowBounds;
import org.junit.jupiter.api.Test;

import javax.sql.rowset.CachedRowSet;
import javax.sql.rowset.RowSetMetaDataImpl;
import javax.sql.rowset.RowSetProvider;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * image360 结果映射离线契约（20260929 外审 C25-1 回归）：
 * Image360Record 无缺省构造函数（@Value 全参构造），MyBatis 走按列序的
 * 构造器自动装配——resultMap 列集与构造参数必须逐位相等；模型加实例字段
 * 而不同步映射，库内读回即在构造装配时越界断链（存量接管/发布预检/
 * upsert/注册计划/可见性验证全部读路径命中即炸，且单测假仓储＋builder
 * 构造对此零覆盖——只有真 MyBatis 映射能拦）。
 * 本类用真 MyBatis＋真 mapper XML＋离线 CachedRowSet（不连数据库，
 * 区别于 devdb 门控契约测试）：①结构断言 recordMap 列数==唯一构造器参数数；
 * ②行为断言构造装配按列位回填（DICOM 全列行＋附件 SOP 空行）；
 * ③四个作用域 SELECT 共用 recordMap。
 */
class Image360ScopedMapperMappingContractTest {

    private static final String MAPPER_XML =
            "src/main/resources/mapper/Image360ScopedMapper.xml";
    private static final String NS = "com.ykys.dicomparser.mapper.Image360ScopedMapper";

    private Configuration loadConfiguration() throws Exception {
        Configuration cfg = new Configuration();
        cfg.setMapUnderscoreToCamelCase(true);
        try (InputStream in = Files.newInputStream(Paths.get(MAPPER_XML))) {
            new XMLMapperBuilder(in, cfg, MAPPER_XML, cfg.getSqlFragments()).parse();
        }
        return cfg;
    }

    private List<ResultMapping> recordMappings(Configuration cfg) {
        return cfg.getResultMap(NS + ".recordMap").getResultMappings();
    }

    @Test
    void recordMapColumnCountMatchesConstructorArity() throws Exception {
        // C25-1 防回归钉：29 列现网契约 ↔ 唯一构造器逐位相等。加字段必须
        // 同步显式构造映射或改回 DTO 契约，否则本断言先红。
        Configuration cfg = loadConfiguration();
        ConstructorInfo ctor = soleConstructor();
        assertEquals(recordMappings(cfg).size(), ctor.parameterCount,
                "recordMap 列数与唯一构造器参数数必须相等（按列序构造装配）");
        assertEquals(29, ctor.parameterCount, "29 列现网契约（DicomParseTaskV3Async 写入口径）");
    }

    @Test
    void fourScopedSelectsShareRecordMap() throws Exception {
        Configuration cfg = loadConfiguration();
        for (String selectId : Arrays.asList("selectByDomainSeriesAndSop",
                "selectByDomainPathAndName", "selectByDomainAndSeries",
                "selectTransportedRecordsUnderPrefix")) {
            MappedStatement ms = cfg.getMappedStatement(NS + "." + selectId);
            List<ResultMap> resultMaps = ms.getResultMaps();
            assertEquals(1, resultMaps.size(), selectId + " 应绑单一 resultMap");
            assertEquals(NS + ".recordMap", resultMaps.get(0).getId(),
                    selectId + " 必须共用 recordMap");
        }
    }

    @Test
    void mapsDicomRowThroughRealConstructorAutomapping() throws Exception {
        Image360Record row = mapSingleRow(new HashMap<String, Object>());
        // 字符串单元填的是属性名：值对上即证明按列位装配（列 i → 构造参数 i）
        assertEquals("domainId", row.getDomainId());
        assertEquals("seriesInstanceUid", row.getSeriesInstanceUid());
        assertEquals("sopInstanceUid", row.getSopInstanceUid());
        assertEquals("documentPath", row.getDocumentPath());
        assertEquals("documentName", row.getDocumentName());
        assertEquals("sourceDocumentPath", row.getSourceDocumentPath());
        assertEquals("ftpCode", row.getFtpCode());
        assertEquals("modality", row.getModality());
        assertEquals("fileType", row.getFileType());
        assertEquals(Integer.valueOf(1), row.getStorageId());
        assertEquals(Integer.valueOf(1), row.getInstanceNumber());
        assertEquals(Integer.valueOf(1), row.getTransportStatus());
        assertEquals(Integer.valueOf(1), row.getParseStatus());
        assertNotNull(row.getReceiveTime());
        assertNotNull(row.getInstanceCreationDate());
        assertNotNull(row.getAcquisitionDate());
        assertTrue(row.isSuccessRow());
    }

    @Test
    void mapsAttachmentRowWithNullSopAndNullMetadata() throws Exception {
        // 附件行形态：sop 恒空、DICOM 元数据列空（附件永不解析）、成功标志 1/1
        Map<String, Object> overrides = new HashMap<String, Object>();
        for (String nullColumn : Arrays.asList("sop_instance_uid", "modality",
                "sop_class_uid", "image_type", "patient_orientation")) {
            overrides.put(nullColumn, null);
        }
        overrides.put("instance_number", null);
        overrides.put("file_type", "jpg");
        Image360Record row = mapSingleRow(overrides);
        assertNull(row.getSopInstanceUid(), "附件结构性无 SOP");
        assertNull(row.getModality());
        assertNull(row.getInstanceNumber(), "Integer 列空值经 wasNull 路径回填 null");
        assertEquals("jpg", row.getFileType());
        assertEquals(Integer.valueOf(1), row.getTransportStatus());
        assertEquals(Integer.valueOf(1), row.getParseStatus());
        assertTrue(row.isSuccessRow());
        assertTrue(!row.isFailureBoundaryRow(), "成功行不是失败边界行");
    }

    // ==================== 离线映射基建（真 DefaultResultSetHandler，无数据库） ====================

    private static final class ConstructorInfo {
        final java.lang.reflect.Constructor<?> constructor;
        final int parameterCount;

        ConstructorInfo(java.lang.reflect.Constructor<?> constructor, int parameterCount) {
            this.constructor = constructor;
            this.parameterCount = parameterCount;
        }
    }

    private ConstructorInfo soleConstructor() {
        java.lang.reflect.Constructor<?>[] ctors = Image360Record.class.getDeclaredConstructors();
        assertEquals(1, ctors.length, "Image360Record 应只有 @Value 全参构造（无缺省构造）");
        return new ConstructorInfo(ctors[0], ctors[0].getParameterTypes().length);
    }

    /** 覆盖表：列名 → 值（null 或字面量）；未覆盖的字符串列填属性名、数值列填 1 */
    private Image360Record mapSingleRow(Map<String, Object> overrides) throws Exception {
        Configuration cfg = loadConfiguration();
        List<ResultMapping> mappings = recordMappings(cfg);
        RowSetMetaDataImpl md = new RowSetMetaDataImpl();
        md.setColumnCount(mappings.size());
        for (int i = 0; i < mappings.size(); i++) {
            ResultMapping m = mappings.get(i);
            int type = m.getJavaType() == Integer.class ? Types.INTEGER
                    : java.util.Date.class.isAssignableFrom(m.getJavaType())
                    ? Types.TIMESTAMP : Types.VARCHAR;
            md.setColumnName(i + 1, m.getColumn());
            md.setColumnLabel(i + 1, m.getColumn());
            md.setColumnType(i + 1, type);
            md.setNullable(i + 1, ResultSetMetaDataNullable());
        }
        CachedRowSet rows = RowSetProvider.newFactory().createCachedRowSet();
        rows.setMetaData(md);
        rows.moveToInsertRow();
        for (int i = 0; i < mappings.size(); i++) {
            String column = mappings.get(i).getColumn();
            Object value = overrides.containsKey(column)
                    ? overrides.get(column) : mappings.get(i).getProperty();
            if (value == null) {
                rows.updateNull(i + 1);
            } else if (md.getColumnType(i + 1) == Types.INTEGER) {
                rows.updateInt(i + 1, 1);
            } else if (md.getColumnType(i + 1) == Types.TIMESTAMP) {
                rows.updateTimestamp(i + 1, new Timestamp(1L));
            } else {
                rows.updateString(i + 1, String.valueOf(value));
            }
        }
        rows.insertRow();
        rows.moveToCurrentRow();
        rows.beforeFirst();
        return (Image360Record) handleWithRealResultSetHandler(cfg, proxyResultSet(rows));
    }

    private static int ResultSetMetaDataNullable() {
        return java.sql.ResultSetMetaData.columnNullable;
    }

    /** JDK 8 CachedRowSet 缺 isClosed()——代理补齐该方法，其余透传 */
    private ResultSet proxyResultSet(CachedRowSet rows) {
        return (ResultSet) Proxy.newProxyInstance(
                getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, params) -> {
                    if (method.getName().equals("isClosed")) {
                        return false;
                    }
                    try {
                        return method.invoke(rows, params);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static ClassLoader getClassLoader() {
        return Image360ScopedMapperMappingContractTest.class.getClassLoader();
    }

    private Object handleWithRealResultSetHandler(Configuration cfg, ResultSet jdbc)
            throws Exception {
        MappedStatement ms = cfg.getMappedStatement(NS + ".selectByDomainPathAndName");
        DefaultResultSetHandler handler = new DefaultResultSetHandler(null, ms, null, null,
                ms.getBoundSql(new HashMap<String, Object>()), RowBounds.DEFAULT);
        Statement stmt = mock(Statement.class);
        when(stmt.getResultSet()).thenReturn(jdbc);
        when(stmt.getMoreResults()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(-1);
        List<Object> result = handler.handleResultSets(stmt);
        assertEquals(1, result.size(), "应恰好装配一行");
        return result.get(0);
    }
}
