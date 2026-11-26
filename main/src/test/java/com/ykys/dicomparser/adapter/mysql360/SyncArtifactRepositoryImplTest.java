package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.domain.model.StudyFileFact;
import com.ykys.dicomparser.mapper.SyncArtifactMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class SyncArtifactRepositoryImplTest {

    private SyncArtifactMapper mapper;
    private SyncArtifactRepositoryImpl repository;

    @BeforeEach
    void setUp() {
        mapper = Mockito.mock(SyncArtifactMapper.class);
        repository = new SyncArtifactRepositoryImpl(mapper,
                Clock.fixed(Instant.parse("2026-10-16T00:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void backfillDeadlockOnceThenSucceeds() {
        Mockito.doThrow(new DeadlockLoserDataAccessException("Deadlock found when trying to get lock", null))
                .doReturn(0)
                .when(mapper).backfillParkedPaths(anyList());

        repository.backfillParkedPaths(9L, parkedMap("/a/1.dcm"));

        verify(mapper, times(2)).backfillParkedPaths(anyList());
    }

    @Test
    void backfillDeadlockExhaustedRethrows() {
        Mockito.doThrow(new DeadlockLoserDataAccessException("Deadlock found", null))
                .when(mapper).backfillParkedPaths(anyList());

        assertThrows(DeadlockLoserDataAccessException.class,
                () -> repository.backfillParkedPaths(9L, parkedMap("/a/1.dcm")));

        verify(mapper, times(SyncArtifactRepositoryImpl.DEADLOCK_RETRY_MAX_ATTEMPTS))
                .backfillParkedPaths(anyList());
    }

    @Test
    void upsertDeadlockOnceThenSucceeds() {
        Mockito.doThrow(new DeadlockLoserDataAccessException("Deadlock found", null))
                .doReturn(0)
                .when(mapper).upsertPendingFacts(anyList());

        List<StudyFileFact> facts = new ArrayList<StudyFileFact>(Arrays.asList(
                new StudyFileFact("a/1.dcm", Instant.parse("2026-10-16T01:02:03Z"), 100L)));
        repository.upsertPendingFacts(9L, facts);

        verify(mapper, times(2)).upsertPendingFacts(anyList());
    }

    @Test
    void nonDeadlockExceptionNotRetried() {
        Mockito.doThrow(new DuplicateKeyException("uk clash"))
                .when(mapper).backfillParkedPaths(anyList());

        assertThrows(DuplicateKeyException.class,
                () -> repository.backfillParkedPaths(9L, parkedMap("/a/1.dcm")));

        verify(mapper, times(1)).backfillParkedPaths(anyList());
    }

    @Test
    void interruptedDuringBackoffYieldsAndPreservesFlag() {
        Mockito.doThrow(new DeadlockLoserDataAccessException("Deadlock found", null))
                .when(mapper).backfillParkedPaths(anyList());
        Thread.currentThread().interrupt();
        try {
            assertThrows(DeadlockLoserDataAccessException.class,
                    () -> repository.backfillParkedPaths(9L, parkedMap("/a/1.dcm")));
            assertTrue(Thread.interrupted(), "退避中断须复位中断位保持（优雅停语义）");
        } finally {
            Thread.interrupted(); // 断言失败路径也清残留中断位，防污染同线程后续用例
        }
        verify(mapper, times(1)).backfillParkedPaths(anyList());
    }

    private static Map<String, String> parkedMap(String... paths) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        for (String path : paths) {
            map.put(path, "/mirror" + path);
        }
        return map;
    }

    // ===== 停放路径认领（v6h：final_path SHA-256 主键点查替掉工件表无索引等值查询）=====

    @Test
    void existsFinalPathClaimProbesClaimTableBySha256PathKey() {
        Mockito.when(mapper.existsParkedClaimByKey(Mockito.anyString())).thenReturn(true);

        assertTrue(repository.existsFinalPathClaim("/mirror/a/1.dcm"));

        // 点查键＝final_path UTF-8 字节的 SHA-256 小写 hex（与迁移 SQL 的
        // MySQL sha2(final_path,256) 同算法同编码——存量回填行与 Java 写入
        // 必须逐字一致，否则点查永远落空＝防删保护静默失效）
        verify(mapper).existsParkedClaimByKey(IntegrityDigest.sha256(
                "/mirror/a/1.dcm".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Test
    void existsFinalPathClaimNullsSafe() {
        org.junit.jupiter.api.Assertions.assertFalse(repository.existsFinalPathClaim(null));
        org.junit.jupiter.api.Assertions.assertFalse(repository.existsFinalPathClaim(""));
        verify(mapper, Mockito.never()).existsParkedClaimByKey(Mockito.anyString());
    }

    @Test
    void upsertParkedClaimsComputesPathKeyAndRetriesDeadlock() {
        Mockito.doThrow(new DeadlockLoserDataAccessException("Deadlock found", null))
                .doReturn(1)
                .when(mapper).upsertParkedClaims(anyList());

        repository.upsertParkedClaims(java.util.Collections.singletonList(
                new com.ykys.dicomparser.domain.model.ParkedPathClaim(
                        9L, "a/1.dcm", "/mirror/a/1.dcm", null, 100L, "sha")));

        org.mockito.ArgumentCaptor<java.util.List<com.ykys.dicomparser.domain.model.ParkedPathClaim>> captor =
                org.mockito.ArgumentCaptor.forClass((Class) java.util.List.class);
        verify(mapper, times(2)).upsertParkedClaims(captor.capture());
        org.junit.jupiter.api.Assertions.assertEquals(
                IntegrityDigest.sha256("/mirror/a/1.dcm".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                captor.getValue().get(0).getPathKey());
    }
}
