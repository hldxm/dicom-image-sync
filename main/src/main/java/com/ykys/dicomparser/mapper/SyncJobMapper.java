package com.ykys.dicomparser.mapper;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.dto.SyncJobAnchorDTO;
import com.ykys.dicomparser.dto.SyncJobRootPairDTO;
import com.ykys.dicomparser.dto.SyncJobStateCountDTO;
import com.ykys.dicomparser.dto.SyncJobStateDTO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 台账 sync_job 表 SQL 面（代码设计 8.2，PR-V1）。
 * 领取/围栏/CAS 语义见 SyncJobRepository 端口注释；
 * 租约守卫（claim_expires_at 空闲/过期才可领取）在每条领取 SQL 内，不依赖调用方预查。
 */
@DS("360")
@Mapper
public interface SyncJobMapper {

    /** 可领取任务：hospitalCode 为 null 表示跨院全局（最老优先） */
    List<SyncJob> selectClaimable(@Param("hospitalCode") String hospitalCode,
                                  @Param("states") List<String> states,
                                  @Param("limit") int limit);

    List<SyncJob> selectClaimableForSource(@Param("hospitalCode") String hospitalCode,
            @Param("states") List<String> states, @Param("limit") int limit,
            @Param("sourceId") String sourceId);

    SyncJob selectById(@Param("id") Long id);

    SyncJobStateDTO selectState(@Param("id") Long id);

    String selectStudyUid(@Param("id") Long id);

    /** 移动式领取：换令牌 + 状态转移；只领空闲/过期租约 */
    int tryClaim(@Param("id") Long id,
                 @Param("expectedState") String expectedState,
                 @Param("targetState") String targetState,
                 @Param("claimToken") String claimToken,
                 @Param("claimExpiresAt") LocalDateTime claimExpiresAt);

    /** 同态接管：只换令牌不转移状态（崩溃恢复），不抢活租约 */
    int acquireLease(@Param("id") Long id,
                     @Param("expectedState") String expectedState,
                     @Param("claimToken") String claimToken,
                     @Param("claimExpiresAt") LocalDateTime claimExpiresAt);

    /** 租约心跳：仅令牌持有者可续期 */
    int renewLease(@Param("id") Long id,
                   @Param("expectedState") String expectedState,
                   @Param("claimToken") String claimToken,
                   @Param("claimExpiresAt") LocalDateTime claimExpiresAt);

    /** 原地释放租约：状态与令牌双守卫 */
    int releaseLease(@Param("id") Long id,
                     @Param("expectedState") String expectedState,
                     @Param("claimToken") String claimToken);

    /** 可领性镜像（领取窗饿死根治批）：GREATEST 单调写——只推晚不提前，退避与静默约束取交 */
    int markNextEligible(@Param("id") Long id,
                         @Param("eligibleAt") LocalDateTime eligibleAt);

    /** 可领性镜像清除：置 NULL=立即可领 */
    int clearNextEligible(@Param("id") Long id);

    /** 带令牌 CAS 转移；clearClaim 时同笔清令牌；目标 REGISTERED 自动记 registered_at */
    int compareAndSetState(@Param("id") Long id,
                           @Param("expectedState") String expectedState,
                           @Param("targetState") String targetState,
                           @Param("claimToken") String claimToken,
                           @Param("message") String message,
                           @Param("clearClaim") boolean clearClaim);

    /** 只改消息：null-safe 不相等兜底防写放大；0 行由仓储层重查区分 */
    int updateMessageIfChanged(@Param("id") Long id,
                               @Param("expectedState") String expectedState,
                               @Param("message") String message);

    /** 终态复活：状态守卫 + 回 OBSERVING + 清零计数/水位锚点/租约 */
    int reviveTerminal(@Param("id") Long id,
                       @Param("terminalState") String terminalState,
                       @Param("message") String message);

    /** 首绑 Study UID：仅原值为空时写入 */
    int bindStudyUidIfAbsent(@Param("id") Long id,
                             @Param("studyInstanceUid") String studyInstanceUid);

    // ==================== 发现层（v6 4.4，PR-V2；v6.1 分块）====================

    /** 按医院+检查目录查 id（发现入账撞 uk 时幂等回落用） */
    default Long selectIdByHospitalRoot(String hospitalCode,
                                String remoteStudyRoot) {
        return selectIdByHospitalRootForSource(hospitalCode, remoteStudyRoot, "");
    }

