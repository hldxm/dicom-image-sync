package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.application.support.SourceObservationRegistry;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import lombok.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * 下载前源端静默硬门禁（代码设计 6.2）：
 * 可信 mtime——快照中所有文件的最新 mtime 均不晚于 now - source-quiescence-window 才放行；
 * mtime 不可信——SourceObservationRegistry 跨调度相同快照摘要且观察间隔达到窗口才放行；
 * 摘要变化替换观察起点，重启归零；查询异常不计数（上游扫描失败时根本不会调用本策略）。
 * 未放行时保持原状态、只扫描不下载；窗口跨调度实现，禁止占用工作线程 sleep。
 *
 * <p>到期提示（2026-09-28 下载调度改造）：持有决策携带 eligibleAt=按当前证据
 * 最早可满足窗口的时刻（摘要判据=首见+窗口；mtime 判据=最新写入+窗口），
 * 调用方据此登记派发到期，未到期不再占用领取窗。eligibleAt 只是调度提示：
 * 到期后重新领取仍走本门禁重新观察，窗口/判稳判据零变化。
 */
@Component
public class SourceQuiescencePolicy {

    /**
     * 到期提示时钟上限宽限：FTP 服务器时钟偏差把 mtime 顶到未来时，
     * naturalEligible（最新写入+窗口）可能远超 now+窗口——上限封顶防
     * 登记随时钟旅行；到期后按本门禁重评，封顶不产生任何放行
     */
    private static final long ELIGIBLE_AT_GRACE_SECONDS = 30;

    private final SourceObservationRegistry registry;

    public SourceQuiescencePolicy(SourceObservationRegistry registry) {
        this.registry = registry;
    }

    /**
     * @param trustedModifiedTime 医院 source-fingerprint.trusted-modified-time
     */
    public QuiescenceDecision evaluate(String jobKey, BatchSnapshot snapshot,
                                       HospitalProfile profile, boolean trustedModifiedTime, Instant now) {
        return evaluate(jobKey, snapshot, profile, trustedModifiedTime, now, null);
    }

    /**
     * Uses discovery's stable_since as an existing observation when available. Discovery only
     * anchors it after a complete scan found no new or changed file, so an expired anchor is
     * valid quiet-window evidence. Missing or recent anchors use the original observation path.
     */
    public QuiescenceDecision evaluate(String jobKey, BatchSnapshot snapshot,
                                       HospitalProfile profile, boolean trustedModifiedTime,
                                       Instant now, java.time.LocalDateTime stableSince) {
        if (snapshot == null) {
            return Quiescence.hold("快照缺失");
        }
        Duration window = profile.getSourceQuiescenceWindow();
        if (stableSince != null) {
            Instant anchoredAt = stableSince.atZone(profile.getBusinessZone()).toInstant();
            if (!anchoredAt.isAfter(now.minus(window))) {
                return Quiescence.released("复用发现层静默窗口：台账已稳定");
            }
        }
        if (trustedModifiedTime) {
            Optional<Instant> latest = snapshot.latestModifiedTime();
            if (!latest.isPresent() && snapshot.fileCount() > 0) {
                // 声称可信却拿不到任何 mtime：无法证明静默，转摘要判据
                return evaluateByDigest(jobKey, snapshot, window, now);
            }
            if (!latest.isPresent()) {
                // 空快照（无普通文件）：静默条件空真成立，放行交给空源策略处理
                return Quiescence.released("空快照，静默条件空真成立");
            }
            Instant quietSince = now.minus(window);
            if (!latest.get().isAfter(quietSince)) {
                return Quiescence.released("可信 mtime 静默满窗口");
            }
            return Quiescence.holdUntil("可信 mtime 未满窗口，最新写入 " + latest.get(),
                    capEligibleAt(latest.get().plus(window), now, window));
        }
        return evaluateByDigest(jobKey, snapshot, window, now);
    }

    private QuiescenceDecision evaluateByDigest(String jobKey, BatchSnapshot snapshot,
                                                Duration window, Instant now) {
        String digest = snapshot.digest(false);
        SourceObservationRegistry.Observation observation =
                registry.recordObservation(jobKey, digest, now);
        Duration observedFor = Duration.between(observation.getFirstObservedAt(), now);
        if (observedFor.compareTo(window) >= 0) {
            return Quiescence.released("跨调度相同快照满窗口，摘要 " + digest);
        }
        return Quiescence.holdUntil("跨调度快照观察中，已观察 " + observedFor
                        + "，需要 " + window,
                capEligibleAt(observation.getFirstObservedAt().plus(window), now, window));
    }

    /** 到期提示封顶：摘要判据天然 ≤ now+窗口（首见不晚于 now），mtime 判据
     * 遇未来时钟可越界——统一封到 now+窗口+宽限 */
    private static Instant capEligibleAt(Instant natural, Instant now, Duration window) {
        Instant ceiling = now.plus(window).plusSeconds(ELIGIBLE_AT_GRACE_SECONDS);
        return natural.isAfter(ceiling) ? ceiling : natural;
    }

    /** 查询异常不计数（对称保留，语义见类注释） */
    public void onScanFailure() {
        // 扫描失败不产生观察：保持原状态，不计入静默，也不重置已有观察
    }

    public void onTerminal(String jobKey) {
        registry.clear(jobKey);
    }

    @Value
    public static class QuiescenceDecision {

        boolean released;

        String reason;

        /** 到期提示（null=无明确到期时刻，如快照缺失等异常持有）：调度过滤用，非放行证明 */
        Instant eligibleAt;
    }

    private static final class Quiescence {

        private Quiescence() {
        }

        static QuiescenceDecision released(String reason) {
            return new QuiescenceDecision(true, reason, null);
        }

        static QuiescenceDecision hold(String reason) {
            return new QuiescenceDecision(false, reason, null);
        }

        static QuiescenceDecision holdUntil(String reason, Instant eligibleAt) {
            return new QuiescenceDecision(false, reason, eligibleAt);
        }
    }
}
