package com.ykys.dicomparser.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 文件系统组件参数（代码设计 13 章配置结构 sync.filesystem.*）。
 * no-replace.strategy 缺省 none：未部署期冻结策略前禁止下载角色（能力探测返回不支持）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "sync.filesystem")
public class SyncFilesystemProperties {

    /** 医院本地根下的暂存目录名 */
    private String stagingDirectoryName = ".sync-staging";

    /** 磁盘高水位百分比，达到后本轮停止领取新检查（v3.16：缺省 85→95，给切换后存量回补让出余量） */
    private int highWatermarkPercent = 95;

    /** 失败工作区 TTL（小时），只允许按 traceId 归属 + TTL 校验的清理器处理 */
    private int stagingRetentionHours = 24;

    private final NoReplace noReplace = new NoReplace();

    @Data
    public static class NoReplace {

        /** hard-link | native-no-replace | none（none 时禁止下载角色） */
        private String strategy = "none";

        /** 原生实现制品审计用的能力报告 SHA-256 */
        private String capabilityReportSha256 = "";

        public boolean isHardLink() {
            return "hard-link".equals(strategy);
        }

        public boolean isNativeNoReplace() {
            return "native-no-replace".equals(strategy);
        }
    }
}
