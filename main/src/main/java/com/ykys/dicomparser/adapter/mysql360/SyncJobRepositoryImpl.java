package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.StudyUidBindResult;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.MessageUpdateResult;
import com.ykys.dicomparser.domain.policy.LedgerTransitionPolicy;
import com.ykys.dicomparser.dto.SyncJobAnchorDTO;
import com.ykys.dicomparser.dto.SyncJobRootPairDTO;
import com.ykys.dicomparser.dto.SyncJobStateCountDTO;
import com.ykys.dicomparser.dto.SyncJobStateDTO;
import com.ykys.dicomparser.mapper.SyncJobMapper;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 台账 360 数据源实现（数据源路由由 SyncJobMapper 上的 @DS("360") 承担）。
 * 围栏语义：一切领取先过 LedgerTransitionPolicy/停靠态校验；
 * CAS 0 行必须重查 selectState 分类，不得笼统判"状态被并发修改"。
 */
@Component
public class SyncJobRepositoryImpl implements SyncJobRepository {

    private final SyncJobMapper mapper;
    private String sourceId = "";
    private boolean sourceScoped;

    @Override
    public SyncJobRepository forSource(String id) {
        SyncJobRepositoryImpl scoped = new SyncJobRepositoryImpl(mapper, transitionPolicy, clock);
        scoped.sourceId = id == null ? "" : id;
        scoped.sourceScoped = true;
        return scoped;
    }

    private final LedgerTransitionPolicy transitionPolicy;
    private final Clock clock;

    public SyncJobRepositoryImpl(SyncJobMapper mapper,
                                 LedgerTransitionPolicy transitionPolicy,
                                 Clock clock) {
        this.mapper = mapper;
        this.transitionPolicy = transitionPolicy;
        this.clock = clock;
    }

    @Override
    public List<SyncJob> selectClaimable(String hospitalCode, List<SyncJobState> states,
                                         int limit) {
        if (states == null || states.isEmpty()) {
            throw new ContractViolationException("selectClaimable 需要非空状态集");
        }
        if (sourceScoped) return mapper.selectClaimableForSource(hospitalCode,
                states.stream().map(SyncJobState::name).collect(Collectors.toList()), limit, sourceId);
        return mapper.selectClaimable(hospitalCode,
                states.stream().map(SyncJobState::name).collect(Collectors.toList()), limit);
    }

    @Override
    public Optional<SyncJob> findById(Long id) {
        return Optional.ofNullable(mapper.selectById(id));
    }

    @Override
    public Optional<ClaimReceipt> tryClaim(Long id, SyncJobState expectedState,
                                           SyncJobState targetState, Duration lease) {
        if (expectedState == targetState) {
            throw new ContractViolationException(
                    "tryClaim 必须是状态转移，同态接管请用 acquireLease: " + targetState);
        }
        transitionPolicy.assertLegal(expectedState, targetState);
        ClaimReceipt receipt = newReceipt(lease);
        int rows = mapper.tryClaim(id, expectedState.name(), targetState.name(),
                receipt.getClaimToken(), receipt.getClaimExpiresAt());
        return rows == 1 ? Optional.of(receipt) : Optional.empty();
    }

    @Override
    public Optional<ClaimReceipt> acquireLease(Long id, SyncJobState parkedState, Duration lease) {
        if (parkedState == null || !parkedState.isParkedWorkState()) {
            throw new ContractViolationException(
                    "acquireLease 只适用于工作段停靠态（OBSERVING/TRANSFERRING/STAGED/APPENDING/REGISTERING）: "
                            + parkedState);
        }
        ClaimReceipt receipt = newReceipt(lease);
        int rows = mapper.acquireLease(id, parkedState.name(),
                receipt.getClaimToken(), receipt.getClaimExpiresAt());
        return rows == 1 ? Optional.of(receipt) : Optional.empty();
    }

