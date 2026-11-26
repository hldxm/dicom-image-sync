package com.ykys.dicomparser.domain.model;

import lombok.Value;

/**
 * 限速端点吞吐采样（download.throughput 小时事件的数据位）：
 * 自上次取数以来该端点令牌桶放行的字节数（清零式取数，窗口 = 两次
 * 取数的真实间隔，重启后首窗自然短于 1h，均值按真实窗算不失真）。
 */
@Value
public class ThrottleThroughput {

    /** 端点键（host:port） */
    String endpointKey;

    /** 事件归属院码（注册该桶的院；xxx5 四通道共享桶归一本体码） */
    String hospitalCode;

    /** 自上次取数以来放行字节数 */
    long bytes;

    /** 取数窗口真实时长（毫秒） */
    long elapsedMillis;

    /** 取数时点档位（true=夜间档） */
    boolean nightTier;
}
