package com.ykys.dicomparser.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * FTP 会话池配置（20260927 提速方案二：跨检查/跨块连接复用）。
 * F-06 已做批内复用（一检查批一条连接），剩余固定开销=每次
 * sessionFactory.open 的 connect+login+QUIT（Serv-U 实测约 1-2 秒）：
 * 下载每检查 2 次（批快照 scanTree + 下载会话）、扫描每块 1 次。
 * 池化在工厂层透明生效（open 借 / close 还），全部调用点零改动受益。
 * 失败语义等价：IO 异常置脏不回池、闲置借出前 NOOP 验活、
 * BatchDownloadSession 原有"IO 失败重连一次"兜底原样保留。
 */
@Component
@ConfigurationProperties(prefix = "sync.ftp.session-pool")
public class SyncFtpSessionPoolProperties {

    /** 会话池开关：false 完全回退现状（每次 open 新建连接、close 断开）。缺省 true */
    private boolean enabled = true;

    /** 每端点（桶）空闲连接容量上限：归还超限直接真关。须 ≥ 该端点峰值并发
     *  （下载并发+扫描并发，xxx5 四通道现状 ≈6、并发旋钮 +50% 后 ≈8）。缺省 8 */
    private int maxPerEndpoint = 8;

    /** 借出前闲置超过此时长的连接先 NOOP 验活（防服务端空闲回收后的半开连接
     *  在首个业务命令上失败）：验活失败丢弃换下一条/新建。连续快节奏借出
     *  （检查批衔接间隔短）零探活开销。缺省 30 秒；<=0 视为 1 */
    private int idleProbeSeconds = 30;

    /** 空闲连接最长保留：借出路径顺带清理超期条目（懒回收，无后台线程）。缺省 300 秒 */
    private int maxIdleSeconds = 300;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMaxPerEndpoint() {
        return maxPerEndpoint <= 0 ? 8 : maxPerEndpoint;
    }

    public void setMaxPerEndpoint(int maxPerEndpoint) {
        this.maxPerEndpoint = maxPerEndpoint;
    }

    public int getIdleProbeSeconds() {
        return idleProbeSeconds <= 0 ? 1 : idleProbeSeconds;
    }

    public void setIdleProbeSeconds(int idleProbeSeconds) {
        this.idleProbeSeconds = idleProbeSeconds;
    }

    public int getMaxIdleSeconds() {
        return maxIdleSeconds <= 0 ? 300 : maxIdleSeconds;
    }

    public void setMaxIdleSeconds(int maxIdleSeconds) {
        this.maxIdleSeconds = maxIdleSeconds;
    }
}
