package com.ykys.dicomparser.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 可见性验证配置（代码设计 12 章 / 18.8）：默认全关——保持零行为启动，
 * 注册角色启用后按需开启。复核调度按 status=3 抽近期样本幂等只读重验，
 * 窗口/样本上限受限避免给 Oracle/360 增加不可控负载。
 */
@Data
@Component
@ConfigurationProperties(prefix = "sync.verification")
public class SyncVerificationProperties {

    /** 注册成功后立即异步验证（12 章"提交后立即触发"入口）；默认关 */
    private boolean enabled = false;

    /** 定期只读复核调度开关（补做 2→3 后验证前崩溃的检查）；默认关 */
    private boolean schedulerEnabled = false;

    /** 复核抽样回看窗口（小时） */
    private int recheckWindowHours = 24;

    /** 单院单轮复核样本上限 */
    private int sampleLimit = 20;
}
