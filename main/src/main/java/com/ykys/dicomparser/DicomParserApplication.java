package com.ykys.dicomparser;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * @author zzx
 * @date 2024/10/18 09:36
 */
@EnableScheduling
@SpringBootApplication
public class DicomParserApplication {
    public static void main(String[] args) {
        // args 必须透传：角色开关等命令行覆盖（如 --sync.roles.registration.enabled）
        // 依赖命令行属性源；旧代码漏传导致覆盖静默失效（PR-7 修复，不影响 env/config 部署）
        SpringApplication.run(DicomParserApplication.class, args);
    }
}
