package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.domain.model.ClaimLostException;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.MessageUpdateResult;
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.port.SyncJobRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 台账状态写入器（代码设计 6.2 ledgerWriter / 8.2 状态投影，v6 对位一期 ExamStatusWriter）。
 * 一切台账写入的唯一收口：
 * keepAndExplain——保持当前状态、只更新简短中文消息（同消息不写放大）；
 * transition——带令牌 CAS 转移（段内连续步骤保令牌，段末交接清令牌）；
 * toTerminal——终态交接（清令牌让发现层复活通道立即可用）；
 * 计数递增/清零——判死证据持久化，跨重启不丢。
 *
 * <p>围栏纪律：CAS 0 行分类后 CLAIM_LOST / STATUS_CHANGED / NOT_FOUND 一律抛
 * {@link ClaimLostException}，编排统一按"停写、放弃本轮"处理，不做任何补偿写。
 * ALREADY_SAME 是崩溃恢复/重放的幂等命中，按成功对待。
 * 前置约定：调用方领取（tryClaim/acquireLease）后必须把令牌回填进 job 对象
 * （setClaimToken），此后所有写入的守卫都用该令牌。
 */
@Slf4j
@Component
public class LedgerStatusWriter {

    private static final int UPDATE_NOT_APPLIED_RETRIES = 1;

    private final SyncJobRepository repository;

    public LedgerStatusWriter(SyncJobRepository repository) {
        this.repository = repository;
    }

    /** 保持状态不变，仅解释当前在等什么（观察/退避类消息；消息只放脱敏短文本） */
    public void keepAndExplain(SyncJob job, String shortMessage) {
        MessageUpdateResult result = repository.updateMessageIfChanged(
                job.getId(), job.stateEnum(), job.getMessage(), shortMessage);
        if (result == MessageUpdateResult.UPDATE_NOT_APPLIED) {
            // 消息并发变化后重查仍不同：有限重试一次，再失败告警（复刻一期）
            result = repository.updateMessageIfChanged(
                    job.getId(), job.stateEnum(), null, shortMessage);
            if (result == MessageUpdateResult.UPDATE_NOT_APPLIED) {
                log.warn("台账消息更新未生效，人工关注: job={} msg={}", job.getId(), shortMessage);
            }
        }
        job.setMessage(shortMessage);
    }

    /**
     * 带令牌 CAS 转移。clearClaim=false 为段内连续步骤（如 STAGED→PARSED 前的中间步，
     * 保持令牌）；true 为段末交接（回 READY/终态等，清令牌让下一段立即可领）。
     * message 传 null 时保留库内现值（SQL 空串不覆盖，F-05）——放弃路径的失败
     * 解释已由 keepAndExplain 落账，交接不得抹空。
     * 成功后同步 job 内存视图（state/message），失败抛 ClaimLostException。
     */
    public void transition(SyncJob job, SyncJobState expectedState, SyncJobState targetState,
                           String message, boolean clearClaim) {
        StateTransitionResult result = repository.compareAndSetState(
                job.getId(), expectedState, targetState,
                job.getClaimToken(), message, clearClaim);
        if (result == StateTransitionResult.SUCCEEDED
                || result == StateTransitionResult.ALREADY_SAME) {
            job.setState(targetState.name());
            if (message != null) {
                job.setMessage(message);
            }
            if (clearClaim) {
                job.setClaimToken(null);
                job.setClaimExpiresAt(null);
            }
            return;
        }
        throw new ClaimLostException(result,
                "job=" + job.getId() + " " + expectedState + "→" + targetState);
    }

    /**
     * 终态交接（EMPTY_SOURCE / FTP_BLOCKED / UNPARSEABLE 等）：清令牌 + 落终态消息。
     * 可复活终态由发现层在下一轮扫描出现新证据时走 reviveTerminal，本方法不做复活。
     */
    public void toTerminal(SyncJob job, SyncJobState expectedState,
                           SyncJobState targetState, String shortMessage) {
        transition(job, expectedState, targetState, shortMessage, true);
        log.info("台账终态: job={} {}→{} msg={}", job.getId(), expectedState, targetState,
                shortMessage);
    }