    @Override
    public boolean renewLease(Long id, SyncJobState expectedState,
                              String claimToken, Duration extension) {
        if (claimToken == null || claimToken.isEmpty()) {
            throw new ContractViolationException("renewLease 需要持有中的令牌");
        }
        return mapper.renewLease(id, expectedState.name(), claimToken,
                now().plus(extension)) == 1;
    }

    @Override
    public boolean releaseLease(Long id, SyncJobState expectedState, String claimToken) {
        return mapper.releaseLease(id, expectedState.name(), claimToken) == 1;
    }

    @Override
    public void markNextEligible(Long id, Instant eligibleAt) {
        if (id == null || eligibleAt == null) {
            return;
        }
        mapper.markNextEligible(id, LocalDateTime.ofInstant(eligibleAt, clock.getZone()));
    }

    @Override
    public void clearNextEligibility(Long id) {
        if (id == null) {
            return;
        }
        mapper.clearNextEligible(id);
    }

    @Override
    public StateTransitionResult compareAndSetState(Long id, SyncJobState expectedState,
                                                    SyncJobState targetState, String claimToken,
                                                    String message, boolean clearClaim) {
        if (expectedState == targetState) {
            throw new ContractViolationException(
                    "compareAndSetState 的目标状态必须与期望状态不同: " + targetState);
        }
        transitionPolicy.assertLegal(expectedState, targetState);
        int rows = mapper.compareAndSetState(id, expectedState.name(), targetState.name(),
                claimToken, normalize(message), clearClaim);
        if (rows == 1) {
            return StateTransitionResult.SUCCEEDED;
        }
        return classifyZeroRows(id, expectedState, targetState);
    }

    @Override
    public MessageUpdateResult updateMessageIfChanged(Long id, SyncJobState expectedState,
                                                      String currentMessage, String message) {
        String normalized = normalize(message);
        // 查询任务时已取得的当前消息先做内存比较：相同不发送 UPDATE（写放大防护）
        if (Objects.equals(normalize(currentMessage), normalized)) {
            return MessageUpdateResult.ALREADY_SAME;
        }
        int rows = mapper.updateMessageIfChanged(id, expectedState.name(), normalized);
        if (rows == 1) {
            return MessageUpdateResult.UPDATED;
        }
        // 0 行：必须重查区分，不得笼统记成状态被并发修改
        SyncJobStateDTO state = mapper.selectState(id);
        if (state == null || state.getState() == null) {
            return MessageUpdateResult.STATUS_CHANGED;
        }
        SyncJobState current = SyncJobState.parse(state.getState());
        if (current != expectedState) {
            return MessageUpdateResult.STATUS_CHANGED;
        }
        SyncJob job = mapper.selectById(id);
        if (job != null && Objects.equals(normalize(job.getMessage()), normalized)) {
            return MessageUpdateResult.ALREADY_SAME;
        }
        return MessageUpdateResult.UPDATE_NOT_APPLIED;
    }

    @Override
    public boolean reviveTerminal(Long id, SyncJobState terminalState, String message) {
        if (terminalState == null || !terminalState.isTerminal()) {
            throw new ContractViolationException("reviveTerminal 只适用于终态: " + terminalState);
        }
        return mapper.reviveTerminal(id, terminalState.name(), normalize(message)) == 1;
    }

    @Override
    public StudyUidBindResult bindStudyUid(Long id, String studyInstanceUid) {
        if (studyInstanceUid == null || studyInstanceUid.trim().isEmpty()) {
            throw new ContractViolationException("bindStudyUid 不接受空 Study UID");
        }
        int rows;
        try {
            rows = mapper.bindStudyUidIfAbsent(id, studyInstanceUid);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            // uk_hospital_study_uid：同院另一目录已绑同 UID，数据库级原子裁决（§21 #26）。
            // 接父类而非 DuplicateKeyException：MySQL 1062 经 SQLExceptionSubclassTranslator
            // 翻译时只到父类（D15-0002 实测形态漂移，只接子类会让冲突异常逃逸成
            // "处理异常"热循环）。该语句仅写 study_instance_uid 一列，表上唯一含该列的
            // 约束就是 uk_hospital_study_uid，接父类不会误吞其他语义。
            return StudyUidBindResult.CROSS_JOB_CONFLICT;
        }
        if (rows == 1) {
            return StudyUidBindResult.BOUND;
        }
        String existing = mapper.selectStudyUid(id);
        if (existing == null && !rowExists(id)) {
            return StudyUidBindResult.NOT_FOUND;
        }
        return Objects.equals(existing, studyInstanceUid)
                ? StudyUidBindResult.ALREADY_PRESENT
                : StudyUidBindResult.CONFLICT;
    }

