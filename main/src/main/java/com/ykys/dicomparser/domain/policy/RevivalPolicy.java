package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.SyncJobState;
import lombok.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 终态自动复活策略（代码设计 9.1）：终态不是墓碑，发现层每轮仍对终态目录做快照比对；
 * 出现恢复证据即自动复活回 OBSERVING、清零计数、写 sync_event(job.revived)——
 * 把个别医院的日常人工"改 0 重抽"产品化。
 *
 * <p>证据口径：FTP_BLOCKED 的恢复证据 = 本轮扫描对该院 FTP 可达（扫描成功本身）；
 * EMPTY_SOURCE / UNPARSEABLE 的恢复证据 = 目录内出现台账未见的新文件。
 * QUARANTINED / CANCELLED 永不自动复活（内容冲突与人工决策必须人工解除）；
 * 人工复活走同一 reviveTerminal 通道，但由运维触发，不经本策略。
 */
@Component
public class RevivalPolicy {

    public boolean isAutoRevivable(SyncJobState terminalState) {
        return terminalState != null && terminalState.isAutoRevivable();
    }

    /**
     * @param ftpReachable             本轮扫描该院 FTP 是否可达（扫描成功即真）
     * @param sourceHasUnprocessedFiles 目录内是否出现台账未见的新文件
     */
    public Optional<RevivalDecision> evaluateAutoRevival(SyncJobState terminalState,
                                                         boolean ftpReachable,
                                                         boolean sourceHasUnprocessedFiles) {
        if (terminalState == null) {
            return Optional.empty();
        }
        switch (terminalState) {
            case FTP_BLOCKED:
                return ftpReachable
                        ? Optional.of(new RevivalDecision(SyncJobState.OBSERVING, "FTP恢复可达"))
                        : Optional.empty();
            case EMPTY_SOURCE:
            case UNPARSEABLE:
                return sourceHasUnprocessedFiles
                        ? Optional.of(new RevivalDecision(SyncJobState.OBSERVING, "源端出现新文件"))
                        : Optional.empty();
            default:
                // QUARANTINED / CANCELLED 与一切非终态：不自动复活
                return Optional.empty();
        }
    }

    @Value
    public static class RevivalDecision {

        SyncJobState targetState;

        String reason;
    }
}
