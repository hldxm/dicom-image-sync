package com.ykys.dicomparser.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 影子制品配置（代码设计 5.7 / 11.2；#20 口径 2026-08-26 冻结）：
 * root 不写死任何环境路径——开发=仓库外 local-run/shadow/，生产=/data/shadow-sync。
 * 是否启用影子模式由 sync.roles.download.mode=SHADOW 决定，root 为空时
 * 影子写入器为禁用态（编排层不得进入影子模式）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "sync.shadow")
public class SyncShadowProperties {

    /** 影子制品隔离根目录（绝对路径；不得与任何医院最终根重叠） */
    private String root = "";

    /** 保留期（天）：90 天或随切换发布附件归档，孰早；清理责任=运维指定人 */
    private int retentionDays = 90;
}
