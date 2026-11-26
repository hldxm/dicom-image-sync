package com.ykys.dicomparser.application.discovery;

import com.ykys.dicomparser.domain.model.DiscoveryDiff;
import com.ykys.dicomparser.domain.model.StudyFileFact;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.policy.QuarantineFacePolicy;
import com.ykys.dicomparser.domain.policy.RevivalPolicy;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import lombok.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 发现结果落台账（代码设计 4.4 步骤 2 / 9.1，PR-V2）：
 * 新目录入账 DISCOVERED；已知目录按状态分流——REGISTERED 无主 CAS 转 APPENDING、
 * 登记面隔离的 QUARANTINED 按指纹 CAS 转 APPENDING（2026-10-13 外审 F1，
 * 注册侧裁决不阻断文件同步）、可复活终态经 RevivalPolicy 回 OBSERVING、
 * 其余非终态只补 artifact 事实并清锚点。
 * 锚点收敛：本轮有新文件的目录绝不锚定；无新文件且 stable_since 为空的
 * DISCOVERED/OBSERVING 目录锚定本轮时间（已锚定不动，防窗口永不过期饿死注册）。
 * 语句级幂等 + 单写者（每院同轮单扫描），崩溃半途由下轮 diff 自愈。
 */
@Service
public class LedgerUpsertService {

    private static final Logger log = LoggerFactory.getLogger(LedgerUpsertService.class);

    /** FTP_BLOCKED 复活兜底单轮上限：终态行正常个位数（一次断网一批），防脏数据撑爆 */
    private static final int REVIVE_BATCH = 100;

    private final SyncJobRepository jobRepository;
    private final SyncArtifactRepository artifactRepository;
    private final SyncEventRepository eventRepository;
    private final RevivalPolicy revivalPolicy;

    public LedgerUpsertService(SyncJobRepository jobRepository,
                               SyncArtifactRepository artifactRepository,
                               SyncEventRepository eventRepository,
                               RevivalPolicy revivalPolicy) {
        this.jobRepository = jobRepository;
        this.artifactRepository = artifactRepository;
        this.eventRepository = eventRepository;
        this.revivalPolicy = revivalPolicy;
    }

    public LedgerUpsertService forSource(String sourceId) {
        return new LedgerUpsertService(jobRepository.forSource(sourceId), artifactRepository,
                eventRepository, revivalPolicy);
    }

    @Value
    public static class DiscoveryLedgerResult {

        int discovered;

        int appending;

        int revived;

        int refreshed;

        int anchored;
    }

