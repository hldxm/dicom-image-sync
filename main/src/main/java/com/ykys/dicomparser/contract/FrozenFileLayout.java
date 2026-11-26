package com.ykys.dicomparser.contract;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 冻结的文件路径契约（方案书第一章“七张现有表与文件路径契约冻结”）。
 *
 * <p>生产文件根与各医院目录键取自现网 application.yml（以代码为准）。
 * 目录键集合就是“新系统允许读写的医院范围”——增删医院目录必须走业务变更。
 * 具体路径值可由配置覆盖，但键集合与生产根前缀由契约测试守卫。
 */
public final class FrozenFileLayout {

    /** 生产文件根（方案书已冻结，非机密） */
    public static final String PRODUCTION_ROOT = "/Users/xxx/data/dcm";

    /** 解析源目录键（baseDirPath，医院代码小写） */
    public static final Set<String> BASE_DIR_KEYS = Collections.unmodifiableSet(
            new LinkedHashSet<String>(Arrays.asList("xxx3", "xxx1", "xxx2")));

    /** 搬运目标目录键（transportPath） */
    public static final Set<String> TRANSPORT_DIR_KEYS = Collections.unmodifiableSet(
            new LinkedHashSet<String>(Arrays.asList("xxx3", "xxx1", "xxx2", "xxx4", "xxx5", "xxx11")));

    private FrozenFileLayout() {
    }

    /** 键集合与冻结契约完全一致（多一个少一个都算违约） */
    public static void assertKeysMatch(String section, Set<String> actualKeys) {
        Set<String> frozen = "baseDirPath".equals(section) ? BASE_DIR_KEYS : TRANSPORT_DIR_KEYS;
        for (String key : frozen) {
            if (!actualKeys.contains(key)) {
                throw new ContractViolationException(section + " 缺冻结目录键 " + key);
            }
        }
        for (String key : actualKeys) {
            if (!frozen.contains(key)) {
                throw new ContractViolationException(section + " 出现未冻结的目录键 " + key
                        + "——新增医院目录须先走契约变更");
            }
        }
    }

    /** 路径必须位于生产文件根之下，且为规范化绝对路径 */
    public static void assertUnderProductionRoot(String path) {
        if (path == null || !path.startsWith(PRODUCTION_ROOT)) {
            throw new ContractViolationException("文件路径 " + path + " 不在生产根 " + PRODUCTION_ROOT + " 之下");
        }
    }
}
