package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
public class VanishedArtifactReaper {

    /** 源删除名的 error_class 留痕值：与回归复位守卫、人工处置口径共用 */
    public static final String ERROR_CLASS = "SOURCE_VANISHED";

    private final SyncArtifactRepository artifactRepository;
    private final SyncEventRepository eventRepository;
    private final LedgerStatusWriter ledgerWriter;
    private final SyncRetryProperties retry;
    private final Clock clock;

    /**
     * 同集首见计时（跨度判据，进程内）：job id → (指纹, 首见时刻)。与持久
     * 计数同生命周期：观察计数回到 1（首见/指纹轮换/复活清零后重计）即
     * 重锚，不跨观察周期继承（外审 SIX-2，2026-09-28——复活清计数后同
     * 指纹回来若继承旧锚，新周期凭假跨度提前除名）；重启即失=从本次重新
     * 累计（保守方向，跨度只会更长不会缩短）。持久计数在 sync_job，重启
     * 不丢——重启后次数可能先于跨度达标，跨度门继续拦，两判据都过才除名。
     * 驻留有界：锚点只在 reap 内新增，侧门离场（QUARANTINED 终局等不再回
     * APPENDING 的形态）无移除点，由 reap 入口的过期清扫兜底。
     */
    private final Map<Long, SpanAnchor> spanAnchors = new ConcurrentHashMap<>();

    /**
     * 锚点过期清扫时限（外审 P3，2026-09-28）：远大于任何合法观察跨度
     * （缺省跨度下限 5min），到点仍在表即按离场残留清——误清仍活跃的观察
     * 只会令首见重新锚定、跨度重新累计（确认更慢不更快），不做成配置。
     */
    private static final Duration SPAN_ANCHOR_TTL = Duration.ofHours(24);

    public VanishedArtifactReaper(SyncArtifactRepository artifactRepository,
                                  SyncEventRepository eventRepository,
                                  LedgerStatusWriter ledgerWriter,
                                  SyncRetryProperties retry,
                                  Clock clock) {
        this.artifactRepository = artifactRepository;
        this.eventRepository = eventRepository;
        this.ledgerWriter = ledgerWriter;
        this.retry = retry;
        this.clock = clock;
    }

    /**
     * 追加轮悬行收容：与源端快照比对，缺坚守满确认次数即除名。
     * 调用方限定 APPENDING 入口（悬行显形态——主链在途源删经注册完成点
     * 扫尾最终汇入 APPENDING，此处覆盖全路径）。
     */
    public void reap(SyncJob job, HospitalProfile profile, BatchSnapshot snapshot) {
        purgeStaleSpanAnchors();
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        String endpointRoot = StudyDirectoryPolicy.prependDiscoveryRoot(
                discovery == null ? null : discovery.getDiscoveryRoot(),
                job.getRemoteStudyRoot());
        List<String> dangling;
        try {
            dangling = profile.isMultiSource() ? artifactRepository.findUnpublished(job.getId())
                    : artifactRepository.findPendingDangling(job.getId(), endpointRoot);
        } catch (Exception e) {
            log.error("源删悬行查询失败（本轮不除名，下轮再试）: job={}", job.getId(), e);
            return;
        }
        if (dangling.isEmpty()) {
            clearStaleCounter(job);
            return;
        }

        String prefix = endpointRoot.endsWith("/") ? endpointRoot : endpointRoot + "/";
        Set<String> present = new HashSet<String>();
        for (RemoteFileSnapshot file : snapshot.getFiles().values()) {
            if (!file.isDirectory()) {
                present.add(file.getKey().getRemoteRelativePath());
            }
        }
        List<String> missing = new ArrayList<String>();
        for (String remotePath : dangling) {
            if (!present.contains(prefix + remotePath)) {
                missing.add(remotePath);
            }
        }
        if (missing.isEmpty()) {
            clearStaleCounter(job);
            return;
        }

        String fingerprint = missingFingerprint(missing);
        int observations = ledgerWriter.recordSourceMissingObservation(job, fingerprint);
        if (observations == 1) {
            // 新观察周期首见即重锚（外审 SIX-2，2026-09-28）：复活
            // （reviveTerminal 清持久计数与指纹）后同指纹回到追加轮时，
            // 持久计数从 1 重起，进程内锚点若继承上一周期首见时刻，
            // 新周期可凭假跨度提前凑满双门（次数够+旧跨度达标）除名——
            // 跨度门被绕过。计数 ≥2 = 同周期连续观察，锚不动。
            spanAnchors.remove(job.getId());
        }
        Instant firstSeen = trackSpanAnchor(job.getId(), fingerprint);
        Duration span = Duration.between(firstSeen, clock.instant());
        if (observations < retry.getSourceVanishConfirmations()
                || span.compareTo(retry.getSourceVanishConfirmationMinSpan()) < 0) {
            log.info("源删悬行防抖累计中: job={} 缺失={} 同集连续{}次/{} 跨度{}/{}",
                    job.getId(), missing.size(), observations,
                    retry.getSourceVanishConfirmations(), span,
                    retry.getSourceVanishConfirmationMinSpan());
            return;
        }
        try {
            artifactRepository.markFailed(job.getId(), missing, ERROR_CLASS);
        } catch (Exception e) {
            log.error("源删除名落库失败（计数残留，下轮重试）: job={} files={}",
                    job.getId(), missing.size(), e);
            return;
        }
        spanAnchors.remove(job.getId());
        eventRepository.record(job.getId(), job.getHospitalCode(),
                SyncEventTypes.ARTIFACT_SOURCE_VANISHED,
                "source vanished files=" + missing.size()
                        + " confirmations=" + observations);
        ledgerWriter.clearCounter(job, JobCounter.SOURCE_MISSING);
        log.warn("源删悬行除名: job={} files={} 连续{}轮确认（跨度{}），其余文件照常走完",
                job.getId(), missing.size(), observations, span);
    }

