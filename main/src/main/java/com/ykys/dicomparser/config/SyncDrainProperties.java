package com.ykys.dicomparser.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 安全排空配置（代码设计 13.3）：marker-file 指向受控标记文件路径，
 * 运维创建该文件即进入排空（停止领取新任务），删除即恢复。
 * 空 = 功能关闭（默认）。访问权限由部署侧限制该路径。
 */
@Data
@Component
@ConfigurationProperties(prefix = "sync.drain")
public class SyncDrainProperties {

    /** 排空标记文件路径；空 = 排空功能关闭 */
    private String markerFile = "";
}
