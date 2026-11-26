package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.port.SyncJobRepository;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 可领性镜像（领取窗饿死根治批）：jobScopedKey 解析、到期/清除两条写路径、
 * 写库异常全吞（内存门禁仍生效，旧值到期自愈）。
 */
class JobEligibilityMirrorTest {

    private static final Instant T1 = Instant.parse("2026-10-19T12:00:00Z");

    @Test
    void parsesJobIdFromScopedKey() {
        assertEquals(42L, JobEligibilityMirror.parseJobId("xxx1/42"));
        assertEquals(42L, JobEligibilityMirror.parseJobId("xxx5_ct/42"));
        assertEquals(7L, JobEligibilityMirror.parseJobId("a/b/7"));
    }

    @Test
    void skipsNonJobKeysSilently() {
        assertNull(JobEligibilityMirror.parseJobId(null));
        assertNull(JobEligibilityMirror.parseJobId("global-key"));
        assertNull(JobEligibilityMirror.parseJobId("xxx1/"));
        assertNull(JobEligibilityMirror.parseJobId("xxx1/not-a-number"));
    }

    @Test
    void deferWritesEligibleAtAndNullClears() {
        SyncJobRepository repository = Mockito.mock(SyncJobRepository.class);
        JobEligibilityMirror mirror = new JobEligibilityMirror(repository);

        mirror.defer("xxx1/42", T1);
        verify(repository).markNextEligible(42L, T1);

        mirror.defer("xxx1/42", null);
        verify(repository).clearNextEligibility(42L);
    }

    @Test
    void nonJobKeySkipsRepositoryEntirely() {
        SyncJobRepository repository = Mockito.mock(SyncJobRepository.class);
        JobEligibilityMirror mirror = new JobEligibilityMirror(repository);

        mirror.defer("not-a-job-key", T1);
        verify(repository, never()).markNextEligible(anyLong(), any());
        verify(repository, never()).clearNextEligibility(anyLong());
    }

    @Test
    void repositoryFailureIsSwallowedNotPropagated() {
        SyncJobRepository repository = Mockito.mock(SyncJobRepository.class);
        doThrow(new RuntimeException("db down"))
                .when(repository).markNextEligible(anyLong(), any());
        JobEligibilityMirror mirror = new JobEligibilityMirror(repository);

        // 镜像失败不阻断业务主流程：异常全吞（节流 WARN），退避主账本仍在进程内
        mirror.defer("xxx1/42", T1);
        Mockito.verify(repository).markNextEligible(42L, T1);
    }
}