    /** 悬行全回归（或本无悬行）＝相反证据：清残留计数，防下次新悬行带旧计数误加速 */
    private void clearStaleCounter(SyncJob job) {
        spanAnchors.remove(job.getId());
        if (job.getSourceMissingCount() != null && job.getSourceMissingCount() > 0) {
            ledgerWriter.clearCounter(job, JobCounter.SOURCE_MISSING);
        }
    }

    /** 同集首见计时：指纹一致保首见，轮换即重置为本次（与计数重置同口径） */
    private Instant trackSpanAnchor(Long jobId, String fingerprint) {
        SpanAnchor anchor = spanAnchors.compute(jobId, (k, existing) ->
                existing != null && existing.fingerprint.equals(fingerprint)
                        ? existing
                        : new SpanAnchor(fingerprint, clock.instant()));
        return anchor.firstSeenAt;
    }

    /**
     * 过期锚点清扫（外审 P3，2026-09-28，F-09 同款进程内泄漏）：观察中途侧门
     * 离场的作业（QUARANTINED 终局/人工复活 SQL 等不再回 APPENDING 的形态）
     * 锚点原先永久残留。锚点只在 reap 内新增，随 reap 顺手清扫即有界驻留，
     * 无需独立清扫器；ConcurrentHashMap removeIf 并发安全，与并发 reap 的
     * 竞争最坏形态=活跃锚点被误清后下一轮重新锚定（保守方向）。
     */
    private void purgeStaleSpanAnchors() {
        if (spanAnchors.isEmpty()) {
            return;
        }
        Instant cutoff = clock.instant().minus(SPAN_ANCHOR_TTL);
        spanAnchors.entrySet().removeIf(entry ->
                entry.getValue().firstSeenAt.isBefore(cutoff));
    }

    /**
     * 缺失集合指纹：排序后路径逐行拼接的 SHA-256 hex——集合相同即指纹相同，
     * 成员增减/轮换即变化（2026-09-23 审 F2：计数不跨集合继承，指纹是集合
     * 身份的持久标识）。公开静态供跨包测试构造配套证据/钉格式，无内部状态。
     * MessageDigest 非线程安全，每次调用新建（一轮收容一次，成本可忽略）。
     */
    public static String missingFingerprint(List<String> missing) {
        List<String> sorted = new ArrayList<String>(missing);
        Collections.sort(sorted);
        StringBuilder joined = new StringBuilder();
        for (String path : sorted) {
            joined.append(path).append('\n');
        }
        byte[] hash = sha256().digest(joined.toString().getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16))
               .append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    /** SHA-256 属 JVM 标准必备算法（JCA 文档保证），缺失即环境不可用 */
    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺 SHA-256 实现", e);
        }
    }

    /** 跨度锚（跨度判据的进程内状态）：缺失集合指纹 + 同集首见时刻 */
    private static final class SpanAnchor {

        private final String fingerprint;

        private final Instant firstSeenAt;

        private SpanAnchor(String fingerprint, Instant firstSeenAt) {
            this.fingerprint = fingerprint;
            this.firstSeenAt = firstSeenAt;
        }
    }
}
