package com.ykys.syncmonitor.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.annotation.PostConstruct;

/**
 * live 模式数据源装配（mock 模式下整个配置类不加载）。
 *
 * <p>两类故障区别对待：
 * <ul>
 *   <li>凭据缺失 = 部署配置错误 —— {@code @PostConstruct} 直接拒启，
 *       防止"忘配环境变量、页面默默跑在演示数据上"</li>
 *   <li>数据库暂不可达 = 网络故障 —— initializationFailTimeout=-1 不阻断启动，
 *       查询失败由 LiveCollector 降级为 warnings</li>
 * </ul>
 */
@Configuration
@ConditionalOnProperty(prefix = "sync-monitor", name = "mode", havingValue = "live")
public class MonitorCollectorConfig {

    private final MonitorProperties properties;

    public MonitorCollectorConfig(MonitorProperties properties) {
        this.properties = properties;
    }

    @PostConstruct
    void verifyCredentialsConfigured() {
        requireCredentials(properties.getDb360(),
                "SYNC_MONITOR_DB360_URL / SYNC_MONITOR_DB360_USERNAME / SYNC_MONITOR_DB360_PASSWORD");
        requireCredentials(properties.getMonitorDb(),
                "SYNC_MONITOR_MON_URL / SYNC_MONITOR_MON_USERNAME / SYNC_MONITOR_MON_PASSWORD");
    }

    private static void requireCredentials(MonitorProperties.Db db, String envHint) {
        if (isBlank(db.getUrl()) || isBlank(db.getUsername()) || isBlank(db.getPassword())) {
            throw new IllegalStateException("sync-monitor.mode=live 但数据源凭据未配置（环境变量 "
                    + envHint + "）。生产部署见 README；本地开发请用默认 mock 模式。");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    @Bean(destroyMethod = "close")
    public HikariDataSource db360DataSource() {
        return build(properties.getDb360(), true);
    }

    @Bean(destroyMethod = "close")
    public HikariDataSource dbMonitorDataSource() {
        return build(properties.getMonitorDb(), false);
    }

    private HikariDataSource build(MonitorProperties.Db db, boolean readonly) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(db.getUrl());
        config.setUsername(db.getUsername());
        config.setPassword(db.getPassword());
        config.setMaximumPoolSize(db.getMaximumPoolSize());
        // 库不可达时每个查询最多等 5 秒（默认 30 秒会让事故期间页面每个请求都转圈数分钟）
        config.setConnectionTimeout(5_000);
        config.setInitializationFailTimeout(-1);
        config.setPoolName(readonly ? "sync-monitor-db360" : "sync-monitor-dbmon");
        if (readonly) {
            // 只读账号之外的二道保险：会话级禁写
            config.setConnectionInitSql("SET SESSION TRANSACTION READ ONLY");
        }
        return new HikariDataSource(config);
    }
}
