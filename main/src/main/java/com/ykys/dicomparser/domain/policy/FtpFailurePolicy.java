package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.application.support.ObservationRegistry;
import com.ykys.dicomparser.application.support.RetryConditionObservationRegistry;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import lombok.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;

/**
 * FTP 故障策略（代码设计 6.2）：先分类，再确认。
 * 连接超时/连接重置/临时限流/服务器短暂不可达 → 保持原状态，不计数；
 * 认证/权限/配置错误、防火墙/路由/端点不可达 → 持续超过 ftp-outage-window、
 * 达到连续失败次数和最小观察跨度后才判 FTP_BLOCKED（现网负码 -21 的
 * v6 状态名；认证类沿用同一组确认阈值，给凭据轮换等瞬态留自愈窗口）；
 * 已建立连接后的单文件读取中断、返回字节不完整、本地磁盘/线程池错误不计入
 * FTP 持续故障确认。任一成功连接清除该端点的连续故障观察。
 * 本类只输出判定，不写库。
 */
@Component
public class FtpFailurePolicy {

    /** 故障分类：决定是否参与持续故障确认 */
    public enum Kind {
        /** 瞬时网络问题：保持原状态，不计数 */
        TRANSIENT,
        /** 认证/权限/配置错误：参与确认计数 */
        AUTH_PERMISSION,
        /** 防火墙/路由/端点不可达类：参与确认计数 */
        OUTAGE_SUSPECT,
        /** 文件级/本地错误：不参与 FTP 端点故障确认 */
        FILE_LEVEL_LOCAL
    }

    @Value
    public static class Decision {
        /** true=满足全部确认条件，允许判 FTP_BLOCKED */
        boolean confirmedOutage;
        int consecutiveCount;
        Duration observedSpan;
    }

    private final Clock clock;
    private final RetryConditionObservationRegistry registry;
    private final SyncRetryProperties retry;

    public FtpFailurePolicy(Clock clock,
                            RetryConditionObservationRegistry registry,
                            SyncRetryProperties retry) {
        this.clock = clock;
        this.registry = registry;
        this.retry = retry;
    }

    /**
     * 异常粗分类（PR-3 FTP 层可用带标记的异常覆盖本启发式）：
     * 以异常类型/消息判定，无法判定的网络异常按 OUTAGE_SUSPECT 参与持续确认（宁可晚写不误写）。
     */
    public Kind classify(Throwable failure) {
        if (failure == null) {
            return Kind.FILE_LEVEL_LOCAL;
        }
        String message = String.valueOf(failure.getMessage());
        if (failure instanceof UnknownHostException || failure instanceof NoRouteToHostException) {
            return Kind.OUTAGE_SUSPECT;
        }
        if (message.contains("Login incorrect") || message.contains("authentication")
                || message.contains("530") || message.contains("权限")
                || message.contains("permission denied") || message.contains("553")) {
            return Kind.AUTH_PERMISSION;
        }
        if (failure instanceof SocketTimeoutException || failure instanceof ConnectException
                || message.contains("Connection reset") || message.contains("timed out")
                || message.contains("421")) {
            return Kind.TRANSIENT;
        }
        if (failure instanceof IOException) {
            return Kind.OUTAGE_SUSPECT;
        }
        return Kind.FILE_LEVEL_LOCAL;
    }

    /** 连接阶段失败：登记（参与确认的类别）并判定 FTP_BLOCKED 确认条件 */
    public Decision onFailure(String endpointId, Kind kind, int persistentJobCount,
                                 HospitalProfile profile) {
        if (kind != Kind.AUTH_PERMISSION && kind != Kind.OUTAGE_SUSPECT) {
            // 瞬时/文件级/本地错误：不计数，仅回显现有观察
            ObservationRegistry.Observation none = registry.currentFtpOutage(endpointId)
                    .orElse(new ObservationRegistry.Observation(0, clock.instant(), clock.instant()));
            return new Decision(false, none.count(), Duration.ZERO);
        }
        ObservationRegistry.Observation obs =
                registry.recordFtpOutage(endpointId, clock.instant());

        boolean pastWindow = obs.span().compareTo(profile.getFtpOutageWindow()) >= 0;
        boolean enoughCount = persistentJobCount >= retry.getFtpOutageConfirmations();
        boolean enoughSpan = obs.span().compareTo(retry.getFtpOutageConfirmationMinSpan()) >= 0;

        return new Decision(pastWindow && enoughCount && enoughSpan, obs.count(), obs.span());
    }

    /** 任一成功连接：清除该端点连续故障观察 */
    public void onConnectionSuccess(String endpointId) {
        registry.clearFtpOutage(endpointId);
    }
}
