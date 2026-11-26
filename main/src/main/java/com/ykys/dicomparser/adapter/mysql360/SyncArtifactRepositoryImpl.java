package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.domain.model.ParkedPathClaim;
import com.ykys.dicomparser.domain.model.StudyFileFact;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.mapper.SyncArtifactMapper;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 文件台账 360 数据源实现（PR-V2）。
 * Instant → LocalDateTime 用业务时区（syncClock 的 zone）一次性转换，
 * 与水位 mtime 口径一致，避免 JDBC 会话时区歧义。
 */
@Component
public class SyncArtifactRepositoryImpl implements SyncArtifactRepository {

    private static final Logger log = LoggerFactory.getLogger(SyncArtifactRepositoryImpl.class);

    static final int DEADLOCK_RETRY_MAX_ATTEMPTS = 3;
    static final long DEADLOCK_RETRY_BACKOFF_MS = 200L;

    private final SyncArtifactMapper mapper;
    private final Clock clock;

    public SyncArtifactRepositoryImpl(SyncArtifactMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    @Override
    public void upsertPendingFacts(Long jobId, List<StudyFileFact> facts) {
        if (facts == null || facts.isEmpty()) {
            return;
        }
        List<SyncArtifact> rows = new ArrayList<SyncArtifact>(facts.size());
        for (StudyFileFact fact : facts) {
            SyncArtifact row = new SyncArtifact();
            row.setJobId(jobId);
            row.setRemotePath(fact.getRelativePath());
            row.setSourceMtime(LocalDateTime.ofInstant(fact.getModifiedTime(), clock.getZone()));
            row.setFileSize(fact.getSize());
            rows.add(row);
        }
        withDeadlockRetry("upsertPendingFacts", new Runnable() {
            @Override
            public void run() {
                mapper.upsertPendingFacts(rows);
            }
        });
    }

    @Override
    public Map<Long, List<SyncArtifact>> findByJobIds(Collection<Long> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<Long> ids = new ArrayList<Long>(jobIds);
        Map<Long, List<SyncArtifact>> grouped = new HashMap<Long, List<SyncArtifact>>();
        for (SyncArtifact artifact : mapper.selectByJobIds(ids)) {
            List<SyncArtifact> bucket = grouped.get(artifact.getJobId());
            if (bucket == null) {
                bucket = new ArrayList<SyncArtifact>();
                grouped.put(artifact.getJobId(), bucket);
            }
            bucket.add(artifact);
        }
        return grouped;
    }

    @Override
    public List<String> findUnpublished(Long jobId) {
        return mapper.findUnpublished(jobId);
    }

    @Override
    public int countPending(Long jobId, String remoteStudyRoot) {
        return mapper.countPending(jobId, remoteStudyRoot);
    }

    @Override
    public void markFailed(Long jobId, List<String> remotePaths, String errorClass) {
        if (remotePaths == null || remotePaths.isEmpty()) {
            return;
        }
        mapper.markFailed(jobId, remotePaths, errorClass);
    }

    @Override
    public List<String> findPendingDangling(Long jobId, String remoteStudyRoot) {
        List<String> dangling = mapper.findPendingDangling(jobId, remoteStudyRoot);
        return dangling == null ? Collections.<String>emptyList() : dangling;
    }

    @Override
    public void resetSourceVanished(Long jobId, List<String> remotePaths) {
        if (remotePaths == null || remotePaths.isEmpty()) {
            return;
        }
        mapper.resetSourceVanished(jobId, remotePaths);
    }

    @Override
    public void backfillParkedPaths(Long jobId, Map<String, String> finalPathByRemotePath) {
        if (finalPathByRemotePath == null || finalPathByRemotePath.isEmpty()) {
            return;
        }
        List<SyncArtifact> rows = new ArrayList<SyncArtifact>(finalPathByRemotePath.size());
        for (Map.Entry<String, String> entry : finalPathByRemotePath.entrySet()) {
            SyncArtifact row = new SyncArtifact();
            row.setJobId(jobId);
            row.setRemotePath(entry.getKey());
            row.setFinalPath(entry.getValue());
            rows.add(row);
        }
        withDeadlockRetry("backfillParkedPaths", new Runnable() {
            @Override
            public void run() {
                mapper.backfillParkedPaths(rows);
            }
        });
    }

    @Override
    public boolean existsFinalPathClaim(String finalPath) {
        if (finalPath == null || finalPath.isEmpty()) {
            return false;
        }
        return mapper.existsParkedClaimByKey(pathKeyOf(finalPath));
    }

    @Override
    public void clearParkedMarker(Long jobId, List<String> remotePaths) {
        if (remotePaths == null || remotePaths.isEmpty()) {
            return;
        }
        mapper.clearParkedMarker(jobId, remotePaths);
    }

    @Override
    public void upsertParkedClaims(final List<ParkedPathClaim> claims) {
        if (claims == null || claims.isEmpty()) {
            return;
        }
        for (ParkedPathClaim claim : claims) {
            claim.setPathKey(pathKeyOf(claim.getFinalPath()));
        }
        withDeadlockRetry("upsertParkedClaims", new Runnable() {
            @Override
            public void run() {
                mapper.upsertParkedClaims(claims);
            }
        });
    }

    @Override
    public Map<String, ParkedPathClaim> findParkedClaimsByJob(Long jobId) {
        List<ParkedPathClaim> claims = mapper.selectParkedClaimsByJob(jobId);
        if (claims == null || claims.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, ParkedPathClaim> byFinalPath = new HashMap<String, ParkedPathClaim>();
        for (ParkedPathClaim claim : claims) {
            byFinalPath.put(claim.getFinalPath(), claim);
        }
        return byFinalPath;
    }

    @Override
    public void recordParkedClaimEvidence(Long jobId, String remotePath, String finalPath,
                                          long productSize) {
        if (finalPath == null || finalPath.isEmpty()) {
            return;
        }
        mapper.upsertParkedClaimEvidence(pathKeyOf(finalPath), jobId, remotePath,
                finalPath, productSize);
    }

    @Override
    public void clearParkedClaims(Long jobId, List<String> finalPaths) {
        if (finalPaths == null || finalPaths.isEmpty()) {
            return;
        }
        List<String> pathKeys = new ArrayList<String>(finalPaths.size());
        for (String finalPath : finalPaths) {
            pathKeys.add(pathKeyOf(finalPath));
        }
        mapper.releaseParkedClaims(jobId, pathKeys);
    }

    /** final_path 点查键＝SHA-256 hex（小写，与 MySQL sha2(final_path,256)、
     * 存量回填 INSERT SELECT 同一算法与编码，点查主键逐字一致） */
    private static String pathKeyOf(String finalPath) {
        return IntegrityDigest.sha256(finalPath.getBytes(StandardCharsets.UTF_8));
    }

    private void withDeadlockRetry(String op, Runnable write) {
        for (int attempt = 1; ; attempt++) {
            try {
                write.run();
                return;
            } catch (DeadlockLoserDataAccessException e) {
                if (attempt >= DEADLOCK_RETRY_MAX_ATTEMPTS) {
                    throw e;
                }
                long backoffMs = DEADLOCK_RETRY_BACKOFF_MS << (attempt - 1);
                log.warn("sync_artifact 批量写死锁，幂等重试: op={} 第{}次失败 {}ms 后重试",
                        op, attempt, backoffMs, e);
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }
}
