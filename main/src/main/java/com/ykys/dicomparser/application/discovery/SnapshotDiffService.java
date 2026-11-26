package com.ykys.dicomparser.application.discovery;

import com.ykys.dicomparser.application.download.LedgerDownloadService;
import com.ykys.dicomparser.application.support.VanishedArtifactReaper;
import com.ykys.dicomparser.domain.model.DiscoveryDiff;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.StudyFileFact;
import com.ykys.dicomparser.domain.model.StudyScan;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.policy.FileTypePolicy;
import com.ykys.dicomparser.domain.policy.QuarantineFacePolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 扫描快照 × 台账的纯内存比对（代码设计 4.4 / 9.1，PR-V2）。
 * 新文件证据 = 新路径：同路径不同 mtime/size 只计 pathReuse（观察），
 * 不触发任何处置——内容真冲突由下载段 SHA-256/atomic no-replace 把守（V3）。
 * 本类不碰数据库；台账基准视图由调用方装填（FULL 分页 / INCREMENTAL 逐目录点查）。
 */
@Service
public class SnapshotDiffService {

    private static final Logger log = LoggerFactory.getLogger(SnapshotDiffService.class);

    private final Clock clock;
    private final FileTypePolicy fileTypePolicy;

    public SnapshotDiffService(Clock clock, FileTypePolicy fileTypePolicy) {
        this.clock = clock;
        this.fileTypePolicy = fileTypePolicy;
    }