    @Override
    public Optional<SyncJob> findByHospitalRoot(String hospitalCode, String remoteStudyRoot) {
        return Optional.ofNullable((sourceId.isEmpty()
                ? mapper.selectByHospitalRoot(hospitalCode, remoteStudyRoot)
                : mapper.selectByHospitalRootForSource(hospitalCode, remoteStudyRoot, sourceId)));
    }

    /** 单条 IN 分片上限：500 与 selectClaimable 深取上限同量级，IN 列表不超长 */
    private static final int ROOT_BATCH_SIZE = 500;

    /**
     * 请求根 → 台账行 配对装载（外审 SIX-1 收口）：配对查询（selectRootJobPairs，
     * 每请求根一条点查形态等值查询 UNION ALL 融合）在 SQL 侧完成判等并回显
     * 请求拼写，实体批查（selectByHospitalRoots）按 id 桥接——Map 键恒=请求
     * 拼写，与点查时代逐根 findByHospitalRoot 口径一致（ci 等价类全口径）；
     * 多个请求键命中同一行各自成键；配对空（全未知块）不发实体查询。
     */
    @Override
    public Map<String, SyncJob> findByHospitalRoots(String hospitalCode,
                                                    java.util.Collection<String> remoteStudyRoots) {
        Map<String, SyncJob> byRequestedRoot = new LinkedHashMap<String, SyncJob>();
        if (remoteStudyRoots == null || remoteStudyRoots.isEmpty()) {
            return byRequestedRoot;
        }
        List<String> roots = new ArrayList<>(remoteStudyRoots);
        for (int from = 0; from < roots.size(); from += ROOT_BATCH_SIZE) {
            List<String> chunk = roots.subList(from,
                    Math.min(from + ROOT_BATCH_SIZE, roots.size()));
            List<SyncJobRootPairDTO> pairs = (sourceId.isEmpty()
                ? mapper.selectRootJobPairs(hospitalCode, chunk)
                : mapper.selectRootJobPairsForSource(hospitalCode, chunk, sourceId));
            if (pairs.isEmpty()) {
                continue;
            }
            Map<Long, SyncJob> byId = new HashMap<Long, SyncJob>();
            for (SyncJob job : (sourceId.isEmpty()
                ? mapper.selectByHospitalRoots(hospitalCode, chunk)
                : mapper.selectByHospitalRootsForSource(hospitalCode, chunk, sourceId))) {
                byId.put(job.getId(), job);
            }
            for (SyncJobRootPairDTO pair : pairs) {
                SyncJob job = byId.get(pair.getJobId());
                if (job != null) {
                    byRequestedRoot.put(pair.getRequestedRoot(), job);
                }
            }
        }
        return byRequestedRoot;
    }

    @Override
    public java.util.Set<String> selectKnownRoots(String hospitalCode, String prefix) {
        return new java.util.HashSet<>(
                (sourceId.isEmpty()
                ? mapper.selectKnownRoots(hospitalCode, escapeLikePrefix(prefix))
                : mapper.selectKnownRootsForSource(hospitalCode, escapeLikePrefix(prefix), sourceId)));
    }

