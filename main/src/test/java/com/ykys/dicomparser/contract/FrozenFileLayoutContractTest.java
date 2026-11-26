package com.ykys.dicomparser.contract;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 文件路径契约测试：application.yml 的 baseDirPath / transportPath
 * 键集合必须与冻结契约完全一致，值必须位于生产文件根之下。
 * 有人加医院目录、改根路径，此测试立即红。
 */
class FrozenFileLayoutContractTest {

    @Test
    void yamlDirKeysMatchFrozenLayout() {
        Map<String, Object> root = loadApplicationYml();

        @SuppressWarnings("unchecked")
        Map<String, Object> baseDirPath = (Map<String, Object>) root.get("baseDirPath");
        @SuppressWarnings("unchecked")
        Map<String, Object> transportPath = (Map<String, Object>) root.get("transportPath");
        assertNotNull(baseDirPath, "application.yml 缺 baseDirPath 段");
        assertNotNull(transportPath, "application.yml 缺 transportPath 段");

        FrozenFileLayout.assertKeysMatch("baseDirPath", lowerCased(baseDirPath.keySet()));
        FrozenFileLayout.assertKeysMatch("transportPath", lowerCased(transportPath.keySet()));

        for (Map.Entry<String, Object> e : baseDirPath.entrySet()) {
            FrozenFileLayout.assertUnderProductionRoot(String.valueOf(e.getValue()));
        }
        for (Map.Entry<String, Object> e : transportPath.entrySet()) {
            FrozenFileLayout.assertUnderProductionRoot(String.valueOf(e.getValue()));
        }
    }

    @Test
    void transportCoversEveryHospitalWithSourceDir() {
        // baseDirPath 是 transportPath 的子集：有解析源目录的医院必须有搬运目标目录
        assertTrue(FrozenFileLayout.TRANSPORT_DIR_KEYS.containsAll(FrozenFileLayout.BASE_DIR_KEYS),
                "transportPath 目录键必须覆盖全部 baseDirPath 目录键");
    }

    private static Set<String> lowerCased(Set<String> keys) {
        Set<String> out = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        out.addAll(keys);
        return out;
    }

    private static Map<String, Object> loadApplicationYml() {
        InputStream in = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream("application.yml");
        assertNotNull(in, "缺少 application.yml");
        try {
            return new Yaml().load(in);
        } finally {
            try {
                in.close();
            } catch (Exception ignore) {
                // ignored
            }
        }
    }
}
