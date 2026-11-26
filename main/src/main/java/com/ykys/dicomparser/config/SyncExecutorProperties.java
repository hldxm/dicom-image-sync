package com.ykys.dicomparser.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 新链路执行器容量配置（代码设计 10.2，2026-09-20 xxx5 切换提速批）。
 * 下载/注册池大小此前硬编码在 ExecutorConfiguration——ThreadPoolTaskExecutor
 * 队列未满不扩 max，实际并发=core，扩容须 core=max 同值，故收敛为单值旋钮。
 * 缺省=原硬编码值（下载 4/注册 2），不配零行为变化；<=0 回落缺省。
 */
@Component
@ConfigurationProperties(prefix = "sync.executor")
public class SyncExecutorProperties {

    /** 下载池大小（core=max）：全局下载并发上限，实际吞吐=min(池, Σ各院
     *  max-concurrent-exams)。xxx5 切换首日实测 4 池被四通道各 1 检查恒占满、
     *  巨检查排队；提速=本旋钮与院内 max-concurrent-exams 同步放大。缺省 4 */
    private int downloadPoolSize = 4;

    /** 注册池大小（core=max）：注册链并发（Oracle 三表写入+心跳）。缺省 2 */
    private int registrationPoolSize = 2;

    /**
     * 注册段每院（canonical 医院）并发（2026-09-23 注册提速批 L1）：缺省 1 =
     * 原硬编码零行为（7.1 并发单位=医院，批次内串行避免同院业务键冲突）。
     * 放大前提=Oracle 兜底在位：GENERALSTUDY 唯一索引+GENERALIMAGE (SOP,STATUS)
     * 唯一索引拦并发双插（撞约束一方回滚退避），GENERALSERIES 无唯一索引是
     * 已知软肋——固定 UID 设备类（同 UID 跨检查复现）并发交插双插会留双行，
     * 此类医院保持 1。xxx5 四通道经 canonicalCode 归并共享同一许可，配 4 即
     * 院组内四笔注册并行。提速须与 registration-pool-size 同步放大（许可
     * 闲置不占池）。旋钮进首建信号量（HospitalConcurrencyLimiter
     * computeIfAbsent 首建定容量），改值需重启，与池旋钮同生命周期。
     */
    private int registrationPerHospitalConcurrency = 1;

    public int getDownloadPoolSize() {
        return downloadPoolSize <= 0 ? 4 : downloadPoolSize;
    }

    public void setDownloadPoolSize(int downloadPoolSize) {
        this.downloadPoolSize = downloadPoolSize;
    }

    public int getRegistrationPoolSize() {
        return registrationPoolSize <= 0 ? 2 : registrationPoolSize;
    }

    public void setRegistrationPoolSize(int registrationPoolSize) {
        this.registrationPoolSize = registrationPoolSize;
    }

    public int getRegistrationPerHospitalConcurrency() {
        return registrationPerHospitalConcurrency <= 0 ? 1 : registrationPerHospitalConcurrency;
    }

    public void setRegistrationPerHospitalConcurrency(int registrationPerHospitalConcurrency) {
        this.registrationPerHospitalConcurrency = registrationPerHospitalConcurrency;
    }
}