    public DiscoveryDiff diff(StudyScan scan,
                              Map<String, SyncJob> ledgerByRoot,
                              Map<Long, List<SyncArtifact>> artifactsByJobId,
                              HospitalProfile profile) {
        Map<String, List<StudyFileFact>> newStudies = new LinkedHashMap<String, List<StudyFileFact>>();
        Map<String, List<StudyFileFact>> changedStudies = new LinkedHashMap<String, List<StudyFileFact>>();
        List<String> unchangedRoots = new ArrayList<String>();
        Set<String> vanishedReappearedRoots = new HashSet<String>();
        int manuallyHeld = 0;
        int pathReuse = 0;
        List<String> heldFreshRoots = new ArrayList<String>();
        for (Map.Entry<String, List<StudyFileFact>> entry : scan.getStudies().entrySet()) {
            String root = entry.getKey();
            SyncJob job = ledgerByRoot.get(root);
            if (job == null) {
                // 未知空目录不入账（v3.11 维持既有形态）：医院预建空目录不造
                // 零文件 DISCOVERED 作业；空桶只对已知目录承载清空信号
                if (!entry.getValue().isEmpty()) {
                    newStudies.put(root, entry.getValue());
                }
                continue;
            }
            Map<String, SyncArtifact> known = indexByPath(artifactsByJobId.get(job.getId()));
            List<StudyFileFact> freshPaths = new ArrayList<StudyFileFact>();
            List<StudyFileFact> vanishedReappeared = new ArrayList<StudyFileFact>();
            for (StudyFileFact fact : entry.getValue()) {
                SyncArtifact artifact = known.get(fact.getRelativePath());
                if (artifact == null) {
                    freshPaths.add(fact);
                } else if (isVanishedFailed(artifact)) {
                    // 源删除名工件同名回归（2026-09-23 审 F1）：FAILED/SOURCE_VANISHED
                    // 的路径重现本身就是复位证据——在源端=医院放回了它，mtime/size
                    // 是否变化不影响判据（走 isReuseObserved 只会记观察，回归文件
                    // 永久漏同步）。解析类 FAILED 不在列：坏文件重投是纯 FTP 浪费，
                    // 处置走人工（§7.6）
                    vanishedReappeared.add(fact);
                } else if (isReuseObserved(artifact, fact)) {
                    pathReuse++;
                }
            }
            if (freshPaths.isEmpty()) {
                // 空源终态特判（PR-V6c，测试集 E03）：EMPTY_SOURCE 的终态前提=
                // 目录持续为空，"目录又有内容"（含同名重投，pathReuse 判据下
                // 永不 fresh）本身就是复活证据——否则终态 job 对同名重投永久
                // 失聪（人工改0重抽场景）。防循环天然成立：复活即离开终态集。
                if (job.stateEnum() == SyncJobState.EMPTY_SOURCE
                        && !entry.getValue().isEmpty()) {
                    // 纯附件终态例外（2026-09-29 外审 FOUR-4）：该终局的目录本就
                    // 非空、附件原样在场不是新证据——按 E03 特判复活会进入
                    // 复活→重处理→再终局的无限循环。判别=终局消息常量（与物理
                    // 空源同态下唯一可辨别的入口差异；消息非该常量〔含人工改写〕
                    // 保守按物理空源处理保持 E03 复活语义）。新路径复活不受影响
                    // （freshPaths 非空走下方通用分支）；源删回归名在场时优先
                    // 复位通道（FAILED 工件复位语义优先于静默规则）。
                    // 静默条件收窄（2026-09-29 外审 TWO-1）：终局前提=「源端无
                    // DICOM 内容」，而该判据只看当轮 staged 文件——终局时仍未
                    // 下载的 PENDING DICOM 不在其中（医院移走它后 jpg-only 批
                    // 即落终局；reaper 只认 APPENDING 入口，该工件从未落
                    // FAILED/SOURCE_VANISHED）。医院把 DICOM 原路径放回时：路径
                    // 已知不进 freshPaths、非 FAILED 不进 vanishedReappeared、
                    // 静默规则若只认消息常量就永久吞掉复活。判别只认 DICOM 可
                    // 解析类（分类是名字+策略的纯函数跨轮稳定）：快照出现任一
                    // DICOM 类文件=终局前提矛盾，照 E03 以全量快照为载荷复活
                    // （已知 PENDING 工件落账 ODKU 幂等）；非 DICOM 类（附件或
                    // txt 等其他现网文件）重见不破坏前提——目录仍无 DICOM，
                    // 复活只会回到复活→再终局循环，保持静默待人工。
                    if (LedgerDownloadService.PURE_ATTACHMENT_TERMINAL_MESSAGE
                                    .equals(job.getMessage())
                            && vanishedReappeared.isEmpty()
                            && !hasDicomParseableFile(entry.getValue(), profile)) {
                        unchangedRoots.add(root);
                        continue;
                    }
                    changedStudies.put(root, entry.getValue());
                    continue;
                }
                // 源清空信号（E13，v3.11）：REGISTERED 目录本轮确认为空——转
                // APPENDING 交下载段空源确认窗终局（第 22 边 APPENDING→
                // EMPTY_SOURCE，registered_at 非空判别）。空列表即信号载荷；
                // 其余状态不动：OBSERVING 等的空源确认本就由下载段领取扫描
                // 承载，EMPTY_SOURCE+空=终态续命，APPENDING+空=确认窗计数的
                // 任务属下载段，这里重复发信号反而绕过确认窗。
                if (job.stateEnum() == SyncJobState.REGISTERED
                        && entry.getValue().isEmpty()) {
                    changedStudies.put(root, entry.getValue());
                    continue;
                }
                // 源删除名回归触发（2026-09-23 审 F1）：作业除名悬行后完成落
                // REGISTERED——可领取态的复位由下载轮 skipFailedArtifacts 轮内
                // 承载（既有唯一可达窗口），REGISTERED 不在领取集且无新路径时
                // 回归文件没有任何触发通道（原实现落 unchanged，作业显示完成、
                // 文件持续漏同步）。这里把回归文件事实作为追加载荷送 changed，
                // 落账侧 CAS 先行+ODKU 复位（CAS 未命中保持 FAILED，下轮同判
                // 再触发，自愈）。PARSED/REGISTERING settle 到 REGISTERED 后
                // 下轮触发；QUARANTINED/CANCELLED=人工扣押不在触发范围。
                if (job.stateEnum() == SyncJobState.REGISTERED
                        && !vanishedReappeared.isEmpty()) {
                    changedStudies.put(root, vanishedReappeared);
                    vanishedReappearedRoots.add(root);
                    continue;
                }
                unchangedRoots.add(root);
                continue;
            }
            SyncJobState state = job.stateEnum();
            if (state == SyncJobState.QUARANTINED || state == SyncJobState.CANCELLED) {
                // 登记面隔离的新文件追加通道（2026-10-13 外审 F1）：注册侧裁决
                //（Oracle 契约冲突/uk 认领/注册防御终局）卡的是登记不是文件同步
                // ——文件本体已发布在库，源端新增文件必须继续同步（下载零容忍），
                // 送 changed 交落账侧 CAS QUARANTINED→APPENDING。freshPaths 非空
                // 才到本分支=新文件证据天然防复活循环；下载面隔离（目录归属冲突/
                // 确定性解析非法等，文件本体未入库、追加只会撞同一冲突）与
                // CANCELLED 维持人工扣押
                if (state == SyncJobState.QUARANTINED
                        && QuarantineFacePolicy.isRegistrationFace(job.getMessage())) {
                    changedStudies.put(root, freshPaths);
                    continue;
                }
                if (!freshPaths.isEmpty()) {
                    heldFreshRoots.add(root + " +" + freshPaths.size());
                }
                manuallyHeld++; // 人工扣押目录：不自动处置，事件计数暴露给运维
                continue;
            }
            changedStudies.put(root, freshPaths);
        }
        if (!heldFreshRoots.isEmpty()) {
            // 扣押目录出现新文件（2026-10-16 外审 R9）：下载面隔离/人工取消的
            // 目录不复活不落账，新文件在人工处置前不同步——下载零容忍下的已知
            // 静默缺口（两族为何不入登记面白名单见 QuarantineFacePolicy）。每轮
            // 一条聚合 WARN 留痕供巡检/复盘定位；不写库不加事件——扣押目录会
            // 逐轮重报，事件表会无界膨胀。
            log.warn("扣押目录出现新文件（人工处置前不同步）: 目录数={} 明细(≤5)={}",
                    heldFreshRoots.size(),
                    heldFreshRoots.subList(0, Math.min(5, heldFreshRoots.size())));
        }
        return new DiscoveryDiff(newStudies, changedStudies, unchangedRoots,
                manuallyHeld, pathReuse, vanishedReappearedRoots);
    }

