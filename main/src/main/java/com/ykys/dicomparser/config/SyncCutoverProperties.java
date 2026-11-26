package com.ykys.dicomparser.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 切换水印工具配置（代码设计 10.4 / 18.8）：一次性只读工具的输入项。
 * 旧集合是旧进程侧事实，新程序读不到——必须由切换流程显式提供；
 * 与本程序注册角色覆盖医院重叠时工具拒绝生成（防止水印掩盖双写者）。
 * 输出为发布记录附件（JSON + SHA-256 校验文件），绝不写七张业务表。
 */
@Data
@Component
@ConfigurationProperties(prefix = "sync.cutover")
public class SyncCutoverProperties {

    /** 水印生成开关（CommandLineRunner，生成后进程退出） */
    private Watermark watermark = new Watermark();

    @Data
    public static class Watermark {

        private boolean enabled = false;

        /** 附件输出目录（发布记录归档位置） */
        private String outputDir = "cutover-watermark";

        /** 生成水印的医院清单；空 = 全部契约医院 */
        private List<String> hospitals = new ArrayList<String>();

        /** 旧下载任务仍在处理的医院（旧进程侧事实，人工提供） */
        private List<String> legacyDownloadHospitals = new ArrayList<String>();

        /** 旧注册任务仍在处理的医院；与新注册覆盖重叠即拒绝生成 */
        private List<String> legacyRegistrationHospitals = new ArrayList<String>();
    }
}
