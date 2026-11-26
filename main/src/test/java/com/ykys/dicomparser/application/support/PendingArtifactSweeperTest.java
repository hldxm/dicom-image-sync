package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 完成点 PENDING 悬行扫尾（2026-09-20 复审 F3 起为注册完成与存量接管
 * 共享组件）：无悬行不转追加、有悬行带场景前缀转追加、CAS 让位只跳过
 * 事件、仓储故障只吞不上抛（完成事实已成立）。
 */
class PendingArtifactSweeperTest {

    private SyncArtifactRepository artifactRepository;
    private SyncJobRepository jobRepository;
    private SyncEventRepository eventRepository;
    private PendingArtifactSweeper sweeper;

    @BeforeEach
    void setUp() {
        artifactRepository = mock(SyncArtifactRepository.class);
        jobRepository = mock(SyncJobRepository.class);
        eventRepository = mock(SyncEventRepository.class);
        sweeper = new PendingArtifactSweeper(artifactRepository, jobRepository,
                eventRepository);
    }

    @Test
    void anotherFtpPathCannotHideUnverifiedPendingReplica() {
        HospitalProfile multi = profile().toBuilder()
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("FIRST").build())
                .additionalSources(java.util.Collections.singletonList(HospitalProfile.DiscoverySettings.builder()
                        .sourceId("archive").ftpCode("ARCHIVE").build())).build();
        SyncJob sourceJob = job(); sourceJob.setSourceId("archive");
        when(artifactRepository.findUnpublished(100L)).thenReturn(java.util.Collections.singletonList("new.dcm"));
        when(jobRepository.compareAndSetStateUnclaimed(anyLong(), any(), any(), anyString())).thenReturn(true);
        assertTrue(sweeper.sweepCompletedToAppending(sourceJob, multi, "注册完成"));
        verify(artifactRepository, never()).countPending(anyLong(), anyString());
    }

    @Test
    void noPendingDoesNotTransition() {
        // PENDING 行不算——计数为 0 时绝不转追加，否则完成点无限循环（PR-V6b）
        when(artifactRepository.countPending(100L, "incoming/pacs/st-a")).thenReturn(0);

        assertFalse(sweeper.sweepCompletedToAppending(job(), profile(), "注册完成"));

        verify(jobRepository, never()).compareAndSetStateUnclaimed(
                anyLong(), any(), any(), anyString());
        verify(eventRepository, never()).record(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void pendingTransitionsToAppendingWithSceneMessage() {
        when(artifactRepository.countPending(100L, "incoming/pacs/st-a")).thenReturn(3);
        when(jobRepository.compareAndSetStateUnclaimed(eq(100L),
                eq(SyncJobState.REGISTERED), eq(SyncJobState.APPENDING),
                eq("注册完成仍有 3 个未处理文件，转追加"))).thenReturn(true);

        assertTrue(sweeper.sweepCompletedToAppending(job(), profile(), "注册完成"));

        verify(jobRepository).compareAndSetStateUnclaimed(eq(100L),
                eq(SyncJobState.REGISTERED), eq(SyncJobState.APPENDING),
                eq("注册完成仍有 3 个未处理文件，转追加"));
        verify(eventRepository).record(eq(100L), eq("xxx2"),
                eq(SyncEventTypes.JOB_APPENDING), eq("sweep files=3"));
    }

    @Test
    void casLostSkipsEventButReturnsQuietly() {
        // 与发现层并发触发同款无主 CAS：对方先转走，本方 moved=false 只跳过事件
        when(artifactRepository.countPending(100L, "incoming/pacs/st-a")).thenReturn(1);
        when(jobRepository.compareAndSetStateUnclaimed(anyLong(), any(), any(), anyString()))
                .thenReturn(false);

        assertFalse(sweeper.sweepCompletedToAppending(job(), profile(), "存量接管"));

        verify(eventRepository, never()).record(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void repositoryFailureIsSwallowed() {
        // 完成事实已成立：扫尾自身故障只告警，不能回滚/上抛破坏完成语义
        when(artifactRepository.countPending(anyLong(), anyString()))
                .thenThrow(new RuntimeException("360 抖动"));

        assertFalse(sweeper.sweepCompletedToAppending(job(), profile(), "存量接管"));
    }

    private SyncJob job() {
        SyncJob job = new SyncJob();
        job.setId(100L);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot("incoming/pacs/st-a");
        job.setState("REGISTERED");
        return job;
    }

    private HospitalProfile profile() {
        return HospitalProfile.builder().hospitalCode("xxx2").domainId("dom").build();
    }
}
