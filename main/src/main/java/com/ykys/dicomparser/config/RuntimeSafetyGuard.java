package com.ykys.dicomparser.config;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class RuntimeSafetyGuard {

    /** 已知开发数据源主机（小写比较） */
    private static final Set<String> KNOWN_DEV_HOSTS = Collections.unmodifiableSet(
            new LinkedHashSet<String>(Arrays.asList("203.0.113.68", "localhost", "127.0.0.1")));

    /** 生产文件根目录指纹（小写比较） */
    private static final Set<String> PROD_FILE_ROOT_FINGERPRINTS = Collections.unmodifiableSet(
            new LinkedHashSet<String>(Arrays.asList("/users/xxx", "/home/xxxsoftware")));

    /** 内网网段指纹（生产库所在网段，小写比较） */
    private static final Set<String> INTRANET_PREFIXES = Collections.unmodifiableSet(
            new LinkedHashSet<String>(Arrays.asList("192.168.", "192.0.2.")));

    private RuntimeSafetyGuard() {
    }

    /**
     * 校验一组数据源 URL 与文件根目录。
     *
     * @param datasourceUrls 数据源名 → JDBC URL（如 master → jdbc:oracle:thin:@...）
     * @param fileRoots      根目录名 → 路径（baseDirPath.* / transportPath.*）
     * @param allowProduction 显式生产放行标记（sync.allow-production）
     * @param e2eMode        E2E 模式标记（sync.e2e）
     * @return 违规描述列表；空列表表示通过
     */
    public static List<String> check(Map<String, String> datasourceUrls,
                                     Map<String, String> fileRoots,
                                     boolean allowProduction,
                                     boolean e2eMode) {
        List<String> violations = new ArrayList<String>();

        for (Map.Entry<String, String> e : nullSafe(datasourceUrls).entrySet()) {
            String url = e.getValue();
            if (url == null || url.trim().isEmpty()) {
                continue; // 未配置的数据源不参与校验（由各环境按需装配）
            }
            String host = extractHost(url);
            if (host == null) {
                violations.add("数据源 " + e.getKey() + " 的 URL 无法解析主机: " + url);
                continue;
            }
            boolean intranet = matchesAnyPrefix(host.toLowerCase(), INTRANET_PREFIXES);
            boolean knownDev = KNOWN_DEV_HOSTS.contains(host.toLowerCase());
            if (intranet && !allowProduction) {
                violations.add("数据源 " + e.getKey() + " 疑似生产内网地址(" + host
                        + ")，且未显式开启 sync.allow-production");
            }
            if (e2eMode && !knownDev && !allowProduction) {
                violations.add("E2E 模式(sync.e2e=true)下数据源 " + e.getKey()
                        + " 必须是开发库(203.0.113.68/localhost)，实际: " + host);
            }
        }

        for (Map.Entry<String, String> e : nullSafe(fileRoots).entrySet()) {
            String path = e.getValue();
            if (path != null && matchesAnyPrefix(path.toLowerCase(),
                    PROD_FILE_ROOT_FINGERPRINTS) && !allowProduction) {
                violations.add("文件根目录 " + e.getKey() + " 指向生产存储前缀"
                        + "(/Users/xxx,/home/xxxSoftware): " + path);
            }
        }
        return violations;
    }

    private static boolean matchesAnyPrefix(String value, Set<String> prefixes) {
        for (String prefix : prefixes) {
            if (value.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static <K, V> Map<K, V> nullSafe(Map<K, V> map) {
        return map == null ? new LinkedHashMap<K, V>() : map;
    }

    /** 从 JDBC URL 提取主机名；支持 jdbc:oracle:thin:@host:port:sid 与 jdbc:mysql://host:port/db */
    static String extractHost(String jdbcUrl) {
        if (jdbcUrl == null) {
            return null;
        }
        try {
            if (jdbcUrl.startsWith("jdbc:oracle:thin:@")) {
                String rest = jdbcUrl.substring("jdbc:oracle:thin:@".length());
                int colon = rest.indexOf(':');
                return colon > 0 ? rest.substring(0, colon) : rest;
            }
            if (jdbcUrl.startsWith("jdbc:mysql://")) {
                String rest = jdbcUrl.substring("jdbc:mysql://".length());
                int colon = rest.indexOf(':');
                return colon > 0 ? rest.substring(0, colon) : rest;
            }
            // 兜底：按 //host:port 形式解析
            URI uri = URI.create(jdbcUrl.substring(5));
            return uri.getHost();
        } catch (Exception ex) {
            return null;
        }
    }

}
