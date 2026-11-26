package com.ykys.dicomparser.config;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 生产指纹拒绝规则（纯代码，不连任何数据库） */
class RuntimeSafetyGuardTest {

    private static final Map<String, String> DEV_URLS;

    static {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("master", "jdbc:oracle:thin:@203.0.113.68:1521:ORCL");
        m.put("360", "jdbc:mysql://203.0.113.68:3307/360_db_bak?useSSL=false");
        DEV_URLS = Collections.unmodifiableMap(m);
    }

    @Test
    void devDatasourcesPass() {
        assertTrue(RuntimeSafetyGuard.check(DEV_URLS, null, false, false).isEmpty());
    }

    @Test
    void intranetProductionUrlIsRejected() {
        Map<String, String> urls = new LinkedHashMap<String, String>();
        urls.put("master", "jdbc:oracle:thin:@192.168.1.17:1521:orcl");
        List<String> violations = RuntimeSafetyGuard.check(urls, null, false, false);
        assertEquals(1, violations.size());
        assertTrue(violations.get(0).contains("192.168.1.17"));
    }

    @Test
    void productionUrlPassesOnlyWithExplicitAllow() {
        Map<String, String> urls = new LinkedHashMap<String, String>();
        urls.put("master", "jdbc:oracle:thin:@192.168.1.17:1521:orcl");
        assertTrue(RuntimeSafetyGuard.check(urls, null, true, false).isEmpty());
    }

    @Test
    void e2eModeRequiresDevDatasource() {
        List<String> violations = RuntimeSafetyGuard.check(DEV_URLS, null, false, true);
        assertTrue(violations.isEmpty(), "dev 库允许 E2E");

        Map<String, String> other = new LinkedHashMap<String, String>();
        other.put("dwd", "jdbc:mysql://10.20.30.40:3307/x?useSSL=false");
        violations = RuntimeSafetyGuard.check(other, null, false, true);
        assertEquals(1, violations.size(), "E2E 打非开发库必须拒绝");
    }

    @Test
    void productionFileRootIsRejected() {
        Map<String, String> roots = new LinkedHashMap<String, String>();
        roots.put("baseDirPath.xxx3", "/Users/xxx/data/dcm/xxx3/");
        List<String> violations = RuntimeSafetyGuard.check(DEV_URLS, roots, false, false);
        assertEquals(1, violations.size());
        assertTrue(violations.get(0).contains("xxx"));
    }

    @Test
    void intranetPrefix175IsRejectedUntilExplicitlyAllowed() {
        Map<String, String> urls = new LinkedHashMap<String, String>();
        urls.put("360", "jdbc:mysql://192.0.2.22:3306/360_db");
        List<String> violations = RuntimeSafetyGuard.check(urls, null, false, false);
        assertEquals(1, violations.size());
        assertTrue(violations.get(0).contains("192.0.2.22"));
        assertTrue(RuntimeSafetyGuard.check(urls, null, true, false).isEmpty(),
                "显式生产放行后通过");
    }

    @Test
    void xxxSoftwareFileRootIsRejected() {
        Map<String, String> roots = new LinkedHashMap<String, String>();
        roots.put("transportPath.xxx2", "/home/xxxSoftware/data/dcm/xxx2");
        List<String> violations = RuntimeSafetyGuard.check(DEV_URLS, roots, false, false);
        assertEquals(1, violations.size());
        assertTrue(violations.get(0).contains("xxxSoftware"));
    }

    @Test
    void hostExtractionHandlesBothDrivers() {
        assertEquals("203.0.113.68", RuntimeSafetyGuard.extractHost(
                "jdbc:oracle:thin:@203.0.113.68:1521:ORCL"));
        assertEquals("203.0.113.68", RuntimeSafetyGuard.extractHost(
                "jdbc:mysql://203.0.113.68:3307/360_db_bak"));
        assertEquals("192.168.1.24", RuntimeSafetyGuard.extractHost(
                "jdbc:oracle:thin:@192.168.1.24:1521:ORCL"));
    }
}
