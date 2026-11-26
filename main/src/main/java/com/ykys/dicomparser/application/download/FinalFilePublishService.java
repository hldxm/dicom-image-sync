package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.Image360PublishService;
import com.ykys.dicomparser.application.support.FinalPathGuard;
import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.FinalPathContentConflictException;
import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.config.SyncRetryProperties;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.FilePublicationPlan;
import com.ykys.dicomparser.domain.model.FilePublicationResult;
import com.ykys.dicomparser.domain.model.FinalFileDecision;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.PublishedFile;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.port.AtomicNoReplacePublisher;
import com.ykys.dicomparser.port.FinalFileRepository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 最终文件发布服务（代码设计 6.7.2 / 6.9）：
 * plan——只读 inspect 生成 CREATE_NEW / REUSE_IDENTICAL 决策（同路径不同
 * 哈希在计划期即抛冲突，绝不带冲突进入发布）。内容冲突（目标非空且哈希
 * 确证不同）先按无主残骸吸收处理一轮（2026-09-24 换包批 B#3）：image360
 * 反查无成功行=旧链残骸视同路径空闲，删除后重规划按 CREATE_NEW 重建；
 * 有成功行=真冲突照旧抛出进冲突计数/QUAR。
 * publish——FinalPathGuard 按路径全序互斥后逐文件原子 no-replace 发布，
 * 复用项复核可读性与哈希并刷新认领时间戳（复用即认领：发布返回至成功行
 * 提交之间无数据库事实可证，新鲜 mtime 是唯一持久认领——堵并发吸收误删，
 * 20260924 外审问题2）。发布只接受本计划的暂存结果，文件移动后 control
 * 交给 Image360PublishService.publishStableBatch（顺序不可交换）。
 */
@Service
public class FinalFilePublishService {

    private static final Logger log = LoggerFactory.getLogger(FinalFilePublishService.class);

    /** 残骸吸收新鲜度门槛（外审 R5）：内容冲突吸收只针对 mtime 早于该门槛的
     *  文件（48 小时）。并发在途产物（他任务刚发布、成功行未提交/未写）秒级
     *  新鲜，旧链残骸以周计——两窗不相交，新鲜冲突文件按真冲突保留（重规划
     *  抛出进冲突计数/QUAR），不依赖任何时序假设 */
    private static final long RESIDUE_MIN_AGE_MILLIS = 48L * 60 * 60 * 1000;

    private final FinalFileRepository finalFileRepository;
    private final AtomicNoReplacePublisher publisher;
    private final FinalPathGuard finalPathGuard;
    private final SyncRetryProperties retryProperties;
    private final Image360PublishService image360PublishService;
    private final SyncArtifactRepository artifactRepository;

    public FinalFilePublishService(FinalFileRepository finalFileRepository,
                                   AtomicNoReplacePublisher publisher,
                                   FinalPathGuard finalPathGuard,
                                   SyncRetryProperties retryProperties,
                                   Image360PublishService image360PublishService,
                                   SyncArtifactRepository artifactRepository) {
        this.finalFileRepository = finalFileRepository;
        this.publisher = publisher;
        this.finalPathGuard = finalPathGuard;
        this.retryProperties = retryProperties;
        this.image360PublishService = image360PublishService;
        this.artifactRepository = artifactRepository;
    }

    /** 只读决策（文件移动前）；仅对无失败且参与门禁的暂存结果生成决策并按序对应 */
    public FilePublicationPlan plan(StudyJobKey jobKey, HospitalProfile profile,
                                    List<StagedFileResult> staged) {
        List<StagedFileResult> plannable = plannableFiles(staged);
        try {
            return buildPlan(jobKey, plannable);
        } catch (FinalPathContentConflictException e) {
            log.warn("最终路径内容冲突，先按无主残骸吸收处理: {}", e.getMessage());
            absorbUnclaimedFinalPathResidues(profile, plannable);
            return buildPlan(jobKey, plannable);
        }
    }

