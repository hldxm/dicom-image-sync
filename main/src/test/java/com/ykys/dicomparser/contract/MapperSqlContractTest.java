package com.ykys.dicomparser.contract;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mapper SQL 契约：冻结列必须逐一出现在对应 Mapper XML 中。
 * 任何人改 Mapper 丢列/改列名，此测试立即红——这是"四表契约冻结"的可执行形态
 * （v6：image360 + Oracle 三表；hsd_exam/DWD 介质表随退役删除）。
 */
class MapperSqlContractTest {

    @Test
    void everyFrozenColumnAppearsInItsMapperXml() throws Exception {
        for (FrozenTable table : FrozenContract.tables()) {
            String xml = readResource(table.mapperXml());
            assertNotNull(xml, "缺少 Mapper 资源: " + table.mapperXml());
            for (String column : table.columns()) {
                assertTrue(xml.toUpperCase().contains(column.toUpperCase()),
                        table.name() + " 的冻结列 " + column + " 未出现在 " + table.mapperXml());
            }
        }
    }

    @Test
    void oracleInsertsUseFrozenSequences() throws Exception {
        assertTrue(readResource("mapper/StudyMapper.xml").contains("GENERALSTUDY_SEQ"));
        assertTrue(readResource("mapper/SeriesMapper.xml").contains("GENERALSERIES_SEQ"));
        assertTrue(readResource("mapper/ImageMapper.xml").contains("GENERALIMAGE_SEQ"));
    }

    @Test
    void imageInsertAllColumnsMatchSingleRowSave() throws Exception {
        // L2 批量化（2026-09-23）：OracleRegistrationMapper.insertImages 的
        // INSERT ALL 列集必须与 ImageMapper.save() 逐字一致（含顺序）——批量面
        // 是第二份插入 SQL，单一列源约束靠此钉住（丢列=批量行与单行形状分叉）
        List<String> saveColumns =
                imageInsertColumns(readResource("mapper/ImageMapper.xml"));
        List<String> batchColumns =
                imageInsertColumns(readResource("mapper/OracleRegistrationMapper.xml"));
        assertEquals(saveColumns, batchColumns,
                "insertImages 与 save() 的 GENERALIMAGE 列集必须逐字一致（含顺序）");
    }

    /** 提取首个 into GENERALIMAGE(...) 的列清单（原序；兼容 save() 与 INSERT ALL
     *  foreach 两形态——后者 insert all 与 into 之间隔着 foreach 标签） */
    private static List<String> imageInsertColumns(String xml) {
        Matcher matcher = Pattern.compile(
                "into\\s+GENERALIMAGE\\s*\\(([^)]*)\\)",
                Pattern.CASE_INSENSITIVE).matcher(xml);
        assertTrue(matcher.find(), "未找到 GENERALIMAGE 插入列清单");
        List<String> result = new ArrayList<String>();
        for (String column : matcher.group(1).split(",")) {
            result.add(column.trim());
        }
        return result;
    }

    private static String readResource(String path) throws Exception {
        InputStream in = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream(path);
        if (in == null) {
            return null;
        }
        try {
            Scanner scanner = new Scanner(in, StandardCharsets.UTF_8.name())
                    .useDelimiter("\\A");
            String text = scanner.hasNext() ? scanner.next() : "";
            scanner.close();
            return text;
        } finally {
            in.close();
        }
    }
}
