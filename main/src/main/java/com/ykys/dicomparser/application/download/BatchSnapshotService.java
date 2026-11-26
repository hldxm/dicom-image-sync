package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.support.FtpEndpointResolver;
import com.ykys.dicomparser.common.RemoteScanException;
import com.ykys.dicomparser.config.SyncDiscoveryProperties;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.policy.FtpFailurePolicy;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.port.RemoteFileRepository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 检查快照服务（代码设计 6.4，v6）：扫描根=台账 remote_study_root（相对端点根），
 * 端点=Profile discovery.ftpCode。直扫无 DWD 候选——snapshot 条目的
 * candidateSeriesInstanceUids 恒为空集、seriesPath=绝对检查根（供最终路径
 * 推导剥前缀）。任一成功扫描即向 FtpFailurePolicy 报告端点连接成功
 * （清除持续故障观察）；扫描异常原样上抛，由编排层走 FTP 故障策略
 * （保持观察 / 确认后 FTP_BLOCKED），本类不写库不投影。
 * 条目上限=检查层天花板 study-entry-ceiling（外审 R2）：扫描根恒为检查根，
 * 与发现层准入同口径——下游上限不得比上游已准入范围更小（de12ceb 放行的
 * 大检查此前在此回落 20 万块上限＝入账后永远做不完下载快照）；超天花板
 * 抛 RemoteScanLimitException 走原扫描失败口径。
 */
@Service
public class BatchSnapshotService {

    private static final Logger log = LoggerFactory.getLogger(BatchSnapshotService.class);

    private final RemoteFileRepository remoteFileRepository;
    private final FtpEndpointResolver endpointResolver;
    private final FtpFailurePolicy ftpFailurePolicy;
    private final Clock clock;
    private final SyncDiscoveryProperties discoveryProperties;
    private final SyncArtifactRepository artifactRepository;

    @Autowired
    public BatchSnapshotService(RemoteFileRepository remoteFileRepository,
                                FtpEndpointResolver endpointResolver,
                                FtpFailurePolicy ftpFailurePolicy,
                                Clock clock,
                                SyncDiscoveryProperties discoveryProperties,
                                SyncArtifactRepository artifactRepository) {
        this.remoteFileRepository = remoteFileRepository;
        this.endpointResolver = endpointResolver;
        this.ftpFailurePolicy = ftpFailurePolicy;
        this.clock = clock;
        this.discoveryProperties = discoveryProperties;
        this.artifactRepository = artifactRepository;
    }

    public BatchSnapshotService(RemoteFileRepository remoteFileRepository,
                                FtpEndpointResolver endpointResolver,
                                FtpFailurePolicy ftpFailurePolicy,
                                Clock clock,
                                SyncDiscoveryProperties discoveryProperties) {
        this(remoteFileRepository, endpointResolver, ftpFailurePolicy, clock,
                discoveryProperties, null);
    }

    /** 测试便捷形态：发现层配置取缺省（study-entry-ceiling=200 万） */
    BatchSnapshotService(RemoteFileRepository remoteFileRepository,
                         FtpEndpointResolver endpointResolver,
                         FtpFailurePolicy ftpFailurePolicy,
                         Clock clock) {
        this(remoteFileRepository, endpointResolver, ftpFailurePolicy, clock,
                new SyncDiscoveryProperties());
    }

    /**
     * Builds the initial download snapshot from the facts already written by discovery.
     * This deliberately does not replace scan(): the post-processing stability check must
     * still observe the remote FTP tree directly.
     */
    public BatchSnapshot scanForDownload(SyncJob job, HospitalProfile profile) {
        BatchSnapshot cached = scanFromLedger(job, profile);
        if (cached != null) {
            log.debug("下载首扫复用发现台账 job={} 文件数={}", job.getId(), cached.fileCount());
            return cached;
        }
        return scan(job, profile);
    }