    /** 参与发布判据（原 plan 循环不变量）：无失败、过状态 2 门禁、成品与最终路径齐备 */
    private List<StagedFileResult> plannableFiles(List<StagedFileResult> staged) {
        List<StagedFileResult> plannable = new ArrayList<>();
        for (StagedFileResult file : staged) {
            if (file.getFailure() != null
                    || !file.getCategory().participatesInStatus2Gate()) {
                continue;
            }
            if (file.getReadyPath() == null || file.getIntendedFinalPath() == null) {
                throw new DataConflictException("参与发布的暂存结果缺少成品或最终路径: "
                        + file.getSource().getKey());
            }
            plannable.add(file);
        }
        return plannable;
    }

    private FilePublicationPlan buildPlan(StudyJobKey jobKey, List<StagedFileResult> plannable) {
        List<FinalFileDecision> decisions = new ArrayList<>();
        for (StagedFileResult file : plannable) {
            decisions.add(finalFileRepository.inspect(
                    file.getReadyPath(), file.getStagedSha256(), file.getIntendedFinalPath()));
        }
        return new FilePublicationPlan(jobKey, plannable, decisions);
    }

    /**
     * 无主最终路径残骸吸收（2026-09-24 换包批 B#3，外审 R5 加固）：旧链在
     * 最终路径留下的非空文件与暂存成品哈希不同（0 字节族已由
     * FinalFileConflictPolicy 空指纹放行，不在此列）。两遍式：
     * 第一遍（锁外）便宜筛选+哈希分类产出候选删除集；第二遍在 FinalPathGuard
     * 路径全序租约内（与 publish 同一把锁）删前四证据全过——①mtime 超龄
     * （48h 门槛：并发在途产物秒级新鲜，新鲜=疑在途按真冲突保留，时序零
     * 假设）②非台账停放落款（外审 R7：停放文件没有 image360 成功行是设计
     * 内形态，final_path 认领在 image360 反查之前）③image360 反查无成功行
     * 认领（无主）④目录项仍在。任一不过=保留，由重规划按原判据处理；
     * 全过则删除后重规划按 CREATE_NEW 重建。
     * 跳过形态（哈希暂缺/不存在/目录/软链/不可读/0 字节/同内容）留给重规划。
     * 发布期撞同类冲突不吸收——no-replace 原子性兜底。
     */
    private void absorbUnclaimedFinalPathResidues(HospitalProfile profile,
                                                  List<StagedFileResult> plannable) {
        List<StagedFileResult> candidates = new ArrayList<>();
        List<Path> candidatePaths = new ArrayList<>();
        for (StagedFileResult staged : plannable) {
            // 停放的附件可以长期没有 image360 行；超龄且无成功行不能证明它无主。
            // 即使本轮已找到 Series，也不能删除另一来源早先停放的附件。
            if (!staged.getCategory().isDicomParseable() || staged.getAttributedSeries() == null) {
                continue;
            }
            Path target = staged.getIntendedFinalPath();
            if (staged.getStagedSha256() == null || staged.getStagedSha256().isEmpty()) {
                continue; // 暂存哈希缺失=下载侧缺陷，留给发布器按原判据拒绝
            }
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isReadable(target)) {
                continue; // 不存在/目录/软链/不可读：重规划按原冲突形态抛出
            }
            String targetSha256;
            try {
                if (Files.size(target) == 0) {
                    continue; // 0 字节族由空指纹放行通道处理，不重复吸收
                }
                targetSha256 = IntegrityDigest.sha256(target);
            } catch (IOException e) {
                continue; // 读取失败：无法证明内容，留给重规划
            }
            if (targetSha256.equals(staged.getStagedSha256())) {
                continue; // 同内容：重规划自然 REUSE_IDENTICAL
            }
            candidates.add(staged);
            candidatePaths.add(target);
        }
        if (candidates.isEmpty()) {
            return;
        }
        try (FinalPathGuard.Lease lease = finalPathGuard.acquireAll(
                candidatePaths, retryProperties.getFinalPathLockTimeout())) {
            for (StagedFileResult staged : candidates) {
                Path target = staged.getIntendedFinalPath();
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    continue; // 第一遍后已被他方处理
                }
                try {
                    long ageMillis = System.currentTimeMillis()
                            - Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS)
                                    .toMillis();
                    if (ageMillis < RESIDUE_MIN_AGE_MILLIS) {
                        log.warn("最终路径冲突文件尚新鲜（疑在途产物），按真冲突保留: {} ageMs={}",
                                target, ageMillis);
                        continue;
                    }
                    // 停放落款认领查证（外审 R7）：final_path 等值命中=该文件是
                    // 停放工件的镜像本体——停放文件没有 image360 成功行是设计内
                    // 形态，不查即被下方「无主」判据删掉；落款还在、下载轮跳过
                    // 逻辑据此判「已落盘」，删除＝静默永久丢失。必须在 image360
                    // 反查之前：停放行永远等不到成功行兜底。
                    if (artifactRepository.existsFinalPathClaim(target.toString())) {
                        log.warn("最终路径冲突文件是台账停放落款（字节已停放在盘、注册暂缓），按真冲突保留: {}",
                                target);
                        continue;
                    }
                    if (image360PublishService.hasSuccessRowUnderPath(staged, profile)) {
                        log.warn("最终路径残骸有成功行认领，按真冲突保留: {}", target);
                        continue;
                    }
                    if (Files.deleteIfExists(target)) {
                        log.warn("最终路径无主陈旧残骸已吸收（租约内三证据全过）: {}", target);
                    }
                } catch (IOException e) {
                    log.warn("最终路径残骸吸收失败，按原冲突处理: {}", target, e);
                }
            }
        }
    }

    /** 逐文件发布：新目标走原子 no-replace 创建，复用目标复核可读 */
    public FilePublicationResult publish(FilePublicationPlan plan) {
        List<Path> paths = new ArrayList<>();
        for (StagedFileResult file : plan.getStagedFiles()) {
            paths.add(file.getIntendedFinalPath());
        }
        try (FinalPathGuard.Lease lease = finalPathGuard.acquireAll(paths,
                retryProperties.getFinalPathLockTimeout())) {
            List<PublishedFile> published = new ArrayList<>(plan.getStagedFiles().size());
            for (int i = 0; i < plan.getStagedFiles().size(); i++) {
                StagedFileResult staged = plan.getStagedFiles().get(i);
                FinalFileDecision decision = plan.getDecisions().get(i);
                if (decision.isCreateNew()) {
                    published.add(publisher.publishCreateNew(
                            staged.getReadyPath(), staged.getStagedSha256(), decision.getFinalPath()));
                    log.debug("最终文件已创建: {}", decision.getFinalPath());
                } else {
                    if (!finalFileRepository.isReadableRegularFile(decision.getFinalPath())) {
                        throw new DataConflictException(
                                "复用目标不可读（可能被并发清理）: " + decision.getFinalPath());
                    }
                    String currentSha256;
                    try {
                        currentSha256 = IntegrityDigest.sha256(decision.getFinalPath());
                    } catch (IOException e) {
                        throw new DataConflictException(
                                "复用目标读取失败（无法证明内容一致）: " + decision.getFinalPath());
                    }
                    if (!currentSha256.equals(decision.getTargetSha256())) {
                        throw new FinalPathContentConflictException(
                                "复用目标内容已变化（计划后被并发替换）: " + decision.getFinalPath());
                    }
                    touchAsClaim(decision.getFinalPath());
                    published.add(new PublishedFile(
                            decision.getFinalPath(), decision.getTargetSha256(), false));
                    log.debug("最终文件按相同哈希复用（已刷新认领时间戳）: {}", decision.getFinalPath());
                }
            }
            return new FilePublicationResult(published);
        }
    }

    /** 复用即认领（20260924 外审问题2）：发布返回（租约释放）到
     *  publishStableBatch 成功行提交之间，无任何数据库事实可证明该文件
     *  正被本任务复用——唯一持久的认领事实就是新鲜 mtime（吸收门禁 48h
     *  龄门槛据此把复用中的文件识别为"疑在途产物"而保留）。刷新失败按
     *  基础设施异常上抛整批重试（降级继续=重开误删窗口） */
    private static void touchAsClaim(Path finalPath) {
        try {
            Files.setLastModifiedTime(finalPath,
                    FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException e) {
            throw new UncheckedIOException("复用认领时间戳刷新失败: " + finalPath, e);
        }
    }
}
