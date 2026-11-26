package com.ykys.dicomparser.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * 同步链路公共基建：Clock 统一注入（策略可测试性的关键）。
 */
@Configuration
public class SyncSupportConfiguration {

    @Bean
    public Clock syncClock() {
        return Clock.systemDefaultZone();
    }
}
