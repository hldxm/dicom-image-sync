package com.ykys.dicomparser.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 角色所有权配置（代码设计 10.4 / 11.3）：下载/注册两个写角色独立开关。
 * 默认全部关闭——不配置即零行为变化，与旧链路并存互不干扰。
 * 影子模式（mode=SHADOW）：只读发现 + 受控意图制品，零业务表写入；
 * 生产以 ACTIVE 写角色运行时必须通过 StartupContractValidator 的
 * 所有权清单与 no-replace 策略门禁。hospitals 为空 = 覆盖全部契约医院。
 */
@Data
@Component
@ConfigurationProperties(prefix = "sync.roles")
public class RoleOwnershipProperties {

    private Role download = new Role();

    private Role registration = new Role();

    @Data
    public static class Role {

        /** 该角色是否启用（默认关） */
        private boolean enabled = false;

        /** ACTIVE | SHADOW（仅下载角色支持 SHADOW） */
        private String mode = "ACTIVE";

        /** 覆盖的医院 code 清单；空 = 全部契约医院 */
        private List<String> hospitals = new ArrayList<>();

        public boolean isShadow() {
            return "SHADOW".equalsIgnoreCase(mode == null ? "" : mode.trim());
        }

        public boolean coversHospital(String hospitalCode) {
            return hospitals == null || hospitals.isEmpty()
                    || hospitals.contains(hospitalCode);
        }
    }
}