    Long selectIdByHospitalRootForSource(@Param("hospitalCode") String hospitalCode,
                                @Param("remoteStudyRoot") String remoteStudyRoot, @Param("sourceId") String sourceId);

    /** 按医院+检查目录查整行（增量模式逐目录点查） */
    default SyncJob selectByHospitalRoot(String hospitalCode,
                                 String remoteStudyRoot) {
        return selectByHospitalRootForSource(hospitalCode, remoteStudyRoot, "");
    }

    SyncJob selectByHospitalRootForSource(@Param("hospitalCode") String hospitalCode,
                                 @Param("remoteStudyRoot") String remoteStudyRoot, @Param("sourceId") String sourceId);

    /** 按医院+检查目录集合批查整行（2026-09-28 扫描批查：一条 IN 替逐根点查） */
    default List<SyncJob> selectByHospitalRoots(String hospitalCode,
                                        List<String> remoteStudyRoots) {
        return selectByHospitalRootsForSource(hospitalCode, remoteStudyRoots, "");
    }

    List<SyncJob> selectByHospitalRootsForSource(@Param("hospitalCode") String hospitalCode,
                                        @Param("roots") List<String> remoteStudyRoots, @Param("sourceId") String sourceId);

    /**
     * 请求根配对（2026-09-28 外审 SIX-1 收口）：每请求根一条点查形态的等值查询
     * UNION ALL 融合——判等完全由列排序规则在 SQL 侧裁决（与 uk 同口径的 ci
     * 语义，含大小写/重音/尾随空格等价类），requested_root 原样回显请求拼写。
     * 大集合由仓储层分片（500/批）。
     */
    default List<SyncJobRootPairDTO> selectRootJobPairs(String hospitalCode,
                                                List<String> remoteStudyRoots) {
        return selectRootJobPairsForSource(hospitalCode, remoteStudyRoots, "");
    }

    List<SyncJobRootPairDTO> selectRootJobPairsForSource(@Param("hospitalCode") String hospitalCode,
                                                @Param("roots") List<String> remoteStudyRoots, @Param("sourceId") String sourceId);

    /**
     * 检查目录全集（全状态）：增量水位过滤的已知键集（PR-V6a，未知键不过滤）。
     * prefix 非空时按块前缀范围取（uk (hospital_code, remote_study_root) 前缀扫）。
     */
    default java.util.List<String> selectKnownRoots(String hospitalCode,
                                            String prefix) {
        return selectKnownRootsForSource(hospitalCode, prefix, "");
    }

    java.util.List<String> selectKnownRootsForSource(@Param("hospitalCode") String hospitalCode,
                                            @Param("prefix") String prefix, @Param("sourceId") String sourceId);

    /**
     * 锚定候选：非终态（8 态）且 stable_since 仍为空的行。
     * 增量模式下未被尾部命中的目录也要锚定，否则 stable_since 永空饿死检查
     * （锚点语义：未变化且 NULL → 锚定本轮；已锚定不动）。
     * 覆盖 PARSED/APPENDING/REGISTERING 是注册静默窗口的必要条件：
     * 源端变化清锚点后若无人重新锚定，注册领取条件永不到期（PR-V4）。
     */
    default List<SyncJob> selectAnchoringCandidates(String hospitalCode,
                                            int limit) {
        return selectAnchoringCandidatesForSource(hospitalCode, limit, "");
    }

    List<SyncJob> selectAnchoringCandidatesForSource(@Param("hospitalCode") String hospitalCode,
                                            @Param("limit") int limit, @Param("sourceId") String sourceId);

    /** 复核抽样：REGISTERED + registered_at 回看窗口（最新优先，只读）；
     *  注册完成 1 分钟内的新鲜作业不抽（A10-0006 复盘宽限，SQL 侧实现） */
    List<SyncJob> selectRegisteredForRecheck(@Param("hospitalCode") String hospitalCode,
                                             @Param("since") LocalDateTime since,
                                             @Param("limit") int limit);

    /** 台账状态截面（切换水印 W2）：14 态 → 计数 + 最老 first_seen_at */
    List<SyncJobStateCountDTO> selectStateCounts(@Param("hospitalCode") String hospitalCode);

