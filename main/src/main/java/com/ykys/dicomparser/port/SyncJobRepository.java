package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.StudyUidBindResult;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.MessageUpdateResult;
import lombok.Value;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 检查级台账端口（代码设计 5.1/8.2/9.1）。写入语义分层：
 *
 * <p>领取与围栏——
 * 移动式领取 {@link #tryClaim}（expected != target，换令牌并转移状态）；
 * 同态接管 {@link #acquireLease}（工作段中途停靠态崩溃后租约过期重新领取，不改状态）；
 * 心跳 {@link #renewLease}（仅持有者可续期，0 行=已被接管，立即停写）——
 * 注意：主链路当前不续期（无调用），超 30min 租约的长作业仍能正确完成，
 * 依赖三个隐式前提（静态分析 F-08，多实例部署前必须先解决其一）：
 * ①部署契约单写者（跨进程无人竞争领取）②ExamExecutionGuard 同 JVM 防重
 * ③compareAndSetState 的 WHERE 只校验令牌不校验租约到期时间；
 * 归还 {@link #releaseLease}（观察未放行等场景提前释放，免等租约超时）。
 * 一切后续写入走带令牌 CAS：令牌不匹配即 CLAIM_LOST（fencing）。
 *
 * <p>转移——
 * {@link #compareAndSetState} 的 clearClaim 区分段内连续步骤（TRANSFERRING→STAGED，
 * 保持令牌）与段末交接（回 READY/PARSED、交注册队列、终态，清令牌让下段立即可领）。
 * 0 行结果绝不能笼统当"状态被并发修改"，见 {@link StateTransitionResult}。
 */
public interface SyncJobRepository {
    default SyncJobRepository forSource(String sourceId) {
        if (sourceId == null || sourceId.isEmpty()) return this;
        throw new UnsupportedOperationException("Source-scoped repository required");
    }


    /**
     * 可领取任务（最老优先 first_seen_at asc；仅租约空闲/过期的行）。
     * hospitalCode 为 null 表示跨院全局；按院调度时传院码逐院领取。
     */
    List<SyncJob> selectClaimable(String hospitalCode, List<SyncJobState> states, int limit);

    Optional<SyncJob> findById(Long id);

    /**
     * 移动式领取：原子换令牌 + 状态转移（合法移动边见 LedgerTransitionPolicy 类注释）。
     * 1 行 = 领取成功；0 行 = 状态已流转或租约仍被持有（调用方放弃本轮即可）。
     */
    Optional<ClaimReceipt> tryClaim(Long id, SyncJobState expectedState,
                                    SyncJobState targetState, Duration lease);

    /**
     * 同态接管：只换令牌不转移状态（OBSERVING/TRANSFERRING/STAGED/APPENDING/REGISTERING
     * 崩溃恢复，15 章）。仅当租约空闲/过期时成功——不抢活租约。
     */
    Optional<ClaimReceipt> acquireLease(Long id, SyncJobState parkedState, Duration lease);

    /** 租约心跳续期：仅令牌持有者可续；false = 已被接管，立即停写 */
    boolean renewLease(Long id, SyncJobState expectedState, String claimToken, Duration extension);

    /** 原地释放租约（状态不变）：观察未放行提前归还，免等租约超时 */
    boolean releaseLease(Long id, SyncJobState expectedState, String claimToken);

    /**
     * 调度可领性镜像（领取窗饿死根治批）：把退避/静默等待的下次可领时刻
     * 写回 sync_job.next_eligible_at（GREATEST 单调——只推晚不提前，
     * 退避与静默两约束取交），selectClaimable 在 SQL 层过滤等待行，
     * 退避集不再占据深取窗口。主键点更、无状态守卫（纯调度提示）；
     * 写失败由调用方（JobEligibilityMirror）全吞，内存门禁仍生效。
     */
    void markNextEligible(Long id, java.time.Instant eligibleAt);

    /** 镜像清除（成功/终态）：置 NULL=立即可领 */
    void clearNextEligibility(Long id);

    /**
     * 带令牌 CAS 转移（合法边由 LedgerTransitionPolicy 把关）。
     * clearClaim=true 时同笔清空令牌（段末交接）；目标 REGISTERED 时自动记 registered_at。
     */
    StateTransitionResult compareAndSetState(Long id, SyncJobState expectedState,
                                             SyncJobState targetState, String claimToken,
                                             String message, boolean clearClaim);

    /** 只改消息：内存同消息不发 UPDATE；0 行重查区分（沿用一期 null-safe 写法） */
    MessageUpdateResult updateMessageIfChanged(Long id, SyncJobState expectedState,
                                               String currentMessage, String message);

    /**
     * 终态复活（自动/人工共用通道）：回 OBSERVING、清零四计数、清 stable_since 与租约。
     * 状态守卫在 SQL（WHERE state=#{terminalState}）；同步事件由调用方写 sync_event(job.revived)。
     */
    boolean reviveTerminal(Long id, SyncJobState terminalState, String message);

    /** 首绑 Study UID：只允许原值为空时写入；已有不同 UID = 目录归属冲突证据（QUARANTINED 路径） */
    StudyUidBindResult bindStudyUid(Long id, String studyInstanceUid);

    // ==================== 发现层（v6 4.4，PR-V2；v6.1 分块）====================

    /** 按医院+检查目录点查（增量模式逐目录取台账行） */
    Optional<SyncJob> findByHospitalRoot(String hospitalCode, String remoteStudyRoot);

    /**
     * 按医院+检查目录集合批查（2026-09-28 扫描批查提速；同日外审 SIX-1 收口：
     * 配对判等归还 SQL）：返回 请求根拼写 → 台账行 的映射，键恒=调用方传入
     * 的请求拼写（即扫描拼写），与逐根调用 findByHospitalRoot 的点查时代口径
     * 一致——等值由列排序规则裁决（与 uk 同口径的 ci 语义，含大小写/重音/
     * 尾随空格等价类），多个请求键命中同一行时各自成键。未出现在返回 Map 的
     * 请求根 = 数据库无等值行（未知键），调用方按新目录处理。实现层为
     * 配对查询 + 实体批查两条分片语句（500/批），全未知块不发实体查询。
     */
    Map<String, SyncJob> findByHospitalRoots(String hospitalCode, Collection<String> remoteStudyRoots);

    /**
     * 已有台账行的检查目录全集（全状态，含终态——终态目录仍是已知对象，
     * 重发现由 diff 分类处理，不走未知键放行）。增量水位过滤用：
     * 不在集合内的目录 = 未知自然键，必须进 diff/upsert，不得被水位裁掉
     * （PR-V6a 不变量，代码设计 §21 #28）。
     * prefix 非空时只取该块前缀下的键（uk 前缀范围扫，v6.1 逐块取数）。
     */
    Set<String> selectKnownRoots(String hospitalCode, String prefix);

    /**
     * 锚定候选：DISCOVERED/OBSERVING 且 stable_since 为空的行（最老优先）。
     * 增量模式下尾部未命中的待稳目录也要锚定——锚点为 NULL 且每轮都不锚，
     * 静默窗口永不过期，检查饿死。
     */
    List<SyncJob> selectAnchoringCandidates(String hospitalCode, int limit);

    /**
     * 复核抽样（12 章，PR-V5）：REGISTERED 且 registered_at 落在回看窗口内的行
     * （最新优先）。lookback 由仓储时钟换算，窗口/上限受配置约束，
     * 保护 Oracle 与 360 的只读复核负载；只读，不领取不写行。
     */
    List<SyncJob> selectRegisteredForRecheck(String hospitalCode, Duration lookback, int limit);

    /**
     * 发现入账：新检查目录落 DISCOVERED 行，返回台账 id。
     * uk 幂等：同院并发扫描守卫之外万一撞 uk，回落返回既有行 id（当轮按已发现处理）。
     */
    Long insertDiscovered(String hospitalCode, String remoteStudyRoot);

    /**
     * 无主 CAS（发现层不持令牌的合法转移：REGISTERED→APPENDING 追加/清空/
     * 回归复位、QUARANTINED→APPENDING 登记面隔离新文件复活）：行上租约
     * 双空才动。false = 已流转或被领取，调用方放弃本轮，下轮扫描再判。
     */
    boolean compareAndSetStateUnclaimed(Long id, SyncJobState expectedState,
                                        SyncJobState targetState, String message);

    /** 静默窗口锚定：stable_since 为空才写本轮时间；已锚定不动（每轮刷新会永不过期饿死注册） */
    boolean anchorStableSince(Long id);

    /** 源端变化清锚点（下一轮无变化重新锚定）；false = 本来就没锚（无需清） */
    boolean markSourceChanged(Long id);

    // ==================== 判死/观察计数（v6 6.2，PR-V3）====================

    /**
     * 计数原子自增（令牌守卫）。返回自增后的值——单写者前提下即调用方
     * 内存快照值 + 1（持令牌期间只有本持有者写计数）；false = 令牌被接管，停写。
     */
    boolean incrementJobCounter(Long id, String claimToken, JobCounter counter);

    /** 计数清零（令牌守卫）：观察被相反证据中断时回零；false = 令牌被接管，停写 */
    boolean clearJobCounter(Long id, String claimToken, JobCounter counter);

    /**
     * 源删缺失观察整写（令牌守卫，2026-09-23 审 F2）：缺失集合指纹与计数绝对值
     * 同笔落库。observations 由调用方按指纹是否变化计算（同集=内存快照+1，异集=1
     * ——不跨集合继承）。false = 令牌被接管，停写。
     */
    boolean recordSourceMissingObservation(Long id, String claimToken,
                                           int observations, String fingerprint);

    // ==================== 检查级元数据（v6 4.7，PR-V4）====================

    /**
     * 发布事务内落检查级 DICOM 头（GENERALSTUDY 血缘）：令牌守卫；
     * NULL 字段不覆盖既有值（追加轮只补不改、重跑幂等）。
     * false = 令牌被接管，调用方按 fencing 整体回滚。
     */
    boolean updateStudyMetadata(Long id, String claimToken,
                                com.ykys.dicomparser.domain.model.ParsedStudyMetadata study);

    // ==================== 验证备注（v6 12 章，PR-V4）====================

    /**
     * 验证失败备注落 sync_job.verify_remark（REGISTERED 守卫：任务已人工
     * 流转则 0 行不覆盖；自家前缀守卫：列内已有非自家备注则 0 行礼让，
     * 与 {@link #clearVerifyRemarkIfPrefixed} 的 LIKE 守卫对称——人工信息
     * 两侧都不碰，失败事实仍有事件/告警兜底）。内存同值不发 UPDATE
     * （写放大防护），语义对齐 {@link #updateMessageIfChanged}。
     */
    MessageUpdateResult updateVerifyRemarkIfChanged(Long id, SyncJobState expectedState,
                                                    String currentRemark, String prefix, String remark);

    /** 复核通过自愈：仅当现有备注带自家前缀时才清除（LIKE 守卫，防误清人工备注） */
    boolean clearVerifyRemarkIfPrefixed(Long id, String prefix);

    /**
     * 台账状态截面（切换水印 W2）：单院 14 态 → 行数 + 最老 first_seen_at。
     * 只读，GROUP BY 聚合，切换工具与巡检共用。
     */
    List<StateCountSnapshot> selectStateCounts(String hospitalCode);

    /** 台账锚点（切换水印 W1）：单院 max(id) 与 max(registered_at)；空院返回 null */
    JobAnchor selectMaxAnchor(String hospitalCode);

    /**
     * 在途核对抽样（切换水印 W3）：REGISTERING 且已绑定 Study UID 的行
     * （最老优先，limit 受控）——逐行对 Oracle 查已提交与否，
     * 非空 = 已提交但台账未 REGISTERED（D04 崩溃恢复候选）。
     */
    List<SyncJob> selectRegisteringForReconciliation(String hospitalCode, int limit);

    // ==================== 吞吐计数（断供看门狗，2026-09）====================

    /**
     * 窗口内新入账检查目录数（first_seen_at 口径，断供看门狗发现地板）：
     * 医院停推或 FTP 整体死亡时该值趋零。只读计数，窗口由仓储时钟换算
     * （与 first_seen_at 同源，应用钟漂移不改变口径）。
     */
    long countDiscoveredSince(String hospitalCode, Duration window);

    /**
     * 窗口内注册完成检查数（registered_at 口径，断供看门狗注册地板）：
     * 我方链停摆（下载/注册段故障）时该值趋零而发现计数正常。只读计数。
     */
    long countRegisteredSince(String hospitalCode, Duration window);

    @Value
    class ClaimReceipt {

        String claimToken;

        LocalDateTime claimExpiresAt;
    }

    /** 状态 → 计数与最老入账时间（selectStateCounts 行形态） */
    @Value
    class StateCountSnapshot {

        String state;

        long count;

        LocalDateTime oldestFirstSeenAt;
    }

    /** 单院台账锚点（selectMaxAnchor 行形态） */
    @Value
    class JobAnchor {

        Long maxJobId;

        LocalDateTime maxRegisteredAt;
    }
}
