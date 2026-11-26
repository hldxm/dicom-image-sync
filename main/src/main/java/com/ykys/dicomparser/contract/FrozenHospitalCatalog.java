package com.ykys.dicomparser.contract;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 医院目录契约（现网 10 院 + 医院5模态通道拆码 4 个，共 14 码）。
 *
 * <p>通道拆码（xxx5_ct/xxx5_dr/xxx5_mri/xxx5_pet，2026-09-18 方案 A + 2026-10-13 PET 通道）：医院5 FTP 按
 * 模态分五个 Serv-U 账号，一个医院 code 只能绑一个端点，故按通道拆码——同一
 * 数据域（domain .1.5，image360 按域归属与医院本体 xxx5 同域）各自跑发现/下载，
 * 台账按 code 天然隔离。
 * 发现/下载按通道码跑；医院级边界（注册串行、写者互斥、监控聚合）一律用
 * {@link #canonicalCode(String)} 归并到医院本体码。
 *
 * <p>E2E 与故障注入只允许使用 LOCALTEST 测试域（见 never-affect-production 铁律），
 * 真实医院域 ID 仅用于生产与 dev 库既有数据核对。
 */
public final class FrozenHospitalCatalog {

    /** E2E/测试唯一允许的域 ID */
    public static final String LOCALTEST_DOMAIN_ID = "LOCALTEST";

    private static final Map<String, String> CODE_TO_DOMAIN;
    private static final Map<String, String> DOMAIN_TO_NAME;
    /** 通道拆码 → 医院本体码（医院级互斥边界的归并依据） */
    private static final Map<String, String> CHANNEL_PARENT;

    static {
        Map<String, String> codeMap = new LinkedHashMap<String, String>();
        codeMap.put("xxx1", "1.3.6.1.4.1.10000.001.001.1.1");
        codeMap.put("xxx2", "1.3.6.1.4.1.10000.001.001.1.2");
        codeMap.put("xxx3", "1.3.6.1.4.1.10000.001.001.1.3");
        codeMap.put("xxx4", "1.3.6.1.4.1.10000.001.001.1.4");
        codeMap.put("xxx5", "1.3.6.1.4.1.10000.001.001.1.5");
        codeMap.put("xxx5_ct", "1.3.6.1.4.1.10000.001.001.1.5");
        codeMap.put("xxx5_dr", "1.3.6.1.4.1.10000.001.001.1.5");
        codeMap.put("xxx5_mri", "1.3.6.1.4.1.10000.001.001.1.5");
        codeMap.put("xxx5_pet", "1.3.6.1.4.1.10000.001.001.1.5");
        codeMap.put("xxx6", "1.3.6.1.4.1.10000.001.001.1.6");
        codeMap.put("xxx7", "1.3.6.1.4.1.10000.001.001.1.7");
        codeMap.put("xxx8", "1.3.6.1.4.1.10000.001.001.1.8");
        codeMap.put("xxx9", "1.3.6.1.4.1.10000.001.001.1.9");
        codeMap.put("xxx10", "1.3.6.1.4.1.10000.001.001.1.10");
        CODE_TO_DOMAIN = Collections.unmodifiableMap(codeMap);

        Map<String, String> nameMap = new LinkedHashMap<String, String>();
        nameMap.put("1.3.6.1.4.1.10000.001.001.1.1", "医院1");
        nameMap.put("1.3.6.1.4.1.10000.001.001.1.2", "医院2");
        nameMap.put("1.3.6.1.4.1.10000.001.001.1.3", "医院3");
        nameMap.put("1.3.6.1.4.1.10000.001.001.1.4", "医院4");
        nameMap.put("1.3.6.1.4.1.10000.001.001.1.5", "医院5");
        nameMap.put("1.3.6.1.4.1.10000.001.001.1.6", "医院6");
        nameMap.put("1.3.6.1.4.1.10000.001.001.1.7", "医院7");
        nameMap.put("1.3.6.1.4.1.10000.001.001.1.8", "医院8");
        nameMap.put("1.3.6.1.4.1.10000.001.001.1.9", "医院9");
        nameMap.put("1.3.6.1.4.1.10000.001.001.1.10", "医院10");
        DOMAIN_TO_NAME = Collections.unmodifiableMap(nameMap);

        Map<String, String> channelParent = new LinkedHashMap<String, String>();
        channelParent.put("xxx5_ct", "xxx5");
        channelParent.put("xxx5_dr", "xxx5");
        channelParent.put("xxx5_mri", "xxx5");
        channelParent.put("xxx5_pet", "xxx5");
        CHANNEL_PARENT = Collections.unmodifiableMap(channelParent);
    }

    private FrozenHospitalCatalog() {
    }

    public static Map<String, String> codeToDomain() {
        return CODE_TO_DOMAIN;
    }

    public static Map<String, String> domainToName() {
        return DOMAIN_TO_NAME;
    }

    public static boolean isKnownDomain(String domainId) {
        return domainId != null && DOMAIN_TO_NAME.containsKey(domainId);
    }

    /** E2E/故障注入的域白名单：仅 LOCALTEST */
    public static boolean isTestDomainAllowed(String domainId) {
        return LOCALTEST_DOMAIN_ID.equals(domainId);
    }

    /**
     * 通道拆码归并到医院本体码（xxx5_ct/xxx5_dr/xxx5_mri/xxx5_pet → xxx5）；
     * 医院本体与其余任意值（含进程身份等非医院码）原样返回。医院级互斥边界
     * （注册串行、写者重叠校验）必须经此归并——同一医院的通道拆码是同一写者。
     */
    public static String canonicalCode(String code) {
        return CHANNEL_PARENT.getOrDefault(code, code);
    }

    /** 契约校验：14 码 / 10 域；code 唯一、每码的域有名称映射且映射无死条目（供契约测试调用） */
    static void assertIntegrity() {
        if (CODE_TO_DOMAIN.size() != 14 || DOMAIN_TO_NAME.size() != 10) {
            throw new ContractViolationException("医院目录应为 14 码（10 院 + xxx5 四通道拆码）/ 10 域");
        }
        for (Map.Entry<String, String> e : CODE_TO_DOMAIN.entrySet()) {
            if (e.getValue() == null || e.getValue().trim().isEmpty()) {
                throw new ContractViolationException("医院 " + e.getKey() + " 的域为空");
            }
            if (!DOMAIN_TO_NAME.containsKey(e.getValue())) {
                throw new ContractViolationException("医院 " + e.getKey() + " 的域缺少名称映射");
            }
        }
        java.util.Set<String> usedDomains = new java.util.HashSet<String>(CODE_TO_DOMAIN.values());
        for (String domain : DOMAIN_TO_NAME.keySet()) {
            if (!usedDomains.contains(domain)) {
                throw new ContractViolationException("域 " + domain + " 的名称映射无对应医院（死条目）");
            }
        }
        for (Map.Entry<String, String> e : CHANNEL_PARENT.entrySet()) {
            if (!CODE_TO_DOMAIN.containsKey(e.getKey()) || !CODE_TO_DOMAIN.containsKey(e.getValue())) {
                throw new ContractViolationException("通道拆码映射失配: " + e.getKey()
                        + " → " + e.getValue() + "（拆码与本体都必须在医院目录内）");
            }
        }
    }
}