    /**
     * @param ledgerByRoot diff 用的台账基准视图（changed 分流要读原状态）
     * @param anchorLimit  锚定候选上限（每轮有界写入）
     */
    public DiscoveryLedgerResult apply(String hospitalCode, DiscoveryDiff diff,
                                       Map<String, SyncJob> ledgerByRoot, int anchorLimit) {
        int discovered = 0;
        int appending = 0;
        int revived = 0;
        int refreshed = 0;

        for (Map.Entry<String, List<StudyFileFact>> entry : diff.getNewStudies().entrySet()) {
            Long jobId = jobRepository.insertDiscovered(hospitalCode, entry.getKey());
            if (jobId == null) {
                continue; // 防御分支：现行 insertDiscovered 撞 uk 回查既有行 id，
                // 正常不返回 null；万一为空跳过本轮，目录已在账下轮按已知目录处理
            }
            artifactRepository.upsertPendingFacts(jobId, entry.getValue());
            eventRepository.record(jobId, hospitalCode, SyncEventTypes.JOB_DISCOVERED,
                    "files=" + entry.getValue().size());
            discovered++;
        }

        for (Map.Entry<String, List<StudyFileFact>> entry : diff.getChangedStudies().entrySet()) {
            SyncJob job = ledgerByRoot.get(entry.getKey());
            if (job == null) {
                continue; // 基准视图不含（并发被改）：放弃本轮，下轮再判
            }
            List<StudyFileFact> fresh = entry.getValue();
            SyncJobState state = job.stateEnum();
            if (state == SyncJobState.REGISTERED
                    && diff.getVanishedReappearedRoots().contains(entry.getKey())) {
                // 源删除名回归触发（2026-09-23 审 F1）：载荷=FAILED/SOURCE_VANISHED
                // 工件的重现事实。CAS 先行——未命中（并发流转/被领取）保持工件
                // FAILED，diff 触发器认 FAILED 状态下轮扫描同判再触发（自愈）；
                // 若先复位会留下 PENDING 悬行+REGISTERED，注册完成点扫尾是一次
                // 性的、触发条件已消失=复活 4a162b3 修的原死链。命中后 upsert
                // 载荷走 ODKU 的 FAILED 复位分支（PENDING 重走下载）
                boolean moved = jobRepository.compareAndSetStateUnclaimed(job.getId(),
                        SyncJobState.REGISTERED, SyncJobState.APPENDING,
                        "源删除名文件回归 " + fresh.size() + " 个，复位重走下载");
                if (moved) {
                    artifactRepository.upsertPendingFacts(job.getId(), fresh);
                    eventRepository.record(job.getId(), hospitalCode,
                            SyncEventTypes.JOB_APPENDING,
                            "files=" + fresh.size() + " vanished-reappeared");
                    appending++;
                }
            } else if (state == SyncJobState.REGISTERED) {
                artifactRepository.upsertPendingFacts(job.getId(), fresh);
                // 空 fresh = 源清空信号（E13，v3.11）：消息与事件区分于常规追加，
                // 语义同为 REGISTERED→APPENDING——下载段领取后走空源确认窗终局
                boolean cleared = fresh.isEmpty();
                boolean moved = jobRepository.compareAndSetStateUnclaimed(job.getId(),
                        SyncJobState.REGISTERED, SyncJobState.APPENDING,
                        cleared ? "源目录已清空，转追加链确认"
                                : "发现 " + fresh.size() + " 个新文件");
                if (moved) {
                    eventRepository.record(job.getId(), hospitalCode,
                            SyncEventTypes.JOB_APPENDING,
                            cleared ? "files=0 source-cleared" : "files=" + fresh.size());
                    appending++;
                }
                // CAS 失败（被领取/已流转）：PENDING 事实已留，下轮扫描再触发
            } else if (state == SyncJobState.QUARANTINED
                    && QuarantineFacePolicy.isRegistrationFace(job.getMessage())) {
                // 登记面隔离的新文件追加通道（2026-10-13 外审 F1）：diff 侧已按
                // 指纹＋freshPaths 非空筛过，这里 CAS 复活为追加链——文件本体
                // 已发布在库，新文件走既有 APPENDING 机器（已发布件由存量接管/
                // 复用机器跳过），注册重试撞同一裁决回 QUAR 有界（无新文件不再
                // 触发）。CAS 先行与源删回归同因：先写事实会在 CAS 未命中时留下
                // PENDING 悬行+QUARANTINED，diff 认 PENDING 不再算 fresh=吞掉
                // 复活证据的死链
                boolean moved = jobRepository.compareAndSetStateUnclaimed(job.getId(),
                        SyncJobState.QUARANTINED, SyncJobState.APPENDING,
                        "登记面隔离后源端新增 " + fresh.size() + " 个文件，转追加链");
                if (moved) {
                    artifactRepository.upsertPendingFacts(job.getId(), fresh);
                    eventRepository.record(job.getId(), hospitalCode,
                            SyncEventTypes.JOB_APPENDING,
                            "files=" + fresh.size() + " registration-quarantine-revived");
                    appending++;
                }
            } else if (state.isTerminal()) {
                Optional<RevivalPolicy.RevivalDecision> decision =
                        revivalPolicy.evaluateAutoRevival(state, true, true);
                if (decision.isPresent()) {
                    boolean moved = jobRepository.reviveTerminal(job.getId(), state,
                            "自动复活: " + decision.get().getReason());
                    if (moved) {
                        artifactRepository.upsertPendingFacts(job.getId(), fresh);
                        eventRepository.record(job.getId(), hospitalCode,
                                SyncEventTypes.JOB_REVIVED, decision.get().getReason());
                        revived++;
                    }
                }
            } else {
                // 非终态在途：只补事实清锚点，下载段领取时自然看到 PENDING 增量
                artifactRepository.upsertPendingFacts(job.getId(), fresh);
                jobRepository.markSourceChanged(job.getId());
                refreshed++;
            }
        }

        revived += reviveFtpBlockedOnScanSuccess(hospitalCode);

        int anchored = anchorUnchanged(hospitalCode, diff, anchorLimit);
        return new DiscoveryLedgerResult(discovered, appending, revived, refreshed, anchored);
    }

