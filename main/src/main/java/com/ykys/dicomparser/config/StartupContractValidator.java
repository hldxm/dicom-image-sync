package com.ykys.dicomparser.config;

import com.ykys.dicomparser.contract.FrozenHospitalCatalog;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * 启动契约校验器（代码设计 10.4 / 11.3 / 16.5）：全部单例就绪后执行一次，
 * 命中违规抛 IllegalStateException 阻止进程带伤运行。校验项：
 * 1. RuntimeSafetyGuard 生产指纹（文件根含影子根；数据源 URL 一期暂不接入，
 *    E2E 阶段补齐真实 URL 装配）；
 * 2. ACTIVE 下载写角色：no-replace 策略必须已部署期冻结（hard-link/native-no-replace）；
 * 3. 影子模式：sync.shadow.root 必须配置（待确认 #20 冻结口径）；
 * 4. 生产放行 + 任一写角色启用：所有权清单必须存在且新旧写者集合互斥；
 * 5. 注册 ACTIVE：覆盖范围内每家医院必须配置已审批的部分序列策略（7.2/18.7）。
 * 默认（角色全关）不抛任何违规——与旧链路并存零影响。
 */
@Component
public class StartupContractValidator implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(StartupContractValidator.class);

    private final RoleOwnershipProperties roleOwnership;
    private final SyncFilesystemProperties filesystemProperties;
    private final SyncShadowProperties shadowProperties;
    private final HospitalProfileProperties profileProperties;
    private final boolean allowProduction;
    private final String ownershipManifestPath;

    public StartupContractValidator(RoleOwnershipProperties roleOwnership,
                                    SyncFilesystemProperties filesystemProperties,
                                    SyncShadowProperties shadowProperties,
                                    HospitalProfileProperties profileProperties,
                                    @Value("${sync.allow-production:false}") boolean allowProduction,
                                    @Value("${sync.safety.ownership-manifest:}") String ownershipManifestPath) {
        this.roleOwnership = roleOwnership;
        this.filesystemProperties = filesystemProperties;
        this.shadowProperties = shadowProperties;
        this.profileProperties = profileProperties;
        this.allowProduction = allowProduction;
        this.ownershipManifestPath = ownershipManifestPath;
    }

    @Override
    public void afterSingletonsInstantiated() {
        List<String> violations = new ArrayList<String>();

        // 1. 生产指纹：医院文件根 + 影子根
        Map<String, String> fileRoots = new LinkedHashMap<String, String>();
        for (HospitalProfile profile : profileProperties.buildProfiles().values()) {
            if (profile.getFinalRoot() != null && !profile.getFinalRoot().trim().isEmpty()) {
                fileRoots.put("final-root:" + profile.getHospitalCode(), profile.getFinalRoot());
            }
        }
        if (shadowProperties.getRoot() != null && !shadowProperties.getRoot().trim().isEmpty()) {
            fileRoots.put("shadow-root", shadowProperties.getRoot());
        }
        violations.addAll(RuntimeSafetyGuard.check(
                new LinkedHashMap<String, String>(), fileRoots, allowProduction, false));

        boolean downloadActive = roleOwnership.getDownload().isEnabled()
                && !roleOwnership.getDownload().isShadow();
        boolean registrationActive = roleOwnership.getRegistration().isEnabled();
        boolean anyWriteRole = downloadActive || registrationActive;

        if (roleOwnership.getDownload().isEnabled()) {
            // 2. ACTIVE 下载写角色的 no-replace 部署门禁
            if (downloadActive) {
                String strategy = filesystemProperties.getNoReplace().getStrategy();
                if (!filesystemProperties.getNoReplace().isHardLink()
                        && !filesystemProperties.getNoReplace().isNativeNoReplace()) {
                    violations.add("下载写角色启用但 no-replace 策略未部署期冻结（当前="
                            + strategy + "，允许 hard-link | native-no-replace）");
                }
            }
            // 3. 影子模式根目录（#20）
            if (roleOwnership.getDownload().isShadow()
                    && (shadowProperties.getRoot() == null
                    || shadowProperties.getRoot().trim().isEmpty())) {
                violations.add("影子模式启用但 sync.shadow.root 未配置（待确认 #20 冻结口径）");
            }
        }
        if (registrationActive && roleOwnership.getRegistration().isShadow()) {
            violations.add("注册角色不支持影子模式（mode 只允许 ACTIVE）");
        }
        // 5. 注册 ACTIVE：覆盖范围内每家医院必须显式配置 oracle-hospital-id
        //   （4.7：GENERALSTUDY.HOSPITALID 血缘来源；配数值或留空=写 NULL
        //   均算已配置，缺失则注册角色不得启动——防漏配静默写 NULL）
        if (registrationActive) {
            for (HospitalProfile profile : profileProperties.buildProfiles().values()) {
                if (!roleOwnership.getRegistration().coversHospital(profile.getHospitalCode())) {
                    continue;
                }
                if (!profile.isOracleHospitalIdConfigured()) {
                    violations.add("注册角色启用但医院 " + profile.getHospitalCode()
                            + " 未配置 Oracle 院内码"
                            + "（sync.hospitals." + profile.getHospitalCode()
                            + ".oracle-hospital-id，配数值或留空=写 NULL）");
                }
            }
        }

        // 4. 生产 + 写角色：所有权清单
        if (allowProduction && anyWriteRole) {
            violations.addAll(validateOwnershipManifest(downloadActive, registrationActive));
        }

        if (!violations.isEmpty()) {
            throw new IllegalStateException("启动契约校验失败（拒绝启动）:\n - "
                    + String.join("\n - ", violations));
        }
        logStartupState(downloadActive, registrationActive);
    }

    /** 所有权清单（Properties 格式）：legacy/new × download/registration 逗号清单，同角色新旧互斥 */
    private List<String> validateOwnershipManifest(boolean downloadActive,
                                                   boolean registrationActive) {
        List<String> violations = new ArrayList<String>();
        if (ownershipManifestPath == null || ownershipManifestPath.trim().isEmpty()) {
            violations.add("生产环境启用写角色必须配置 sync.safety.ownership-manifest");
            return violations;
        }
        Properties manifest = new Properties();
        try (InputStream in = Files.newInputStream(Paths.get(ownershipManifestPath.trim()))) {
            manifest.load(in);
        } catch (IOException e) {
            violations.add("所有权清单不可读: " + ownershipManifestPath + " (" + e.getMessage() + ")");
            return violations;
        }
        if (downloadActive) {
            Set<String> newWriters = split(manifest.getProperty("new-download"));
            if (newWriters.isEmpty()) {
                violations.add("所有权清单缺少 new-download（本进程是下载写者，必须登记）");
            }
            violations.addAll(checkDisjoint("download", newWriters,
                    split(manifest.getProperty("legacy-download"))));
        }
        if (registrationActive) {
            Set<String> newWriters = split(manifest.getProperty("new-registration"));
            if (newWriters.isEmpty()) {
                violations.add("所有权清单缺少 new-registration（本进程是注册写者，必须登记）");
            }
            violations.addAll(checkDisjoint("registration", newWriters,
                    split(manifest.getProperty("legacy-registration"))));
        }
        return violations;
    }

    private List<String> checkDisjoint(String role, Set<String> newWriters, Set<String> legacy) {
        List<String> violations = new ArrayList<String>();
        Set<String> overlap = canonicalize(newWriters);
        overlap.retainAll(canonicalize(legacy));
        if (!overlap.isEmpty()) {
            violations.add("所有权清单 " + role + " 角色新旧写者重叠（医院级归并后）: "
                    + overlap + " new=" + newWriters + " legacy=" + legacy
                    + "（同角色同一时刻只能有一个生产写者；通道拆码与医院本体是同一医院）");
        }
        return violations;
    }

    /** 医院码先归并医院本体再比较（xxx5_ct 与 xxx5 同院同域）；进程身份等非医院码原样保留 */
    private static Set<String> canonicalize(Set<String> codes) {
        Set<String> out = new HashSet<String>();
        for (String code : codes) {
            out.add(FrozenHospitalCatalog.canonicalCode(code));
        }
        return out;
    }

    private Set<String> split(String value) {
        Set<String> out = new HashSet<String>();
        if (value == null) {
            return out;
        }
        for (String item : value.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private void logStartupState(boolean downloadActive, boolean registrationActive) {
        if (!roleOwnership.getDownload().isEnabled() && !roleOwnership.getRegistration().isEnabled()) {
            log.info("同步角色全部关闭（默认零行为），仅启动契约校验通过");
            return;
        }
        log.info("同步角色状态: download={} registration={} 影子制品根={} 生产放行={}",
                roleOwnership.getDownload().isEnabled()
                        ? (roleOwnership.getDownload().isShadow() ? "SHADOW" : "ACTIVE") : "off",
                registrationActive ? "ACTIVE" : "off",
                shadowProperties.getRoot() == null || shadowProperties.getRoot().trim().isEmpty()
                        ? "(未配置)" : shadowProperties.getRoot(),
                allowProduction);
    }
}