    public BatchSnapshot scan(SyncJob job, HospitalProfile profile) {
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        if (discovery == null || isBlank(discovery.getFtpCode())) {
            throw new RemoteScanException("院未配置发现层 ftpCode，不可扫描: "
                    + profile.getHospitalCode());
        }
        String ftpCode = discovery.getFtpCode().trim();
        FtpEndpoint endpoint = endpointResolver.resolve(ftpCode);
        String remoteStudyRoot = normalizeRelative(job.getRemoteStudyRoot());
        if (remoteStudyRoot.isEmpty()) {
            throw new RemoteScanException("台账检查目录为空: job=" + job.getId());
        }
        // 台账 root 相对发现根，扫描根相对端点根：discoveryRoot 非空时拼回
        // 缺失段（StudyDirectoryPolicy 归组时剥掉的），两口径不可直拼
        String scanRoot = scanRootAbsolute(endpoint,
                StudyDirectoryPolicy.prependDiscoveryRoot(
                        discovery.getDiscoveryRoot(), remoteStudyRoot));

        Instant observedAt = clock.instant();
        // 检查层天花板（外审 R2）：调用时取值（yml 改动即生效），不得回落
        // 20 万块上限——发现层按此天花板准入的大检查，下载前后双扫/接管/
        // 停放恢复扫描必须同等放行，否则入账后永远做不完下载快照
        List<RemoteFileSnapshot> files = remoteFileRepository.scanTree(endpoint, scanRoot,
                discoveryProperties.getStudyEntryCeiling());
        SortedMap<RemoteFileKey, RemoteFileSnapshot> sorted = new TreeMap<>(
                Comparator.comparing(RemoteFileKey::toString));
        for (RemoteFileSnapshot file : files) {
            RemoteFileSnapshot existing = sorted.put(file.getKey(), file);
            if (existing != null) {
                throw new RemoteScanException("扫描结果文件键重复: " + file.getKey()
                        + "（job=" + job.getId() + "）");
            }
        }
        ftpFailurePolicy.onConnectionSuccess(ftpCode);
        log.debug("检查目录扫描完成 {} job={} 文件数={}", ftpCode, job.getId(),
                sorted.values().stream().filter(f -> !f.isDirectory()).count());
        return new BatchSnapshot(new StudyJobKey(job.getHospitalCode(),
                job.getRemoteStudyRoot(), job.getId()),
                job.getRemoteStudyRoot(),
                java.util.Collections.unmodifiableSortedMap(sorted), observedAt);
    }

    private BatchSnapshot scanFromLedger(SyncJob job, HospitalProfile profile) {
        if (artifactRepository == null || job.getId() == null) {
            return null;
        }
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        if (discovery == null || isBlank(discovery.getFtpCode())) {
            return null;
        }
        String ftpCode = discovery.getFtpCode().trim();
        FtpEndpoint endpoint = endpointResolver.resolve(ftpCode);
        String remoteStudyRoot = normalizeRelative(job.getRemoteStudyRoot());
        if (remoteStudyRoot.isEmpty()) {
            return null;
        }
        Map<Long, List<SyncArtifact>> byJob = artifactRepository.findByJobIds(
                Collections.singleton(job.getId()));
        List<SyncArtifact> artifacts = byJob == null ? null : byJob.get(job.getId());
        if (artifacts == null || artifacts.isEmpty()) {
            return null;
        }

        String endpointRelativeRoot = StudyDirectoryPolicy.prependDiscoveryRoot(
                discovery.getDiscoveryRoot(), remoteStudyRoot);
        String scanRoot = scanRootAbsolute(endpoint, endpointRelativeRoot);
        SortedMap<RemoteFileKey, RemoteFileSnapshot> sorted = new TreeMap<>(
                Comparator.comparing(RemoteFileKey::toString));
        for (SyncArtifact artifact : artifacts) {
            String relativePath = normalizeRelative(artifact.getRemotePath());
            Long size = artifact.getFileSize();
            if (relativePath.isEmpty() || size == null || size < 0L) {
                return null;
            }
            String absoluteRelativePath = endpointRelativeRoot + "/" + relativePath;
            RemoteFileKey key = new RemoteFileKey(ftpCode, absoluteRelativePath);
            Instant modifiedTime = artifact.getSourceMtime() == null
                    ? null
                    : artifact.getSourceMtime().atZone(profile.getBusinessZone()).toInstant();
            RemoteFileSnapshot snapshot = new RemoteFileSnapshot(key,
                    new TreeSet<String>(), scanRoot, size, modifiedTime, null, false);
            if (sorted.put(key, snapshot) != null) {
                return null;
            }
        }
        return new BatchSnapshot(new StudyJobKey(job.getHospitalCode(),
                job.getRemoteStudyRoot(), job.getId()), job.getRemoteStudyRoot(),
                Collections.unmodifiableSortedMap(sorted), clock.instant());
    }

    /** 端点根整体或 endpointRoot + "/" + remoteStudyRoot（与发现层同口径）；越界由 scanTree 拒绝 */
    private static String scanRootAbsolute(FtpEndpoint endpoint, String remoteStudyRoot) {
        String endpointRoot = endpoint.getRemoteRoot();
        if ("/".equals(endpointRoot)) {
            return "/" + remoteStudyRoot;
        }
        return endpointRoot + "/" + remoteStudyRoot;
    }

    private static String normalizeRelative(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace('\\', '/').replaceAll("^/+", "").replaceAll("/+$", "").trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
