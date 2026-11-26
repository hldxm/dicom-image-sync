package com.ykys.dicomparser.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 新链路有界线程池（代码设计 10.2）：下载/注册/验证分离，
 * 医院 FTP 并发能力优先于 CPU 核数；队列有界，拒绝时抛异常由调度方告警，
 * 禁止用丢弃策略假装成功。下载/注册池大小走 sync.executor.*（xxx5 切换
 * 提速批，缺省=原硬编码值）；验证池保持结构示例值。
 * 不改动既有三个线程池 Bean（threadPoolTaskExecutor/poolTaskExecutor/pdfTaskExecutor）。
 */
@Configuration
public class ExecutorConfiguration {

    @Bean
    @Qualifier("syncDownloadExecutor")
    public ThreadPoolTaskExecutor syncDownloadExecutor(SyncExecutorProperties executorProperties) {
        int size = executorProperties.getDownloadPoolSize();
        // core=max：队列未满不扩 max，扩容必须同值否则旋钮无效（xxx5 首日实证 4 恒占满）
        return boundedExecutor("sync-download-", size, size, 50);
    }

    @Bean
    @Qualifier("syncRegistrationExecutor")
    public ThreadPoolTaskExecutor syncRegistrationExecutor(SyncExecutorProperties executorProperties) {
        int size = executorProperties.getRegistrationPoolSize();
        return boundedExecutor("sync-register-", size, size, 20);
    }

    @Bean
    @Qualifier("syncVerificationExecutor")
    public ThreadPoolTaskExecutor syncVerificationExecutor() {
        return boundedExecutor("sync-verify-", 1, 2, 100);
    }

    /** 发现层扫描池（PR-V2）：每院一轮一个任务，缺省小池；拒绝即失败告警不静默丢弃。
     *  池大小 = sync.discovery.scan-pool-size（缺省 2，多院排队饿死存量的容量旋钮）：
     *  core=max，任务数不超院数即一院一线程，超出排队、再超出拒绝告警 */
    @Bean
    @Qualifier("syncScanExecutor")
    public ThreadPoolTaskExecutor syncScanExecutor(SyncDiscoveryProperties discoveryProperties) {
        int poolSize = discoveryProperties.getScanPoolSize();
        return boundedExecutor("sync-scan-", poolSize, poolSize, 20);
    }

    private static ThreadPoolTaskExecutor boundedExecutor(String prefix,
                                                          int core, int max, int queue) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(queue);
        executor.setThreadNamePrefix(prefix);
        // 有界池拒绝即失败：调度方记录告警并本轮少取，不静默丢弃
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        executor.initialize();
        return executor;
    }
}
