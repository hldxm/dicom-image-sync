package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.ParkedPathClaim;
import com.ykys.dicomparser.domain.model.StudyFileFact;
import com.ykys.dicomparser.domain.model.SyncArtifact;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 文件级台账端口（代码设计 8.2，PR-V2）。发现层只写 PENDING 事实行：
 * uk(job_id, remote_path) 幂等，已存在的行一律不动（mtime/size 变化不算新证据，
 * 计 pathReuse 观察计数；内容真冲突由下载段 SHA-256/no-replace 把守，V3）。
 * 处置流转自 2026-09-10 部分发布起经本端口扩面（markFailed 的 FAILED 终局）；
 * DOWNLOADED/VERIFIED 等中间态仍不落库——接管=整批重做，SHA 复用收敛。
 */
public interface SyncArtifactRepository {
    default List<String> findUnpublished(Long jobId) {
        throw new UnsupportedOperationException("Source replica state lookup required");
    }


    /**
     * 批量落 PENDING 事实（新检查目录全量 / 追加目录增量）。
     * 行已存在时 no-op——同一文件路径绝不因 mtime/size 变化被改写。
     */
    void upsertPendingFacts(Long jobId, List<StudyFileFact> facts);

    /**
     * 批量取文件台账（发现层 diff 的 path 基准）。
     * 返回 jobId → 该 job 的全部 artifact 行；空入参返回空 Map。
     */
    Map<Long, List<SyncArtifact>> findByJobIds(Collection<Long> jobIds);

    /**
     * 该 job 的 PENDING 悬行数＝已落事实但尚未进入 image360 的文件
     * （按 source_document_path 与台账路径同口径比对）。注册完成点扫尾用：
     * PARSED/REGISTERING 静默窗口内到达的新文件只落 PENDING 事实（吸收变化证据、
     * 保锚点稳定），不在本轮注册行集里——注册成功后必须检查悬行并转 APPENDING，
     * 否则该批文件因"台账已见过"永不再触发发现层 diff（第五轮评审 #1，PR-V6a 修复）。
     * 注意只数"未进 image360"的：已发布文件对应的 PENDING 行不算（PR-V6b），
     * 部分发布标记的 FAILED 行也不算（2026-09-10 审核批 1 缺陷 1）——否则
     * 注册完成点每轮都数到存量行，无限转追加。
     */
    int countPending(Long jobId, String remoteStudyRoot);

    /**
     * 混合批部分发布（2026-09-10 审核批 1 缺陷 1）：单 Study 批内的解析类
     * 失败文件标记 FAILED + error_class，悬行语义就此闭合——countPending
     * 不再计（state 已非 PENDING）、坏文件不拖累注册完成点。失败边界行
     * （image360）另行投影；同路径重新入账时 upsert 复位（见 mapper ODKU）。
     */
    void markFailed(Long jobId, List<String> remotePaths, String errorClass);

    /**
     * 源删悬行除名候选：countPending 同口径的行版（PENDING 且未进 image360），
     * 返回 remote_path 列表。追加轮与源端快照比对用；空列表=无悬行。
     */
    List<String> findPendingDangling(Long jobId, String remoteStudyRoot);

    /**
     * 源删除名回归复位：FAILED+SOURCE_VANISHED 行在同路径重现在源端时回
     * PENDING 重走下载（error_class 清空）。守卫在 SQL——解析类坏文件
     * FAILED 不在复位之列。
     */
    void resetSourceVanished(Long jobId, List<String> remotePaths);

    void backfillParkedPaths(Long jobId, Map<String, String> finalPathByRemotePath);

    boolean existsFinalPathClaim(String finalPath);

    /**
     * 摘除停放落款（外审 R5 停放证据回查）：镜像文件缺失/长度不符时按
     * （job，检查根相对路径）清 final_path 回无落款 PENDING——文件重回
     * 下载视图本轮重下补齐（下载零容忍），落款失真不再伪装「已落盘」。
     * 守卫=state PENDING 且落款在场：已被他途改写（终局/复位）的行不动。
     */
    void clearParkedMarker(Long jobId, List<String> remotePaths);

    // ===== 停放路径认领（sync_parked_path_claim，v6h）=====

    /**
     * 停放落款时批量入册认领（成品字节数/摘要同时取证）。调用次序不变量：
     * 先认领、后 backfillParkedPaths 落款——两步之间崩溃只留下陈旧认领
     * （残骸按真冲突保留＝多保护），不产生「落款在场认领缺失」的漏保护。
     */
    void upsertParkedClaims(List<ParkedPathClaim> claims);

    /**
     * 该 job 的全部认领行（final_path → 行）。停放镜像回查取成品证据用；
     * 停放行存在而无认领行＝不变量破口（理论不可达），调用侧按无证据口径
     * 受控补证兜底。
     */
    Map<String, ParkedPathClaim> findParkedClaimsByJob(Long jobId);

    /**
     * 存量回填行受控补证：认领在册但成品证据缺失（迁移回填行）时，以在盘
     * 字节数记为基线证据——发布链落盘时已校验内容，此刻在盘即基线；不再
     * 拿源快照字节数比对归一化成品（完好成品被误判失真＝重复下载＋防删
     * 认领误撤销）。行缺失时按最小形状补插（顺带修复不变量破口）。
     */
    void recordParkedClaimEvidence(Long jobId, String remotePath, String finalPath,
                                   long productSize);

    /**
     * 摘除落款配套释放认领：clearParkedMarker 成功后软释放对应认领
     * （released_at 置位——账号无 DELETE 权限，与「artifact 面禁物理
     * delete」契约同一纪律），残骸吸收恢复无主判定；再停放由
     * upsertParkedClaims 的 ODKU 复活。失败留下的陈旧认领只产生多保护
     * （安全向），调用侧告警不上抛。
     */
    void clearParkedClaims(Long jobId, List<String> finalPaths);
}
