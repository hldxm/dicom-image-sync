package com.ykys.dicomparser.contract;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev 库活契约验证：只读查询 information_schema / USER_TAB_COLUMNS，
 * 断言四张冻结表（image360 + Oracle 三表）与冻结列在开发库真实存在
 * （v6：hsd_exam/DWD 介质表已退役，不再校验）。
 *
 * <p>铁律：只允许打 203.0.113.68 dev 库，只读，不碰任何数据行；
 * 未显式开启 -Dsync.devdb.enabled=true 时全部跳过（CI 安全）。
 * 连接参数可用系统属性覆盖：sync.devdb.mysql.url / sync.devdb.oracle.url /
 * sync.devdb.mysql.user / sync.devdb.mysql.password /
 * sync.devdb.oracle.user / sync.devdb.oracle.password。
 * 两库用户名不同（MySQL root / Oracle xxx_user），需分别提供。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DevDbContractTest {

    private static final String GATE = "sync.devdb.enabled";

    private static String mysqlUrl() {
        return System.getProperty("sync.devdb.mysql.url",
                "jdbc:mysql://203.0.113.68:3307/360_db_bak?characterEncoding=utf-8&useSSL=false");
    }

    private static String oracleUrl() {
        return System.getProperty("sync.devdb.oracle.url",
                "jdbc:oracle:thin:@203.0.113.68:1521:ORCL");
    }

    private static String mysqlUser() {
        return System.getProperty("sync.devdb.mysql.user",
                System.getProperty("sync.devdb.user", null));
    }

    private static String mysqlPassword() {
        return System.getProperty("sync.devdb.mysql.password",
                System.getProperty("sync.devdb.password", null));
    }

    private static String oracleUser() {
        return System.getProperty("sync.devdb.oracle.user",
                System.getProperty("sync.devdb.user", null));
    }

    private static String oraclePassword() {
        return System.getProperty("sync.devdb.oracle.password",
                System.getProperty("sync.devdb.password", null));
    }

    @BeforeAll
    static void requireExplicitGateAndCredentials() {
        Assumptions.assumeTrue(Boolean.parseBoolean(System.getProperty(GATE, "false")),
                "未开启 -D" + GATE + "=true，跳过 dev 库活契约验证");
        Assumptions.assumeTrue(mysqlUser() != null && mysqlPassword() != null
                        && oracleUser() != null && oraclePassword() != null,
                "未提供 dev 库凭据（MySQL: -Dsync.devdb.mysql.user/-Dsync.devdb.mysql.password；"
                        + "Oracle: -Dsync.devdb.oracle.user/-Dsync.devdb.oracle.password），跳过");
    }

    @Test
    void mysqlTablesAndColumnsMatchFrozenContract() throws Exception {
        assertMysql(FrozenContract.IMAGE_360);
    }

    @Test
    void oracleTablesAndColumnsMatchFrozenContract() throws Exception {
        assertOracle(FrozenContract.GENERAL_STUDY);
        assertOracle(FrozenContract.GENERAL_SERIES);
        assertOracle(FrozenContract.GENERAL_IMAGE);
    }

    private static void assertMysql(FrozenTable table) throws Exception {
        Set<String> columns = mysqlColumns(table.name());
        for (String col : table.columns()) {
            assertTrue(columns.contains(col.toUpperCase()),
                    table.name() + " 缺冻结列 " + col + "，实际列: " + columns);
        }
    }

    private static Set<String> mysqlColumns(String table) throws Exception {
        Class.forName("com.mysql.cj.jdbc.Driver");
        Set<String> columns = new HashSet<String>();
        Connection conn = DriverManager.getConnection(mysqlUrl(), mysqlUser(), mysqlPassword());
        try {
            Statement st = conn.createStatement();
            ResultSet rs = st.executeQuery(
                    "SELECT COLUMN_NAME FROM information_schema.COLUMNS"
                            + " WHERE TABLE_SCHEMA = DATABASE()"
                            + " AND UPPER(TABLE_NAME) = '" + table.toUpperCase() + "'");
            while (rs.next()) {
                columns.add(rs.getString(1).toUpperCase());
            }
            rs.close();
            st.close();
        } finally {
            conn.close();
        }
        assertTrue(!columns.isEmpty(), "开发库 MySQL 中不存在表 " + table);
        return columns;
    }

    private static void assertOracle(FrozenTable table) throws Exception {
        Class.forName("oracle.jdbc.OracleDriver");
        Set<String> columns = new HashSet<String>();
        Connection conn = DriverManager.getConnection(oracleUrl(), oracleUser(), oraclePassword());
        try {
            Statement st = conn.createStatement();
            ResultSet rs = st.executeQuery(
                    "SELECT COLUMN_NAME FROM USER_TAB_COLUMNS WHERE TABLE_NAME = '"
                            + table.name() + "'");
            while (rs.next()) {
                columns.add(rs.getString(1));
            }
            rs.close();
            st.close();
        } finally {
            conn.close();
        }
        assertTrue(!columns.isEmpty(), "开发库 Oracle 中不存在表 " + table.name());
        for (String col : table.columns()) {
            assertTrue(columns.contains(col),
                    table.name() + " 缺冻结列 " + col + "，实际列: " + columns);
        }
    }
}