    /** 台账锚点（切换水印 W1）：单院 max(id) 与 max(registered_at) */
    SyncJobAnchorDTO selectMaxAnchor(@Param("hospitalCode") String hospitalCode);

    /** 在途核对抽样（切换水印 W3）：REGISTERING + Study UID 已绑定，最老优先 */
    List<SyncJob> selectRegisteringForReconciliation(@Param("hospitalCode") String hospitalCode,
                                                     @Param("limit") int limit);

    /** 窗口内新入账检查目录数（断供看门狗发现地板；hospital 走 uk 前缀扫） */
    long countDiscoveredSince(@Param("hospitalCode") String hospitalCode,
                              @Param("since") LocalDateTime since);

    /** 窗口内注册完成检查数（断供看门狗注册地板；registered_at 空 = 未注册不计） */
    long countRegisteredSince(@Param("hospitalCode") String hospitalCode,
                              @Param("since") LocalDateTime since);

    /** 发现入账：新检查目录落 DISCOVERED 行（uk 幂等由仓储层兜底）；回写自增 id */
    int insertDiscovered(SyncJob job);

    /**
     * 无主 CAS（发现层发起：REGISTERED→APPENDING 追加/清空/回归复位、
     * QUARANTINED→APPENDING 登记面隔离新文件复活）：claim_token 与 claim_expires_at
     * 双空守卫——发现层没有令牌，绝不动被领取中的行。0 行=已流转或被持有，调用方放弃即可。
     */
    int compareAndSetStateUnclaimed(@Param("id") Long id,
                                    @Param("expectedState") String expectedState,
                                    @Param("targetState") String targetState,
                                    @Param("message") String message);

    /** 静默窗口锚定：仅在 stable_since IS NULL 时写入本轮扫描时间（已锚定不动，防窗口永不过期） */
    int anchorStableSince(@Param("id") Long id);

    /** 源端变化：清掉锚点（下一轮无变化再重新锚定）；仅已锚定时更新，防写放大 */
    int markSourceChanged(@Param("id") Long id);

    // ==================== 判死/观察计数（v6 6.2，PR-V3）====================

    /**
     * 计数原子自增（令牌守卫）：列由枚举在 XML choose 内硬编码。
     * 0 行 = 令牌不匹配（租约被接管），调用方按 fencing 停写。
     */
    int incrementJobCounter(@Param("id") Long id,
                            @Param("claimToken") String claimToken,
                            @Param("counter") JobCounter counter);

    /** 计数清零（令牌守卫）：非空快照中断空目录观察 / 成功连接中断连续 FTP 故障 */
    int clearJobCounter(@Param("id") Long id,
                        @Param("claimToken") String claimToken,
                        @Param("counter") JobCounter counter);

    /** 源删缺失观察整写（令牌守卫，2026-09-23 审 F2）：计数绝对值与缺失集合指纹
     *  同笔落——指纹相同=同集连续，变化=调用方已重置为 1（不跨集合继承计数） */
    int recordSourceMissingObservation(@Param("id") Long id,
                                       @Param("claimToken") String claimToken,
                                       @Param("observations") int observations,
                                       @Param("fingerprint") String fingerprint);

    // ==================== 检查级元数据（v6 4.7，PR-V4）====================

    /**
     * 发布事务内落检查级 DICOM 头（GENERALSTUDY 血缘）：令牌守卫；
     * NULL 字段不覆盖既有值（COALESCE，追加轮只补不改、重跑幂等）。
     */
    int updateStudyMetadata(@Param("id") Long id,
                            @Param("claimToken") String claimToken,
                            @Param("study") com.ykys.dicomparser.domain.model.ParsedStudyMetadata study);

    // ==================== 验证备注（v6 12 章，PR-V4）====================

    /** 验证失败备注：REGISTERED 守卫 + 自家前缀守卫（列空或自家前缀才写，
     *  非自家备注在场 0 行礼让） + null-safe 不相等兜底防写放大 */
    int updateVerifyRemarkIfChanged(@Param("id") Long id,
                                    @Param("expectedState") String expectedState,
                                    @Param("prefix") String prefix,
                                    @Param("remark") String remark);

    /** 复核通过自愈清除：LIKE 前缀守卫，只清自家备注 */
    int clearVerifyRemarkIfPrefixed(@Param("id") Long id,
                                    @Param("prefix") String prefix);

}
