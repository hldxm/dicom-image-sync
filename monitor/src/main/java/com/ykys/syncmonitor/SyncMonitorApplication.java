package com.ykys.syncmonitor;

import com.ykys.syncmonitor.config.MonitorProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 影像抽取链路监控服务。
 *
 * <p>只读采集 360_db 台账与系统资源，向浏览器提供 JSON 接口与静态页面；
 * 自身状态库（sync_monitor）仅存趋势采样与告警历史。数据源在 live 模式下
 * 由 {@link com.ykys.syncmonitor.config.MonitorCollectorConfig} 手工构建，
 * 因此排除 DataSource 自动装配。
 */
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
@EnableConfigurationProperties(MonitorProperties.class)
@EnableScheduling
public class SyncMonitorApplication {

    public static void main(String[] args) {
        SpringApplication.run(SyncMonitorApplication.class, args);
    }
}