    /**
     * LIKE 前缀转义（配合 mapper 侧 escape '\\'）：块路径含 %/_ 字面量时
     * （如 xxx11 锚段 20241111_1）未转义会按通配符误匹配——已知键集偏多的
     * 方向会把未知目录当已知，绕过"未知目录整目录放行"的防漏不变量
     */
    private static String escapeLikePrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return prefix;
        }
        StringBuilder sb = new StringBuilder(prefix.length() + 8);
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (c == '%' || c == '_' || c == '\\') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    @Override
    public List<SyncJob> selectAnchoringCandidates(String hospitalCode, int limit) {
        return (sourceId.isEmpty()
                ? mapper.selectAnchoringCandidates(hospitalCode, limit)
                : mapper.selectAnchoringCandidatesForSource(hospitalCode, limit, sourceId));
    }

    @Override
    public List<SyncJob> selectRegisteredForRecheck(String hospitalCode, Duration lookback, int limit) {
        // since 用仓储时钟（与 registered_at 同由库侧 NOW(3) 体系写入），应用钟漂移不改变窗口口径
        return mapper.selectRegisteredForRecheck(hospitalCode,
                now().minus(lookback), Math.max(1, limit));
    }

    @Override
    public List<StateCountSnapshot> selectStateCounts(String hospitalCode) {
        List<StateCountSnapshot> snapshots = new ArrayList<StateCountSnapshot>();
        for (SyncJobStateCountDTO row : mapper.selectStateCounts(hospitalCode)) {
            snapshots.add(new StateCountSnapshot(row.getState(),
                    row.getCnt() == null ? 0L : row.getCnt(), row.getOldestFirstSeenAt()));
        }
        return snapshots;
    }

    @Override
    public JobAnchor selectMaxAnchor(String hospitalCode) {
        SyncJobAnchorDTO row = mapper.selectMaxAnchor(hospitalCode);
        return row == null ? null
                : new JobAnchor(row.getMaxJobId(), row.getMaxRegisteredAt());
    }

    @Override
    public List<SyncJob> selectRegisteringForReconciliation(String hospitalCode, int limit) {
        return mapper.selectRegisteringForReconciliation(hospitalCode, Math.max(1, limit));
    }

    @Override
    public long countDiscoveredSince(String hospitalCode, Duration window) {
        // since 用仓储时钟（first_seen_at 由发现层以同时钟写入），口径与 recheck 一致
        return mapper.countDiscoveredSince(hospitalCode, now().minus(window));
    }

    @Override
    public long countRegisteredSince(String hospitalCode, Duration window) {
        return mapper.countRegisteredSince(hospitalCode, now().minus(window));
    }

    @Override
    public Long insertDiscovered(String hospitalCode, String remoteStudyRoot) {
        SyncJob job = new SyncJob();
        job.setHospitalCode(hospitalCode);
        job.setSourceId(sourceId);
        job.setRemoteStudyRoot(remoteStudyRoot);
        try {
            mapper.insertDiscovered(job);
            return job.getId();
        } catch (org.springframework.dao.DataIntegrityViolationException race) {
            // 同院单扫描者守卫之外的兜底：目录已在账，当轮按已发现处理。
            // 接父类而非 DuplicateKeyException：1062 存在只翻到父类的形态
            //（D15-0002 实证），只接子类会让竞态兜底失效。回查区分语义：
            // 查得到=race 落账；查不到=其他完整性违例（如路径超长），原样抛出。
            Long existing = (sourceId.isEmpty()
                ? mapper.selectIdByHospitalRoot(hospitalCode, remoteStudyRoot)
                : mapper.selectIdByHospitalRootForSource(hospitalCode, remoteStudyRoot, sourceId));
            if (existing != null) {
                return existing;
            }
            throw race;
        }
    }

    @Override
    public boolean compareAndSetStateUnclaimed(Long id, SyncJobState expectedState,
                                               SyncJobState targetState, String message) {
        if (expectedState == targetState) {
            throw new ContractViolationException(
                    "compareAndSetStateUnclaimed 的目标状态必须与期望状态不同: " + targetState);
        }
        transitionPolicy.assertLegal(expectedState, targetState);
        return mapper.compareAndSetStateUnclaimed(id, expectedState.name(),
                targetState.name(), normalize(message)) == 1;
    }

    @Override
    public boolean anchorStableSince(Long id) {
        return mapper.anchorStableSince(id) == 1;
    }

    @Override
    public boolean markSourceChanged(Long id) {
        return mapper.markSourceChanged(id) == 1;
    }

    @Override
    public boolean incrementJobCounter(Long id, String claimToken, JobCounter counter) {
        requireClaimToken(claimToken);
        return mapper.incrementJobCounter(id, claimToken, counter) == 1;
    }

    @Override
    public boolean clearJobCounter(Long id, String claimToken, JobCounter counter) {
        requireClaimToken(claimToken);
        return mapper.clearJobCounter(id, claimToken, counter) == 1;
    }

    @Override
    public boolean recordSourceMissingObservation(Long id, String claimToken,
                                                  int observations, String fingerprint) {
        requireClaimToken(claimToken);
        return mapper.recordSourceMissingObservation(id, claimToken, observations, fingerprint) == 1;
    }

    @Override
    public boolean updateStudyMetadata(Long id, String claimToken,
                                       com.ykys.dicomparser.domain.model.ParsedStudyMetadata study) {
        requireClaimToken(claimToken);
        if (study == null) {
            return true; // 无检查级载荷（纯附件批）：不算失败，事务照常推进
        }
        return mapper.updateStudyMetadata(id, claimToken, study) == 1;
    }

    @Override
    public MessageUpdateResult updateVerifyRemarkIfChanged(Long id, SyncJobState expectedState,
                                                           String currentRemark, String prefix,
                                                           String remark) {
        String normalized = normalize(remark);
        // 快照同值先做内存比较：相同不发 UPDATE（写放大防护）
        if (Objects.equals(normalize(currentRemark), normalized)) {
            return MessageUpdateResult.ALREADY_SAME;
        }
        int rows = mapper.updateVerifyRemarkIfChanged(id, expectedState.name(), prefix, normalized);
        if (rows == 1) {
            return MessageUpdateResult.UPDATED;
        }
        SyncJob job = mapper.selectById(id);
        if (job == null || job.stateEnum() != expectedState) {
            return MessageUpdateResult.STATUS_CHANGED;
        }
        return Objects.equals(normalize(job.getVerifyRemark()), normalized)
                ? MessageUpdateResult.ALREADY_SAME
                : MessageUpdateResult.UPDATE_NOT_APPLIED;
    }

    @Override
    public boolean clearVerifyRemarkIfPrefixed(Long id, String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            throw new ContractViolationException("清除验证备注需要前缀守卫");
        }
        return mapper.clearVerifyRemarkIfPrefixed(id, prefix) == 1;
    }

    private void requireClaimToken(String claimToken) {
        if (claimToken == null || claimToken.isEmpty()) {
            throw new ContractViolationException("计数写入需要持有中的令牌");
        }
    }

    /** CAS 0 行分类：当前状态=目标→幂等命中；=期望→令牌被接管；其他→已流转 */
    private StateTransitionResult classifyZeroRows(Long id, SyncJobState expectedState,
                                                   SyncJobState targetState) {
        SyncJobStateDTO state = mapper.selectState(id);
        if (state == null || state.getState() == null) {
            return StateTransitionResult.NOT_FOUND;
        }
        SyncJobState current = SyncJobState.parse(state.getState());
        if (current == targetState) {
            return StateTransitionResult.ALREADY_SAME;
        }
        if (current == expectedState) {
            return StateTransitionResult.CLAIM_LOST;
        }
        return StateTransitionResult.STATUS_CHANGED;
    }

    private boolean rowExists(Long id) {
        return mapper.selectState(id) != null;
    }

    private ClaimReceipt newReceipt(Duration lease) {
        LocalDateTime expiresAt = now().plus(lease);
        return new ClaimReceipt(UUID.randomUUID().toString(), expiresAt);
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    private static String normalize(String message) {
        return message == null ? "" : message.trim();
    }
}
