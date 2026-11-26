package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.application.verification.AvailabilityVerificationService;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncDrainProperties;
import com.ykys.dicomparser.config.SyncVerificationProperties;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.VerificationLevel;
import com.ykys.dicomparser.domain.model.VerificationResult;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证复核调度（代码设计 12 章，PR-V5）：门禁=enabled+schedulerEnabled+
 * 注册角色 enabled+非排空；逐院抽样走 selectRegisteredForRecheck（回看窗口
 * 与样本上限受控），逐检查 verifyRegistered（traceId=recheck-{jobId}）；
 * 单检查异常不中断本轮；零行为默认（双开关缺省 false）。
 */
class VerificationSchedulerTest {

    @TempDir
    Path tempDir;

    private SyncVerificationProperties properties;
    private RoleOwnershipProperties roleOwnership;
    private HospitalProfileProperties profileProperties;
    private SyncJobRepository jobRepository;
    private AvailabilityVerificationService verificationService;

    @BeforeEach
    void setUp() {
        properties = new SyncVerificationProperties();
        properties.setEnabled(true);
        properties.setSchedulerEnabled(true);
        roleOwnership = new RoleOwnershipProperties();
        roleOwnership.getRegistration().setEnabled(true);
        roleOwnership.getRegistration().getHospitals().add("xxx2");
        profileProperties = new HospitalProfileProperties();
        jobRepository = Mockito.mock(SyncJobRepository.class);
        verificationService = Mockito.mock(AvailabilityVerificationService.class);
    }

    @Test
    void bothSwitchesOffByDefaultSkipsEverything() {
        properties = new SyncVerificationProperties(); // 双 false 缺省

        new VerificationScheduler(properties, roleOwnership, profileProperties,
                jobRepository, verificationService, new DrainController(new SyncDrainProperties()))
                .scheduleVerificationRound();

        verifyNoInteractions(jobRepository);
        verifyNoInteractions(verificationService);
    }

    @Test
    void registrationRoleOffSkipsEvenWhenSwitchesOn() {
        roleOwnership.getRegistration().setEnabled(false);

        new VerificationScheduler(properties, roleOwnership, profileProperties,
                jobRepository, verificationService, new DrainController(new SyncDrainProperties()))
                .scheduleVerificationRound();

        verifyNoInteractions(jobRepository);
    }

    @Test
    void drainMarkerSkipsRound() throws Exception {
        Path marker = Files.createFile(tempDir.resolve("drain.marker"));
        SyncDrainProperties drainProperties = new SyncDrainProperties();
        drainProperties.setMarkerFile(marker.toString());

        new VerificationScheduler(properties, roleOwnership, profileProperties,
                jobRepository, verificationService, new DrainController(drainProperties))
                .scheduleVerificationRound();

        verifyNoInteractions(jobRepository);
    }

    @Test
    void roundRechecksRecentRegisteredSamplesWithControlledScope() {
        SyncJob job = registeredJob(100L);
        when(jobRepository.selectRegisteredForRecheck(eq("xxx2"),
                eq(Duration.ofHours(24)), eq(20))).thenReturn(Collections.singletonList(job));
        when(verificationService.verifyRegistered(eq(job), any(), eq("recheck-100")))
                .thenReturn(passed());

        new VerificationScheduler(properties, roleOwnership, profileProperties,
                jobRepository, verificationService, new DrainController(new SyncDrainProperties()))
                .scheduleVerificationRound();

        verify(jobRepository).selectRegisteredForRecheck(eq("xxx2"),
                eq(Duration.ofHours(24)), eq(20));
        verify(verificationService).verifyRegistered(eq(job), any(), eq("recheck-100"));
    }

    @Test
    void hospitalOutsideRegistrationCoverageIsNotRechecked() {
        roleOwnership.getRegistration().getHospitals().clear();
        roleOwnership.getRegistration().getHospitals().add("xxx3"); // 不含 xxx2

        new VerificationScheduler(properties, roleOwnership, profileProperties,
                jobRepository, verificationService, new DrainController(new SyncDrainProperties()))
                .scheduleVerificationRound();

        verify(jobRepository, never()).selectRegisteredForRecheck(eq("xxx2"), any(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void zeroWindowAndLimitAreClampedToOnes() {
        properties.setRecheckWindowHours(0);
        properties.setSampleLimit(0);

        new VerificationScheduler(properties, roleOwnership, profileProperties,
                jobRepository, verificationService, new DrainController(new SyncDrainProperties()))
                .scheduleVerificationRound();

        verify(jobRepository).selectRegisteredForRecheck(eq("xxx2"),
                eq(Duration.ofHours(1)), eq(1));
    }

    @Test
    void singleJobFailureDoesNotBreakTheRound() {
        SyncJob bad = registeredJob(100L);
        SyncJob good = registeredJob(101L);
        when(jobRepository.selectRegisteredForRecheck(any(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(Arrays.asList(bad, good));
        when(verificationService.verifyRegistered(eq(bad), any(), any()))
                .thenThrow(new RuntimeException("三件套之外的意外"));
        when(verificationService.verifyRegistered(eq(good), any(), eq("recheck-101")))
                .thenReturn(passed());

        new VerificationScheduler(properties, roleOwnership, profileProperties,
                jobRepository, verificationService, new DrainController(new SyncDrainProperties()))
                .scheduleVerificationRound();

        verify(verificationService).verifyRegistered(eq(good), any(), eq("recheck-101"));
    }

    // ==================== 夹具 ====================

    private static SyncJob registeredJob(long id) {
        SyncJob job = new SyncJob();
        job.setId(id);
        job.setHospitalCode("xxx2");
        job.setState("REGISTERED");
        return job;
    }

    private static VerificationResult passed() {
        return VerificationResult.pass(VerificationLevel.FILE, VerificationLevel.FILE,
                "report001", Collections.<String>emptyList(), 1, 1);
    }
}