    /**
     * 判死/观察计数递增（持久，跨重启不丢）。返回递增后的计数——单写者 + 令牌守卫
     * 前提下等于内存快照 + 1；令牌被接管时抛 ClaimLostException（停写）。
     */
    public int incrementCounter(SyncJob job, JobCounter counter) {
        if (!repository.incrementJobCounter(job.getId(), job.getClaimToken(), counter)) {
            throw new ClaimLostException(StateTransitionResult.CLAIM_LOST,
                    "job=" + job.getId() + " counter=" + counter);
        }
        int next = currentValue(job, counter) + 1;
        writeBack(job, counter, next);
        return next;
    }

    /**
     * 源删缺失观察整写（2026-09-23 审 F2）：缺失集合指纹相同=同一批悬行的
     * 连续第 N 次观察（内存快照 + 1）；指纹变化=证据对象已轮换，保守重置为
     * 1——不跨集合继承计数。observations 由本方法计算后与指纹同笔整写落库
     * （与 incrementCounter 同一"单写者 + 令牌守卫"前提）；令牌被接管抛
     * ClaimLostException（停写）。
     */
    public int recordSourceMissingObservation(SyncJob job, String fingerprint) {
        boolean sameSet = fingerprint.equals(job.getSourceMissingFingerprint());
        int observations = sameSet ? currentValue(job, JobCounter.SOURCE_MISSING) + 1 : 1;
        if (!repository.recordSourceMissingObservation(job.getId(), job.getClaimToken(),
                observations, fingerprint)) {
            throw new ClaimLostException(StateTransitionResult.CLAIM_LOST,
                    "job=" + job.getId() + " counter=" + JobCounter.SOURCE_MISSING);
        }
        job.setSourceMissingCount(observations);
        job.setSourceMissingFingerprint(fingerprint);
        return observations;
    }

    /** 计数清零：相反证据中断观察（非空快照清空目录观察 / 成功连接清连续故障） */
    public void clearCounter(SyncJob job, JobCounter counter) {
        if (!repository.clearJobCounter(job.getId(), job.getClaimToken(), counter)) {
            throw new ClaimLostException(StateTransitionResult.CLAIM_LOST,
                    "job=" + job.getId() + " counter=" + counter);
        }
        writeBack(job, counter, 0);
        if (counter == JobCounter.SOURCE_MISSING) {
            // 集合证据随计数一并清（审 F2）：残留指纹会让清零后的新缺失集合
            // 被误判"轮换"重置 1——语义无差但证据口径要干净
            job.setSourceMissingFingerprint(null);
        }
    }

    private int currentValue(SyncJob job, JobCounter counter) {
        Integer value = readCounter(job, counter);
        return value == null ? 0 : value;
    }

    private void writeBack(SyncJob job, JobCounter counter, int value) {
        switch (counter) {
            case OBSERVE:
                job.setObserveCount(value);
                break;
            case FTP_FAILURE:
                job.setFtpFailureCount(value);
                break;
            case EMPTY_OBSERVATION:
                job.setEmptyObservationCount(value);
                break;
            case SOURCE_MISSING:
                job.setSourceMissingCount(value);
                break;
            case PARSE_FAILURE:
                job.setParseFailureCount(value);
                break;
            default:
                throw new IllegalArgumentException("未知计数列: " + counter);
        }
    }

    private Integer readCounter(SyncJob job, JobCounter counter) {
        switch (counter) {
            case OBSERVE:
                return job.getObserveCount();
            case FTP_FAILURE:
                return job.getFtpFailureCount();
            case EMPTY_OBSERVATION:
                return job.getEmptyObservationCount();
            case SOURCE_MISSING:
                return job.getSourceMissingCount();
            case PARSE_FAILURE:
                return job.getParseFailureCount();
            default:
                throw new IllegalArgumentException("未知计数列: " + counter);
        }
    }
}
