package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.application.support.ObservationRegistry;
import com.ykys.dicomparser.application.support.RetryConditionObservationRegistry;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.testsupport.MutableClock;
import com.ykys.dicomparser.testsupport.TestProfiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 16.1：短暂超时/重置保持 0；认证/权限类和持续防火墙/路由/端点故障
 * 分别达到确认条件才写 -21；文件级/本地错误不计数。
 */
class FtpFailurePolicyTest {

    private static final String ENDPOINT = "xxx2:XXX3FTP";

    private MutableClock clock;
    private RetryConditionObservationRegistry registry;
    private SyncRetryProperties retry;
    private FtpFailurePolicy policy;
    private HospitalProfile profile;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-08-25T10:00:00Z"));
        registry = new RetryConditionObservationRegistry(new ObservationRegistry());
        retry = new SyncRetryProperties();
        retry.setFtpOutageConfirmations(3);
        retry.setFtpOutageConfirmationMinSpan(Duration.ofHours(1));
        policy = new FtpFailurePolicy(clock, registry, retry);
        profile = HospitalProfile.builder()
                .hospitalCode("xxx2").domainId("d")
                .ftpOutageWindow(Duration.ofHours(1))
                .build();
    }

    @Test
    void transientFailuresKeepZeroAndDoNotCount() {
        FtpFailurePolicy.Decision d = policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.TRANSIENT, 1, profile);
        assertFalse(d.isConfirmedOutage(), "连接超时/重置保持 0");
        assertFalse(registry.currentFtpOutage(ENDPOINT).isPresent(), "瞬时故障不计数");
    }

    @Test
    void fileLevelLocalErrorsDoNotCount() {
        FtpFailurePolicy.Decision d = policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.FILE_LEVEL_LOCAL, 1, profile);
        assertFalse(d.isConfirmedOutage(), "单文件中断/本地错误保持 0");
        assertFalse(registry.currentFtpOutage(ENDPOINT).isPresent(), "不计入 FTP 持续故障确认");
    }

    @Test
    void authFailureConfirmedOnlyAfterAllThresholds() {
        clock.advance(Duration.ofMinutes(30));
        assertFalse(policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.AUTH_PERMISSION, 1, profile)
                .isConfirmedOutage(), "窗口/次数/跨度未全满足");
        clock.advance(Duration.ofMinutes(30));
        FtpFailurePolicy.Decision d = policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.AUTH_PERMISSION, 2, profile);
        assertEquals(2, d.getConsecutiveCount());
        assertFalse(d.isConfirmedOutage(), "次数 2<3 未确认");
        clock.advance(Duration.ofHours(2));
        d = policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.AUTH_PERMISSION, 3, profile);
        assertEquals(3, d.getConsecutiveCount());
        assertTrue(d.isConfirmedOutage(), "认证类达到确认条件才允许 -21");
    }

    @Test
    void outageSuspectConfirmedAfterPersistentWindow() {
        clock.advance(Duration.ofMinutes(90));
        policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.OUTAGE_SUSPECT, 1, profile);
        clock.advance(Duration.ofMinutes(90));
        policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.OUTAGE_SUSPECT, 2, profile);
        clock.advance(Duration.ofMinutes(90));
        FtpFailurePolicy.Decision d = policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.OUTAGE_SUSPECT, 3, profile);
        assertEquals(3, d.getConsecutiveCount());
        assertTrue(d.getObservedSpan().compareTo(Duration.ofHours(3)) >= 0);
        assertTrue(d.isConfirmedOutage(), "持续端点故障达到窗口+次数+跨度才 -21");
    }

    @Test
    void successfulConnectionClearsOutageObservation() {
        policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.OUTAGE_SUSPECT, 1, profile);
        policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.OUTAGE_SUSPECT, 2, profile);
        policy.onConnectionSuccess(ENDPOINT);
        assertFalse(registry.currentFtpOutage(ENDPOINT).isPresent(), "任一成功连接清除观察");
        clock.advance(Duration.ofMinutes(10));
        assertEquals(1, policy.onFailure(ENDPOINT, FtpFailurePolicy.Kind.OUTAGE_SUSPECT, 1, profile)
                .getConsecutiveCount(), "清除后从 1 重新累计");
    }

    @Test
    void classifierMapsCommonFailures() {
        assertEquals(FtpFailurePolicy.Kind.OUTAGE_SUSPECT,
                policy.classify(new UnknownHostException("ftp gone")));
        assertEquals(FtpFailurePolicy.Kind.TRANSIENT,
                policy.classify(new SocketTimeoutException("Read timed out")));
        assertEquals(FtpFailurePolicy.Kind.TRANSIENT,
                policy.classify(new IOException("Connection reset by peer")));
        assertEquals(FtpFailurePolicy.Kind.AUTH_PERMISSION,
                policy.classify(new IOException("530 Login incorrect")));
        assertEquals(FtpFailurePolicy.Kind.FILE_LEVEL_LOCAL,
                policy.classify(new RuntimeException("本地磁盘写入失败")));
    }
}
