package com.ykys.dicomparser.tools;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 影子差异报告工具（代码设计 5.7 / 16.5 / 待确认 #20）：
 * 对比"旧链路导出的 image360 行"与"新链路影子制品中的 IMAGE360_INTENT 记录"，
 * 输出三类差异：仅在旧 / 仅在新 / 同键字段不同。只读两个输入文件，
 * 报告打印到 stdout——不连数据库、不改任何数据，可在任意环境运行。
 *
 * <p>用法：java ... ShadowDiffReportTool &lt;legacy-export.jsonl&gt; &lt;shadow-intent.jsonl&gt;
 * 输入均为 JSONL，行内字段口径见 scripts/shadow/README.md。
 * 患者直接标识字段两侧均为 sha256 前 16 位哈希（#20 脱敏口径），只做等值比对。
 */
public final class ShadowDiffReportTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            System.err.println("用法: ShadowDiffReportTool <legacy-export.jsonl> <shadow-intent.jsonl>");
            System.exit(2);
        }
        int differences = report(Paths.get(args[0]), Paths.get(args[1]));
        System.exit(differences == 0 ? 0 : 1);
    }

    /** @return 差异条数（0 = 两侧一致） */
    public static int report(Path legacyFile, Path shadowFile) throws IOException {
        Map<String, Map<String, Object>> legacy = loadImage360Rows(legacyFile, false);
        Map<String, Map<String, Object>> shadow = loadImage360Rows(shadowFile, true);

        Set<String> onlyLegacy = new LinkedHashSet<String>(legacy.keySet());
        onlyLegacy.removeAll(shadow.keySet());
        Set<String> onlyShadow = new LinkedHashSet<String>(shadow.keySet());
        onlyShadow.removeAll(legacy.keySet());
        Set<String> common = new LinkedHashSet<String>(legacy.keySet());
        common.retainAll(shadow.keySet());

        List<String> fieldDiffKeys = new ArrayList<String>();
        Map<String, List<String>> fieldDiffs = new TreeMap<String, List<String>>();
        for (String key : common) {
            List<String> diffs = compareFields(legacy.get(key), shadow.get(key));
            if (!diffs.isEmpty()) {
                fieldDiffKeys.add(key);
                fieldDiffs.put(key, diffs);
            }
        }

        System.out.println("== 影子差异报告 ==");
        System.out.println("旧链路行数: " + legacy.size() + "  影子意图行数: " + shadow.size());
        System.out.println("-- 仅在旧链路 (" + onlyLegacy.size() + ")");
        for (String key : onlyLegacy) {
            System.out.println("  " + key);
        }
        System.out.println("-- 仅在新链路影子 (" + onlyShadow.size() + ")");
        for (String key : onlyShadow) {
            System.out.println("  " + key);
        }
        System.out.println("-- 同键字段不同 (" + fieldDiffKeys.size() + ")");
        for (Map.Entry<String, List<String>> entry : fieldDiffs.entrySet()) {
            System.out.println("  " + entry.getKey());
            for (String diff : entry.getValue()) {
                System.out.println("    " + diff);
            }
        }
        return onlyLegacy.size() + onlyShadow.size() + fieldDiffKeys.size();
    }

    /** 读取 JSONL：影子制品只取 IMAGE360_INTENT；旧链路导出全部视为 image360 行 */
    private static Map<String, Map<String, Object>> loadImage360Rows(Path file, boolean shadowFormat)
            throws IOException {
        Map<String, Map<String, Object>> rows = new LinkedHashMap<String, Map<String, Object>>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                Map<String, Object> row = MAPPER.readValue(line, Map.class);
                if (shadowFormat && !"IMAGE360_INTENT".equals(row.get("type"))) {
                    continue;
                }
                // 影子制品为展平格式（ShadowIntentRecord.toOrderedMap 把 payload 并入顶层），
                // 身份字段与业务字段同层；旧导出行本身就是平铺行
                String key = identityKey(row);
                if (rows.put(key, row) != null) {
                    System.err.println("警告: 同键多行（旧导出含重复行？）第" + lineNo + "行: " + key);
                }
            }
        }
        return rows;
    }

    /** 身份键：与 image360 业务键同口径（domain + series + sop + path + name） */
    private static String identityKey(Map<String, Object> payload) {
        return string(payload, "domainId") + "|" + string(payload, "seriesInstanceUid")
                + "|" + string(payload, "sopInstanceUid") + "|" + string(payload, "documentPath")
                + "|" + string(payload, "documentName");
    }

    /** 比对的等值字段（口径见 README）：标志、归属与落点 */
    private static List<String> compareFields(Map<String, Object> legacy, Map<String, Object> shadow) {
        List<String> diffs = new ArrayList<String>();
        for (String field : new String[] {"transportStatus", "parseStatus", "fileType",
                "storageId", "ftpCode", "sourceDocumentPath"}) {
            Object left = legacy.get(field);
            Object right = shadow.get(field);
            if (left == null ? right != null : !left.equals(right)) {
                diffs.add(field + ": 旧=" + left + " 新=" + right);
            }
        }
        return diffs;
    }

    private static String string(Map<String, Object> payload, String field) {
        Object value = payload.get(field);
        return value == null ? "" : String.valueOf(value);
    }

    private ShadowDiffReportTool() {
    }
}
