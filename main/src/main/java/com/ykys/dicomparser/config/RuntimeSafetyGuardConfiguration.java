package com.ykys.dicomparser.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 启动期安全门禁装配：收集数据源 URL 与文件根目录，交 {@link RuntimeSafetyGuard}
 * 校验，命中生产指纹即拒绝启动（fail-fast，早于 @Scheduled 首次触发）。
 *
 * <p>关闭方式：sync.safety-guard.enabled=false（仅限隔离测试环境）。
 * 生产放行：sync.allow-production=true（生产部署显式声明）。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "sync.safety-guard.enabled", havingValue = "true", matchIfMissing = true)
public class RuntimeSafetyGuardConfiguration implements SmartInitializingSingleton {

    private static final String[] DATASOURCE_KEYS = {
            "master", "360"
    };

    private final Environment environment;

    public RuntimeSafetyGuardConfiguration(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void afterSingletonsInstantiated() {
        Map<String, String> urls = new LinkedHashMap<String, String>();
        for (String ds : DATASOURCE_KEYS) {
            urls.put(ds, environment.getProperty(
                    "spring.datasource.dynamic.datasource." + ds + ".url"));
        }

        Map<String, String> roots = new LinkedHashMap<String, String>();
        for (String key : new String[]{"xxx3", "xxx1", "xxx2"}) {
            roots.put("baseDirPath." + key, environment.getProperty("baseDirPath." + key));
        }
        for (String key : new String[]{"xxx3", "xxx1", "xxx2", "xxx4", "xxx5", "xxx11"}) {
            roots.put("transportPath." + key, environment.getProperty("transportPath." + key));
        }

        boolean allowProduction = Boolean.parseBoolean(
                environment.getProperty("sync.allow-production", "false"));
        boolean e2eMode = Boolean.parseBoolean(
                environment.getProperty("sync.e2e", "false"));

        List<String> violations = RuntimeSafetyGuard.check(urls, roots, allowProduction, e2eMode);
        if (!violations.isEmpty()) {
            for (String v : violations) {
                log.error("[RuntimeSafetyGuard] 拒绝启动: {}", v);
            }
            throw new IllegalStateException("RuntimeSafetyGuard 检测到生产指纹，拒绝启动："
                    + violations);
        }
        log.info("[RuntimeSafetyGuard] 校验通过（allowProduction={}, e2e={}）",
                allowProduction, e2eMode);
    }
}