    /**
     * FTP_BLOCKED 复活兜底（无新文件门槛，静态分析 F-01）：apply 被调用即本轮
     * 该院扫描成功（扫描异常在 FtpScanService 已上抛，走不到这里），这正是
     * RevivalPolicy 承诺的"FTP 可达"恢复证据。FTP_BLOCKED 的转态前提是文件
     * 早已全部入账（PENDING 事实），FTP 恢复后目录常常再无新路径——fresh 门槛
     * 通道（changedStudies 分支）永不触发，作业对"单纯恢复"永久失聪、无事件
     * 无告警。防循环与 EMPTY_SOURCE 复活同论证：复活回 OBSERVING 后若 FTP 仍
     * 不可达，需重新攒满 6 次/2h 证据（FtpFailurePolicy）才回 FTP_BLOCKED。
     */
    private int reviveFtpBlockedOnScanSuccess(String hospitalCode) {
        int revived = 0;
        for (SyncJob job : jobRepository.selectClaimable(hospitalCode,
                Collections.singletonList(SyncJobState.FTP_BLOCKED), REVIVE_BATCH)) {
            Optional<RevivalPolicy.RevivalDecision> decision =
                    revivalPolicy.evaluateAutoRevival(job.stateEnum(), true, false);
            if (!decision.isPresent()) {
                continue; // 防御：状态集查出脏行（非 FTP_BLOCKED）不在此通道复活
            }
            boolean moved = jobRepository.reviveTerminal(job.getId(), job.stateEnum(),
                    "自动复活: " + decision.get().getReason());
            if (moved) {
                eventRepository.record(job.getId(), hospitalCode,
                        SyncEventTypes.JOB_REVIVED, decision.get().getReason());
                revived++;
            }
        }
        if (revived > 0) {
            log.info("扫描成功复活FTP_BLOCKED作业: hospital={} revived={}", hospitalCode, revived);
        }
        return revived;
    }

    /**
     * 锚定收敛（防饿死核心）：候选 = DISCOVERED/OBSERVING 且 stable_since 为空；
     * 本轮出现新文件的目录（新增/变化）排除——它们刚有文件到达，锚定即误判静默。
     * 已锚定的行 SQL 守卫 0 行跳过，不产生写放大。
     */
    private int anchorUnchanged(String hospitalCode, DiscoveryDiff diff, int anchorLimit) {
        Set<String> touched = new HashSet<String>();
        touched.addAll(diff.getNewStudies().keySet());
        touched.addAll(diff.getChangedStudies().keySet());
        int anchored = 0;
        for (SyncJob candidate : jobRepository.selectAnchoringCandidates(hospitalCode, anchorLimit)) {
            if (touched.contains(candidate.getRemoteStudyRoot())) {
                continue;
            }
            if (jobRepository.anchorStableSince(candidate.getId())) {
                anchored++;
            }
        }
        if (anchored > 0) {
            log.debug("锚定静默窗口起点: hospital={} anchored={}", hospitalCode, anchored);
        }
        return anchored;
    }
}
