package com.ykys.dicomparser.mapper;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.domain.model.ParkedPathClaim;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 文件台账 sync_artifact 表 SQL 面（代码设计 8.2，PR-V2）。
 * 发现层专用：upsert 幂等（uk no-op）、按 job 批量取 path 基准；
 * 下载段处置流转（DOWNLOADED..PUBLISHED/REUSED/FAILED）在 V3 扩面。
 */
@DS("360")
@Mapper
public interface SyncArtifactMapper {
    List<String> findUnpublished(@Param("jobId") Long jobId);


    /** 批量落 PENDING：ON DUPLICATE KEY no-op，既有行（含处置中/已完成）绝不被发现层改写 */
    int upsertPendingFacts(@Param("rows") List<SyncArtifact> rows);

    /** 按 job 集合取全部文件台账行（diff 的 path 基准） */
    List<SyncArtifact> selectByJobIds(@Param("jobIds") List<Long> jobIds);

    /**
     * 该 job 的 PENDING 悬行数＝已落事实但尚未进入 image360 的文件
     * （not exists 按 source_document_path 同口径比对）。注册完成点
     * 扫尾用：已发布文件不算悬行，否则注册完成点每轮都数到存量行，
     * 无限 REGISTERED→APPENDING 循环（PR-V6b 修复）。
     */
    int countPending(@Param("jobId") Long jobId,
                     @Param("remoteStudyRoot") String remoteStudyRoot);

    /**
     * 混合批部分发布：解析类失败子集标 FAILED（state 列 DDL 预枚举，
     * 零结构变更）。只动 PENDING 行——已处置/已复位的行不被改写。
     */
    int markFailed(@Param("jobId") Long jobId,
                   @Param("remotePaths") List<String> remotePaths,
                   @Param("errorClass") String errorClass);

    /**
     * 源删悬行除名候选：countPending 同口径的行版（PENDING 且未进 image360），
     * 返回 remote_path。追加轮拿去与源端快照比对，连续缺坚守 SOURCE_VANISHED
     * 确认次数后由编排 markFailed 终局。
     */
    List<String> findPendingDangling(@Param("jobId") Long jobId,
                                     @Param("remoteStudyRoot") String remoteStudyRoot);

    /**
     * 源删除名回归复位：同路径重现在源端（编排已按快照筛过）时回 PENDING
     * 重走下载。守卫=state FAILED 且 error_class SOURCE_VANISHED——解析类
     * 坏文件 FAILED 不在复位之列（重下是纯 FTP 浪费）。
     */
    int resetSourceVanished(@Param("jobId") Long jobId,
                            @Param("remotePaths") List<String> remotePaths);

    int backfillParkedPaths(@Param("rows") List<SyncArtifact> rows);

    /**
     * 停放落款认领查证（外审 R7 残骸吸收防删）：final_path 等值命中即
     * 该路径是停放文件的镜像落款。final_path 只有停放落款一个写者，
     * 吸收删除前必查——停放文件没有 image360 成功行是设计内形态。
     */
    boolean existsFinalPathClaim(@Param("finalPath") String finalPath);

    /**
     * 摘除停放落款（外审 R5 停放证据回查）：镜像缺失/长度不符的停放行
     * 清 final_path 回无落款 PENDING 重走下载。只动 PENDING 且落款在场
     * 的行，已被他途改写（终局/复位）的行不被改写。
     */
    int clearParkedMarker(@Param("jobId") Long jobId,
                          @Param("remotePaths") List<String> remotePaths);

    // ===== 停放路径认领（sync_parked_path_claim，v6h：final_path SHA-256
    // 主键点查替掉工件表无索引等值查询；成品字节数/摘要证据同表承载）=====

    /** 停放落款时批量入册认领（ODKU：重停放刷新成品证据，幂等） */
    int upsertParkedClaims(@Param("rows") List<ParkedPathClaim> rows);

    /** 认领点查（path_key=SHA-256 hex 主键等值，残骸吸收防删用） */
    boolean existsParkedClaimByKey(@Param("pathKey") String pathKey);

    /** 该 job 的全部在册认领行（停放镜像回查取成品证据用；软释放行不计） */
    List<ParkedPathClaim> selectParkedClaimsByJob(@Param("jobId") Long jobId);

    /** 存量行受控补证：在盘字节数记为成品证据（行缺则按最小形状补插） */
    int upsertParkedClaimEvidence(@Param("pathKey") String pathKey,
                                  @Param("jobId") Long jobId,
                                  @Param("remotePath") String remotePath,
                                  @Param("finalPath") String finalPath,
                                  @Param("productSize") long productSize);

    /** 摘除落款时同步软释放认领（released_at 置位；账号无 DELETE 权限，
     * 与契约测试「artifact 面禁物理 delete」同一纪律） */
    int releaseParkedClaims(@Param("jobId") Long jobId,
                            @Param("pathKeys") List<String> pathKeys);
}
