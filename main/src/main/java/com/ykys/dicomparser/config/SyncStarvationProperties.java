package com.ykys.dicomparser.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 断供看门狗配置（2026-09，代码设计 13.1）：每院日吞吐地板巡检
 * （sync.hospitals.<code>.starvation.*）。缺省 enabled=true 但全院
 * 无地板配置 = 零行为——地板才是真正的门禁；等待期新院不配即不巡检。
 * 纯只读巡检 + 跌破时一条事件，无业务表写入。
 */
@Data
@Component
@ConfigurationProperties(prefix = "sync.starvation")
public class SyncStarvationProperties {

    /** 断供看门狗总开关（含事件写入） */
    private boolean enabled = true;
}
