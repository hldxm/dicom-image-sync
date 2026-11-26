package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.ProcessingFailure;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.model.UnparseableKind;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.OptionalInt;

/**
 * 确定性失败投影策略（代码设计 6.2 / 9.2 失败矩阵）：
 * 暂存批内存在"文件可读且确认 SOP UID 为空"（BLANK_SOP_UID）时，
 * 判定 UNPARSEABLE（现网负码 -22 的 v6 状态名）；退避日程本身由
 * RetryBackoffRegistry 管理（进程内执行态），本类只做投影判定与
 * 告警阈值判定，不写库。
 */
@Component
public class DeterministicFailurePolicy {

    private final SyncRetryProperties retry;

    public DeterministicFailurePolicy(SyncRetryProperties retry) {
        this.retry = retry;
    }

    /**
     * UNPARSEABLE 投影判定：任一暂存文件确认 SOP UID 为空即返回 -22
     * 候选（现网负码口径，供与既有契约对照）。其余确定性失败（超限/
     * 复读失败等）不判终态，保持原状态退避重试。
     */
    public OptionalInt projectConfirmedExistingStatus(List<StagedFileResult> staged) {
        if (staged == null) {
            return OptionalInt.empty();
        }
        for (StagedFileResult file : staged) {
            if (file.getFailure() != null
                    && file.getFailure().getKind() == ProcessingFailure.Kind.BLANK_SOP_UID) {
                return OptionalInt.of(-22);
            }
        }
        return OptionalInt.empty();
    }

    /**
     * 连续确定性失败达到阈值后持续告警（仍保持原状态重试，不判终态）。
     *
     * @param consecutiveFailures RetryBackoffRegistry 当前失败计数
     */
    public boolean shouldAlert(int consecutiveFailures) {
        return consecutiveFailures >= retry.getDeterministicFailureAlertAfter();
    }

    /**
     * 连续确定性失败达到阈值后转 QUARANTINED 人工裁决（PR-V6c）：重试永远
     * 不会成功的内容级失败（损坏/内容冲突/多候选）必须有终局出口，否则
     * TRANSFERRING↔READY 无限振荡（测试集 D 族黑盒证据）。计数由成功轮
     * 清零，"还在传"的目录间歇成功不会误杀。
     */
    public boolean shouldQuarantine(int consecutiveFailures) {
        return consecutiveFailures >= retry.getDeterministicFailureQuarantineAfter();
    }

    /**
     * v6 UNPARSEABLE 判定（代码设计 6.2）：暂存批内存在"文件已成功读取但确定性非法"
     * 时返回细分原因；传输失败、尚不能证明永久的解析失败、归属冲突都不进终态
     * （归属冲突保持观察并告警，6.3）。
     */
    public UnparseableKind classifyConfirmed(List<StagedFileResult> staged) {
        if (staged == null) {
            return null;
        }
        for (StagedFileResult file : staged) {
            if (file.getFailure() == null) {
                continue;
            }
            switch (file.getFailure().getKind()) {
                case BLANK_SOP_UID:
                    return UnparseableKind.SOP_EMPTY;
                case SERIES_UID_INVALID:
                    return UnparseableKind.SERIES_UID_INVALID;
                case DETERMINISTIC_INVALID:
                    return UnparseableKind.CORRUPT;
                default:
                    // TRANSFER_FAILED / PARSE_FAILED / ATTRIBUTION_CONFLICT：非终态
                    break;
            }
        }
        return null;
    }
}
