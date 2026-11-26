package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 完成点 PENDING 悬行扫尾（PR-V6a 第五轮评审 #1；2026-09-20 外部复审 F3 起
 * 为注册完成与存量接管两个出口共享）：完成 CAS 前的静默窗口内到达的新文件
 * 只落 PENDING 事实（吸收变化证据、锚点得以稳定），不在本轮处理/注册行集
 * ——若无此扫尾，完成后该批文件因"台账已见过"永不再触发发现层 diff
 * （fresh 判据＝台账无此路径），永久漏处理。此处一次性检查：有悬行立即走
 * 既有 REGISTERED→APPENDING 合法边无缝转追加，下载段按源端快照接续处理。
 * 与发现层并发触发幂等（同款无主 CAS，只有一方 moved）。
 * 悬行判据＝尚未进入 image360 的 PENDING 文件（countPending 谓词：
 * '/' + 相对端点根的检查根 + '/' + remote_path，与 source_document_path
 * 同口径），不是裸数 state='PENDING'——工件状态无处置流转（发现层 no-op
 * upsert、后续链路不回写），裸计数会把已注册文件也数进去，每轮完成都无限
 * 转追加（PR-V6b 修复，测试集 A11/E 族黑盒暴露）。台账 root 相对发现根，
 * 谓词按相对端点根拼——discoveryRoot 非空时必须拼回缺失段，否则 not-exists
 * 永真、每次完成都误转追加（2026-09-10 审核坐标割裂修复）。
 * 扫尾自身失败只告警不上抛：完成事实已成立，不能因扫尾回滚语义；悬行可通过
 * 运维 SQL（PENDING 堆积监控）兜底发现。
 */
@Slf4j
@Component
public class PendingArtifactSweeper {

    private final SyncArtifactRepository artifactRepository;
    private final SyncJobRepository jobRepository;
    private final SyncEventRepository eventRepository;

    public PendingArtifactSweeper(SyncArtifactRepository artifactRepository,
                                  SyncJobRepository jobRepository,
                                  SyncEventRepository eventRepository) {
        this.artifactRepository = artifactRepository;
        this.jobRepository = jobRepository;
        this.eventRepository = eventRepository;
    }

    /**
     * 完成点扫尾：scene 为台账消息前缀（注册完成 / 存量接管）。
     *
     * @return 是否发生了 REGISTERED→APPENDING 转移（false=无悬行或 CAS 让位）
     */
    public boolean sweepCompletedToAppending(SyncJob job, HospitalProfile profile,
                                             String scene) {
        profile = profile.forSource(job.getSourceId());
        try {
            HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
            String endpointRelativeRoot = StudyDirectoryPolicy.prependDiscoveryRoot(
                    discovery == null ? null : discovery.getDiscoveryRoot(),
                    job.getRemoteStudyRoot());
            int pending = profile.isMultiSource() ? artifactRepository.findUnpublished(job.getId()).size()
                    : artifactRepository.countPending(job.getId(), endpointRelativeRoot);
            if (pending == 0) {
                return false;
            }
            boolean moved = jobRepository.compareAndSetStateUnclaimed(job.getId(),
                    SyncJobState.REGISTERED, SyncJobState.APPENDING,
                    scene + "仍有 " + pending + " 个未处理文件，转追加");
            if (moved) {
                eventRepository.record(job.getId(), job.getHospitalCode(),
                        SyncEventTypes.JOB_APPENDING,
                        "sweep files=" + pending);
                log.info("{}扫尾转追加: job={} pendingFiles={}", scene,
                        job.getId(), pending);
            }
            return moved;
        } catch (Exception e) {
            log.error("{} PENDING 扫尾失败（悬行待运维 SQL 兜底）: job={}",
                    scene, job.getId(), e);
            return false;
        }
    }
}