    /** 源删除名回归判据：台账行 FAILED 且 error_class=SOURCE_VANISHED（Reaper 防抖除名的落款） */
    private static boolean isVanishedFailed(SyncArtifact artifact) {
        return "FAILED".equals(artifact.getState())
                && VanishedArtifactReaper.ERROR_CLASS.equals(artifact.getErrorClass());
    }

    /** 纯附件终态静默判据的 DICOM 判别（2026-09-29 外审 TWO-1）：快照里出现
     *  任一 DICOM 可解析类文件即「源端无 DICOM」终局前提矛盾（终局时未下载的
     *  PENDING DICOM 被医院移走再原路径放回的死角）。分类是名字+策略的纯函数，
     *  路径与文件名在 endsWith/matches 下同判，跨轮稳定。 */
    private boolean hasDicomParseableFile(List<StudyFileFact> facts, HospitalProfile profile) {
        for (StudyFileFact fact : facts) {
            if (fileTypePolicy.classify(fact.getRelativePath(), profile)
                    .isDicomParseable()) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, SyncArtifact> indexByPath(List<SyncArtifact> artifacts) {
        if (artifacts == null || artifacts.isEmpty()) {
            return new HashMap<String, SyncArtifact>();
        }
        Map<String, SyncArtifact> index = new HashMap<String, SyncArtifact>(artifacts.size() * 2);
        for (SyncArtifact artifact : artifacts) {
            index.put(artifact.getRemotePath(), artifact);
        }
        return index;
    }

    /** pathReuse 判据：同路径且 mtime/size 与台账事实不同（完全一致的重见是稳态，不计数） */
    private boolean isReuseObserved(SyncArtifact artifact, StudyFileFact fact) {
        if (artifact.getFileSize() != null && artifact.getFileSize() != fact.getSize()) {
            return true;
        }
        if (artifact.getSourceMtime() == null || fact.getModifiedTime() == null) {
            return artifact.getSourceMtime() == null && fact.getModifiedTime() != null;
        }
        LocalDateTime factMtime = LocalDateTime.ofInstant(fact.getModifiedTime(), clock.getZone());
        return !artifact.getSourceMtime().equals(factMtime);
    }
}
