package com.ykys.dicomparser.application.support;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;

/**
 * 重试条件观察登记（语义视图，代码设计 3.2）：空目录、FTP 端点故障、源端持续变化
 * 三类观察各占独立键空间。空目录/源端变化按检查键计数；FTP 故障按端点键计数
 * （同端点所有检查共享故障事实，任一成功连接即清除）。
 */
@Component
public class RetryConditionObservationRegistry {

    private final ObservationRegistry delegate;

    public RetryConditionObservationRegistry(ObservationRegistry registry) {
        this.delegate = registry;
    }

    /** 记一次"FTP 递归查询成功且稳定返回空"（适用状态 0）；查询异常不得调用本方法 */
    public ObservationRegistry.Observation recordEmptySource(String key, Instant now) {
        return delegate.record(ObservationRegistry.Type.EMPTY_SOURCE, key, now, 0);
    }

    public Optional<ObservationRegistry.Observation> currentEmptySource(String key) {
        return delegate.current(ObservationRegistry.Type.EMPTY_SOURCE, key);
    }

    /** 任一非空快照清除空目录观察 */
    public void clearEmptySource(String key) {
        delegate.clear(ObservationRegistry.Type.EMPTY_SOURCE, key);
    }

    /** 记一次 FTP 端点故障观察（键=医院code:ftpCode；适用状态 0 阶段） */
    public ObservationRegistry.Observation recordFtpOutage(String endpointId, Instant now) {
        return delegate.record(ObservationRegistry.Type.FTP_OUTAGE, "endpoint:" + endpointId, now, 0);
    }

    public Optional<ObservationRegistry.Observation> currentFtpOutage(String endpointId) {
        return delegate.current(ObservationRegistry.Type.FTP_OUTAGE, "endpoint:" + endpointId);
    }

    /** 任一成功连接清除该端点的连续故障观察 */
    public void clearFtpOutage(String endpointId) {
        delegate.clear(ObservationRegistry.Type.FTP_OUTAGE, "endpoint:" + endpointId);
    }

    /** 记一次前后快照不一致（适用状态 0）；任一稳定观察清除 */
    public ObservationRegistry.Observation recordSourceChanged(String key, Instant now) {
        return delegate.record(ObservationRegistry.Type.SOURCE_UNSTABLE, key, now, 0);
    }

    public Optional<ObservationRegistry.Observation> currentSourceChanged(String key) {
        return delegate.current(ObservationRegistry.Type.SOURCE_UNSTABLE, key);
    }

    public void clearSourceChanged(String key) {
        delegate.clear(ObservationRegistry.Type.SOURCE_UNSTABLE, key);
    }
}
