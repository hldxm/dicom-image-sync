package com.ykys.dicomparser.application;

import com.ykys.dicomparser.application.support.Image360RecordAssembler;
import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.ClaimLostException;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.FilePublicationPlan;
import com.ykys.dicomparser.domain.model.FilePublicationResult;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.ImageLookupResult;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.ParsedStudyMetadata;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.UkClaimRecord;
import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import com.ykys.dicomparser.port.UkClaimLedgerRepository;
import com.baomidou.dynamic.datasource.annotation.DS;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * image360 安全幂等发布（代码设计 6.9 / 18.5）。
 *
 * <p>不可交换顺序的固化：preflightStableBatch 只接受发布计划（文件移动前），
 * publishStableBatch 只接受发布结果（文件已创建/复用后）——类型系统保证
 * “暂存处理 → 第二次扫描 → 文件发布 → image360 → 状态 2”不可乱序调用。
 *
 * <p>publishStableBatch 在同一 360 本地事务内执行 image360 upsert、发布后集合校验、
 * 检查级/Series 级元数据落台账（4.7 Oracle 血缘）与台账 CAS（SyncJobRepository
 * 同属 360 数据源）：主链 STAGED-PARSED、追加链 APPENDING-REGISTERING（带令牌，
 * 段末交接清令牌）；CAS 未命中抛 ClaimLostException 整体回滚，杜绝
 * “台账未转 PARSED 但成功元数据已提交”。主链路没有任何 DELETE。
 *
 * <p>类级 @DS("360") 是事务正确性的一部分，不只是路由：@Transactional 先在
 * 默认数据源（master/Oracle）上绑定事务连接，事务内 mapper 层的 @DS 无法再切换，
 * 事务边界必须自带数据源声明（范式同 OracleRegistrationTransaction 的 @DS("master")）。
 * 由 TransactionalDatasourceContractTest 守卫。
 */
@DS("360")
@Service
public class Image360PublishService {

    private static final Logger log = LoggerFactory.getLogger(Image360PublishService.class);

    /** uk 认领跳过的工件终局类（v3.67 uk 批）：认领文件标 FAILED+本类，
     *  countPending 不再计入（防无限 APPENDING）；注册计划工厂的 no-op
     *  完成判定（RegistrationPlanFactory）引用同一常量做指纹，复活 SQL
     *  按 error_class 圈定。改动须同步两处。 */
    public static final String UK_CLAIMED_ERROR_CLASS = "UK_CLAIMED";

    @org.springframework.beans.factory.annotation.Autowired
    private com.ykys.dicomparser.application.download.MultiSourceIdentityService multiSourceIdentity;

    /** 共享目录归因（allow-shared-study-directories 关联目录的成功行放行）；
     *  单测直构不注入时为 null＝无关联目录，行为回落纯前缀归因 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.ykys.dicomparser.application.download.SharedStudyDirectoryService sharedStudyDirectories;

    private final Image360Repository repository;
    private final SyncJobRepository jobRepository;
    private final SyncSeriesRepository seriesRepository;
    private final Image360RecordAssembler assembler;
    private final SyncArtifactRepository artifactRepository;
    private final UkClaimLedgerRepository ukClaimLedger;

    public Image360PublishService(Image360Repository repository,
                                  SyncJobRepository jobRepository,
                                  SyncSeriesRepository seriesRepository,
                                  Image360RecordAssembler assembler,
                                  SyncArtifactRepository artifactRepository,
                                  UkClaimLedgerRepository ukClaimLedger) {
        this.repository = repository;
        this.jobRepository = jobRepository;
        this.seriesRepository = seriesRepository;
        this.assembler = assembler;
        this.artifactRepository = artifactRepository;
        this.ukClaimLedger = ukClaimLedger;
    }

    /**
     * 6.9 只读预检（文件移动前）：确认 image360 作用域没有历史多条或归属冲突。
     * 只报告，不修复、不插入——减少“已发布但未被新记录引用”的文件。
     */
    public void preflightStableBatch(SyncJob job, HospitalProfile profile,
                                     BatchSnapshot snapshot, FilePublicationPlan plan) {
        OracleWriteTransform keepOldDcm = OracleWriteTransform.from(profile);
        for (StagedFileResult staged : requiredStaged(plan)) {
            Image360Record expected = assembler.toSuccessRecord(staged, profile);
            ImageLookupResult found = repository.findScoped(expected.businessKey());
            if (found.bothEmpty()) {
                continue;
            }
            if (!isAttachment(staged) && findCompatibleUkClaim(expected, found) != null) {
                continue;
            }
            assertSingleConsistentRow(expected, found, isAttachment(staged), keepOldDcm, "preflight");
        }
    }

    /**
     * 6.9 批次发布事务（v6）：upsert 全部成功记录 → 发布后集合校验 → 台账 CAS。
     * 主链 STAGED→PARSED、追加链 APPENDING→REGISTERING（同一条原边），
     * 段末交接清令牌；CAS 未命中抛 ClaimLostException 整体回滚。
     * 已发布文件不回滚，下一轮按 SHA-256 复用。
     */
    @Transactional(rollbackFor = Exception.class)
    public void publishStableBatch(SyncJob job, HospitalProfile profile,
                                   BatchSnapshot snapshot, FilePublicationPlan plan,
                                   FilePublicationResult publication) {
        correlatePlanWithPublication(plan, publication);
        OracleWriteTransform keepOldDcm = OracleWriteTransform.from(profile);
        List<String> ukClaimedEndpointPaths = new ArrayList<String>();
        List<UkClaimRecord> ukClaims = new ArrayList<UkClaimRecord>();
        Set<String> claimedKeys = new HashSet<String>();
        for (StagedFileResult staged : requiredStaged(plan)) {
            Image360Record expected = assembler.toSuccessRecord(staged, profile);
            UkClaimOutcome outcome = upsertWithoutDelete(expected, isAttachment(staged), keepOldDcm);
            if (outcome.claimed) {
                claimedKeys.add(rowKey(expected));
                ukClaimedEndpointPaths.add(staged.getSource().getKey().getRemoteRelativePath());
                ukClaims.add(new UkClaimRecord(job.getId(), expected.getDocumentPath(),
                        expected.getSopInstanceUid(), truncateRef(outcome.opponentRef)));
            }
        }
        verifyPublishedSet(job, profile, snapshot, plan, claimedKeys);
        markUkClaimedArtifacts(job, profile, ukClaimedEndpointPaths);
        // 认领台账（v3.68 uk 认领证据批）：与工件 FAILED+UK_CLAIMED 同事务
        // 落库——no-op 出口按 SOP 验证 Oracle 对手资产在场、验证面按认领
        // 口径核对，两类读者拿到与工件指纹原子一致的映射
        ukClaimLedger.insertClaims(ukClaims);
        persistExamLineage(job, plan);
        // 身份机器活跃的院补记副本行（含退役最后一个附加来源后仍已建立身份的
        // 院，2026-10-08 外审 R3）；服务未注入=手工构造测试形态
        if (multiSourceIdentity != null && multiSourceIdentity.lineageActive(profile)) {
            multiSourceIdentity.completeReplicas(job, profile, requiredStaged(plan));
        }
        // 成功轮清零（PR-V6e，测试集 D01/D02）：清零点=发布事务内、段末交接 CAS 之前。
        // 必须在全部冲突检测（plan/preflight/发布后集合校验）之后——放批处理干净处
        // 会被同轮冲突先清后计抵消（0↔1 振荡，阈值终局永不触发）；必须在交接 CAS
        // 之前——CAS 清令牌（库+内存）后计数写入的令牌守卫不再成立，每作业成功轮
        // 必抛一次 ContractViolation（测试集 B03-0026）。与事务同进退：CAS 未命中
        // 整体回滚时清零一并回滚，失败计数不丢。
        if (!jobRepository.clearJobCounter(job.getId(), job.getClaimToken(),
                JobCounter.PARSE_FAILURE)) {
            throw new ClaimLostException(StateTransitionResult.CLAIM_LOST,
                    "job=" + job.getId() + " 成功轮清零令牌被接管");
        }
        SyncJobState current = job.stateEnum();
        SyncJobState target = current == SyncJobState.APPENDING
                ? SyncJobState.REGISTERING : SyncJobState.PARSED;
        StateTransitionResult result = jobRepository.compareAndSetState(
                job.getId(), current, target, job.getClaimToken(),
                target.chineseLabel(), true);
        if (result != StateTransitionResult.SUCCEEDED
                && result != StateTransitionResult.ALREADY_SAME) {
            throw new ClaimLostException(result,
                    "job=" + job.getId() + " " + current + "-" + target);
        }
        job.setState(target.name());
        job.setClaimToken(null);
        job.setClaimExpiresAt(null);
    }

    /**
     * 4.7 Oracle 血缘持久化（v6）：发布事务内把解析提取的 DICOM 头落台账——
     * 检查级 11 列进 sync_job（令牌守卫，NULL 不覆盖），Series 级行进 sync_series
     * （只补不改）。注册计划工厂此后只读台账，不回读文件、不依赖 DWD。
     * 同检查字段冲突（双方非空且不同）按首见保留 WARN 观测（2026-09-28
     * QUAR 裁决批旧链对齐——原抛 DataConflictException 整批回滚）；
     * 令牌被接管抛 ClaimLostException 整体回滚。必须先于段末 CAS 执行——
     * CAS 清令牌后本写入的令牌守卫永远不再成立。
     */
    private void persistExamLineage(SyncJob job, FilePublicationPlan plan) {
        ParsedStudyMetadata aggregate = null;
        Map<String, ParsedSeriesMetadata> seriesByUid =
                new TreeMap<String, ParsedSeriesMetadata>();
        for (StagedFileResult staged : requiredStaged(plan)) {
            if (staged.getStudyTags() != null) {
                aggregate = aggregate == null
                        ? staged.getStudyTags() : aggregate.absorb(staged.getStudyTags());
            }
            ParsedSeriesMetadata attributed = staged.getAttributedSeries();
            if (attributed != null
                    && !seriesByUid.containsKey(attributed.getSeriesInstanceUid())) {
                seriesByUid.put(attributed.getSeriesInstanceUid(), attributed);
            }
        }
        ParsedStudyMetadata payload = aggregate != null && aggregate.isBlank() ? null : aggregate;
        if (!jobRepository.updateStudyMetadata(job.getId(), job.getClaimToken(), payload)) {
            throw new ClaimLostException(StateTransitionResult.CLAIM_LOST,
                    "job=" + job.getId() + " 检查级元数据写入令牌被接管");
        }
        seriesRepository.upsertBatch(job.getId(), new ArrayList<>(seriesByUid.values()));
    }

    private UkClaimOutcome upsertWithoutDelete(Image360Record expected, boolean expectedAttachment,
                                        OracleWriteTransform keepOldDcm) {
        try {
            ImageLookupResult found = repository.findScoped(expected.businessKey());
            Image360Record claim = expectedAttachment || found.bothEmpty()
                    ? null : findCompatibleUkClaim(expected, found);
            if (claim != null) {
                log.warn("image360 同 SOP 旧成功行认领复用: {}", scoped(expected));
                return new UkClaimOutcome(true, claim.getSourceDocumentPath());
            }
            upsertScopedRow(expected, expectedAttachment, keepOldDcm, found);
            return UkClaimOutcome.NONE;
        } catch (DataIntegrityViolationException e) {
            if (!isDuplicateKey(e)) {
                throw e; // 非重复键完整性违例不冒充冲突，原样上抛走兜底
            }
            Image360Record claimRow = findCompatibleUkClaim(expected,
                    repository.findScoped(expected.businessKey()));
            if (claimRow != null) {
                log.warn("image360 uk 认领跳过（同 SOP 已在其它路径注册成功）: {} 对手行路径={}",
                        scoped(expected),
                        claimRow.getSourceDocumentPath() == null
                                ? "(对手行无来源路径)" : claimRow.getSourceDocumentPath());
                return new UkClaimOutcome(true, claimRow.getSourceDocumentPath());
            }
            throw new DataConflictException("image360 唯一索引冲突（同 SOP 已在其它路径或同键并发写入）: "
                    + scoped(expected) + "；数据库: " + shortDbMessage(e));
        }
    }

    /**
     * uk 认领结果（v3.69 外审 R4）：认领布尔与对手锚元数据分离——对手行
     * sourceDocumentPath 可空是合法形态（历史行），claimed=true 时工件终局
     * 化与台账落库照常，opponentRef 仅作 WARN/台账留痕（列可空）。
     */
    private static final class UkClaimOutcome {
        final boolean claimed;
        final String opponentRef;
        static final UkClaimOutcome NONE = new UkClaimOutcome(false, null);
        UkClaimOutcome(boolean claimed, String opponentRef) {
            this.claimed = claimed;
            this.opponentRef = opponentRef;
        }
    }

    /** 认领台账对手锚列宽（sync_uk_claim.opponent_ref VARCHAR(160)） */
    private static String truncateRef(String ref) {
        if (ref == null) {
            return null;
        }
        return ref.length() > 160 ? ref.substring(0, 157) + "..." : ref;
    }

    /**
     * uk 认领对手行反查（v3.67 uk 批）：域内按 SOP 点查（idx_uid 命中），
     * 恰 1 行且为成功行＝可认领（影像已在他检查名下、数据在库）；
     * 失败行（残骸非资产）、多行（防御）、查空（跨域撞，xxx5 四码同域
     * 之外的形态）一律不认。附件 sop 恒空天然不进此路；sop 判空必须在
     * 调用前（port 实现对空 sop 抛 ContractViolation）。
     */
    private Image360Record findUkClaimRow(Image360Record expected) {
        if (expected.getSopInstanceUid() == null
                || expected.getSopInstanceUid().trim().isEmpty()) {
            return null;
        }
        List<Image360Record> rows = repository.findByDomainAndSop(
                expected.businessKey().getDomainId(), expected.getSopInstanceUid());
        if (rows.size() != 1) {
            return null;
        }
        Image360Record row = rows.get(0);
        return row.isSuccessRow()
                && Objects.equals(expected.getDomainId(), row.getDomainId())
                && Objects.equals(expected.getSopInstanceUid(), row.getSopInstanceUid()) ? row : null;
    }

    /**
     * 两种认领入口统一：同 Series 的旧成功行可先被作用域查询找到；新路径也可能
     * 留有无 SOP 的失败残骸。只认域内唯一、异路径的同 SOP 成功行，残骸必须仍是
     * 本来源同一物理文件的可吸收失败行。预检、写入和提交前复核共用此判据。
     */
    private Image360Record findCompatibleUkClaim(Image360Record expected, ImageLookupResult found) {
        List<Image360Record> scopedRows = found.distinctRows();
        if (scopedRows.size() == 1 && scopedRows.get(0).identityEquals(expected)
                && scopedRows.get(0).isSuccessRow()) return null;
        Image360Record claim = findUkClaimRow(expected);
        if (claim == null || (Objects.equals(claim.getDocumentPath(), expected.getDocumentPath())
                && Objects.equals(claim.getDocumentName(), expected.getDocumentName()))) return null;
        int remnants = 0;
        for (Image360Record row : scopedRows) {
            if (row.isSuccessRow() && row.identityEquals(claim)) continue;
            if (!row.absorbableLegacyFailureRow(expected) || ++remnants > 1) return null;
        }
        return claim;
    }

    /**
     * 重复键判据不限于 DuplicateKeyException 子类：动态数据源（360=MySQL/
     * master=Oracle 共享 RoutingDataSource）共用一个异常翻译器，错误码表按
     * 首次翻译上下文的产品名缓存——先翻过 Oracle 再翻 MySQL 1062 可只落到
     * 父类 DataIntegrityViolationException（SQLState 兜底），只 catch 子类
     * 会裸穿兜底退避循环（20260927 外审核验）。非重复键违例（非空约束等）
     * 不冒充冲突。
     */
    private boolean isDuplicateKey(DataIntegrityViolationException e) {
        if (e instanceof DuplicateKeyException) {
            return true;
        }
        return containsDuplicateEntry(e.getMessage())
                || containsDuplicateEntry(
                        e.getRootCause() == null ? null : e.getRootCause().getMessage());
    }

    private boolean containsDuplicateEntry(String message) {
        return message != null && message.contains("Duplicate entry");
    }

    /** MyBatis 消息带完整 SQL（千字级），终局消息沿 e.getMessage() 直写
     * sync_job.message VARCHAR(512)，超长 UPDATE 报错反令终局 CAS 每轮炸成
     * 新循环（20260927 外审核验）——取 rootCause 的数据库短消息并截断 */
    private String shortDbMessage(DataIntegrityViolationException e) {
        String db = e.getRootCause() != null && e.getRootCause().getMessage() != null
                ? e.getRootCause().getMessage() : e.getMessage();
        if (db != null && db.length() > 160) {
            db = db.substring(0, 157) + "...";
        }
        return db;
    }

    private void upsertScopedRow(Image360Record expected, boolean expectedAttachment,
                                 OracleWriteTransform keepOldDcm, ImageLookupResult found) {
        if (found.bothEmpty()) {
            repository.insert(expected);
            return;
        }
        List<Image360Record> rows = found.distinctRows();
        if (rows.size() > 1) {
            throw new DataConflictException("image360 作用域存在多条记录: "
                    + scoped(expected) + " 行数=" + rows.size());
        }
        Image360Record existing = rows.get(0);
        // 附件准入前置（20260929 外审 C25-2）：identityEquals 不含 file_type
        // 与状态、repairExisting 旧 SQL 无写点身份守卫——附件 series 写变换
        // 字面后同系列旧行可命中 identityEquals，被短路即 0/0 洗成成功、
        // 类型不符静默放行、明确失败行绕开带守卫的专用吸收。附件面只走
        // 附件双分支，同系列幂等由 keep-old 谓词（series 豁免）承接。
        if (expectedAttachment) {
            upsertAttachmentRow(expected, existing);
            return;
        }
        if (!existing.identityEquals(expected) && !existing.repairableFromFailureRow(expected)) {
            // keep-old dcm（keep-old 扩展批）：旧链已抽成功的 dcm 行不覆写——
            // 六重身份＋sop 等值钉死同一物理文件，series 限原值或医院变换值；仅配变换院准入，未配变换院保持硬冲突（族⑤）。
            if (canKeepLegacyDcm(existing, expected, keepOldDcm)) {
                log.warn("image360 dcm 成功行保留旧链行（keep-old，series 变换等价）: {} 旧series尾={}",
                        scoped(expected), existing.getSeriesInstanceUid() == null ? "(null)"
                                : "..." + existing.getSeriesInstanceUid());
                return;
            }
            if (!existing.absorbableLegacyFailureRow(expected)) {
                throw new DataConflictException("image360 同键行归属不一致: "
                        + scoped(expected));
            }
            int absorbed = repository.absorbLegacyFailureRowByPath(expected);
            if (absorbed != 1) {
                throw new DataConflictException("image360 旧链失败残骸吸收影响行数=" + absorbed
                        + "（应为 1）: " + scoped(expected));
            }
            log.warn("image360 旧链失败残骸按行UID权威吸收（series 重归属）: {} 旧series尾={}",
                    scoped(expected), existing.getSeriesInstanceUid() == null ? "(null)"
                            : "..." + existing.getSeriesInstanceUid());
            return;
        }
        if (existing.isSuccessRow()) {
            return; // 数据已正确则跳过（幂等重入）
        }
        int rowsAffected = repository.repairExisting(expected.businessKey(), expected);
        if (rowsAffected != 1) {
            throw new DataConflictException("image360 受限修复影响行数=" + rowsAffected
                    + "（应为 1）: " + scoped(expected));
        }
    }

    /**
     * 附件双分支（2026-09-29 族⑥代码批，覆盖 jpg 332 笔 preflight 冲突）：
     * 附件 expected（sop 恒空）撞旧链同键行时旧 repair/absorb 谓词结构性
     * 不可达（均要求 expected.sop 非空），在此按旧行状态分流——
     * 明确失败态（老链「已见未抽」标记行 transport=-1 或解析失败 1/-1）
     * 走专用 UPDATE 吸收（无已提交数据，覆写=增值）；成功行（1/1，文件已
     * 在存储位）keep-old 跳过（重归属无增值）。写入点影响行数不为 1 时
     * 重读收敛：读取与 UPDATE 两时点间旧行已变同来源成功附件的窗口由
     * 重读转保留收编，其余形态响亮失败不强行覆盖（未识别状态 0/0、身份
     * 列不符、sop 非空一律不命中谓词，保持硬冲突）。
     * 入口＝upsertScopedRow 附件前置分支（expectedAttachment 钉死 expected
     * 是附件计划行），非附件行不进入。
     */
    private void upsertAttachmentRow(Image360Record expected, Image360Record existing) {
        if (existing.absorbableAttachmentRow(expected)) {
            int absorbed = repository.absorbAttachmentRowByPath(expected);
            if (absorbed != 1) {
                ImageLookupResult refound = repository.findScoped(expected.businessKey());
                List<Image360Record> rerows = refound.distinctRows();
                if (rerows.size() != 1 || !rerows.get(0).keepableAttachmentRow(expected)) {
                    throw new DataConflictException("image360 附件失败行吸收影响行数=" + absorbed
                            + "（应为 1）: " + scoped(expected));
                }
                log.warn("image360 附件吸收窗口收敛（读取后旧行已成同来源成功附件，转保留）: {}",
                        scoped(expected));
                return;
            }
            log.warn("image360 附件失败行吸收（series 按计划加工值重归属）: {} 旧series尾={}",
                    scoped(expected), existing.getSeriesInstanceUid() == null ? "(null)"
                            : "..." + existing.getSeriesInstanceUid());
            return;
        }
        if (existing.keepableAttachmentRow(expected)) {
            log.warn("image360 附件成功行保留旧链行（keep-old，series 豁免）: {} 旧series尾={}",
                    scoped(expected), existing.getSeriesInstanceUid() == null ? "(null)"
                            : "..." + existing.getSeriesInstanceUid());
            return;
        }
        throw new DataConflictException("image360 同键行归属不一致: " + scoped(expected));
    }

    /** 6.9 verifyPublishedSet：应有成功集合与库内可注册集合必须闭合 */
    private void verifyPublishedSet(SyncJob job, HospitalProfile profile,
                                    BatchSnapshot snapshot, FilePublicationPlan plan,
                                    Set<String> claimedKeys) {
        Set<String> expectedKeys = new HashSet<String>();
        List<StagedFileResult> stagedFiles = requiredStaged(plan);
        OracleWriteTransform keepOldDcm = OracleWriteTransform.from(profile);
        for (StagedFileResult staged : stagedFiles) {
            Image360Record expected = assembler.toSuccessRecord(staged, profile);
            expectedKeys.add(rowKey(expected));
            ImageLookupResult found = repository.findScoped(expected.businessKey());
            List<Image360Record> rows = found.distinctRows();
            if (claimedKeys.contains(rowKey(expected))) {
                Image360Record claim = findCompatibleUkClaim(expected, found);
                if (claim == null) throw new DataConflictException(
                        "发布后集合校验：认领依据已变化: " + scoped(expected));
                // 仅实际认领的 SOP 免于后续额外行误报，不能放过整个混合系列。
                expectedKeys.add(rowKey(claim));
                continue;
            }
            if (rows.size() != 1) {
                throw new DataConflictException("发布后集合校验：应有唯一行实际 "
                        + rows.size() + " 行: " + scoped(expected));
            }
            Image360Record actual = rows.get(0);
            // 附件面（含 kept-legacy 行，2026-09-29 族⑥）：统一由 keepable
            // 谓词闭合——keep-old 保留的旧行、吸收覆写后的行、新插入行都
            // 满足五重身份减 series 全等＋两侧 sop 空＋成功态。identityEquals
            // 不含 file_type 与状态，附件面不得以其短路（外审 C25-2）；
            // DICOM 面维持 identityEquals 原判据，keep-old dcm 保留的旧行由
            // keepableLegacySuccessRow 认（Series 变换等价、sop 等值，仅配变换院）。
            boolean rowConsistent = isAttachment(staged)
                    ? actual.keepableAttachmentRow(expected)
                    : actual.identityEquals(expected)
                            || canKeepLegacyDcm(actual, expected, keepOldDcm);
            if (!rowConsistent) {
                throw new DataConflictException("发布后集合校验：行归属不一致: "
                        + scoped(expected));
            }
            if (!flagsSatisfied(actual, staged.getCategory())) {
                throw new DataConflictException("发布后集合校验：标志不满足现有口径 t="
                        + actual.getTransportStatus() + " p=" + actual.getParseStatus()
                        + " category=" + staged.getCategory() + ": " + scoped(expected));
            }
        }
        verifyNoExtraSuccessRows(job, profile, plan, expectedKeys, claimedKeys);
    }

    /**
     * 当前检查涉及的 Series 中不得有无法归因的额外成功记录；
     * 发现额外记录不删除，整批回滚保持 0 并告警（6.9）。
     * 涉及 Series 集合取自计划的归属结果（快照本身不携带归属判定）。
     *
     * <p>源端删除归因（2026-09-11 灰度审查 P1）：医院同步完成后清理 FTP 是
     * 生产常态，目录内历史已发布文件被删后，追加轮整目录重规划时该文件掉出
     * expectedKeys，其 image360 历史成功行不应判"额外"——本检查按
     * sourceDocumentPath 前缀归因：凡落在本次检查目录（发现根+检查根，端点根
     * 口径）之下的成功行都是本目录自己的历史（含旧链共存期写入的行：装配器
     * 复刻现网路径约定，旧链行与本链行同格式），直接放行；前缀之外的额外
     * 成功行才是真正的跨目录污染，保持冲突整批回滚。sourceDocumentPath 为空
     * 的老行无法归因，保守按冲突处理。
     *
     * <p>共享 Study 姊妹目录归因（2026-10-13）：开共享目录的院同一 Study 的
     * 多个物理目录先后发布，姊妹目录的同 Series 成功行落在本次检查目录前缀
     * 之外，但目录间已通过 bind/link 建立同 Study 关联（SharedStudyDirectory
     * Service 全批患者号/24h 日期窗门禁）——同 Study 自己的历史行放行，不算
     * 跨目录污染；未建立关联（含未绑 Study 的首轮）无此归因，维持冲突。
     */
    private void verifyNoExtraSuccessRows(SyncJob job, HospitalProfile profile,
                                          FilePublicationPlan plan, Set<String> expectedKeys,
                                          Set<String> claimedKeys) {
        String historyPrefix = "/" + StudyDirectoryPolicy.prependDiscoveryRoot(
                profile.getDiscovery() == null ? null
                        : profile.getDiscovery().getDiscoveryRoot(),
                job.getRemoteStudyRoot()) + "/";
        int attributedHistoryRows = 0;
        int sharedSiblingRows = 0;
        List<String> sharedPrefixes = null;
        Set<String> seriesUids = new TreeSet<String>();
        for (StagedFileResult staged : plan.getStagedFiles()) {
            if (claimedKeys.contains(rowKey(assembler.toSuccessRecord(staged, profile)))) continue;
            if (staged.getImageIdentity() != null) {
                seriesUids.add(staged.getImageIdentity().getRecordSeriesUid());
            }
            if (staged.getAttributedSeries() != null) {
                seriesUids.add(staged.getAttributedSeries().getSeriesInstanceUid());
            }
        }
        for (String seriesUid : seriesUids) {
            for (Image360Record row : repository.findByDomainAndSeries(
                    profile.getDomainId(), seriesUid)) {
                if (!row.isSuccessRow() || expectedKeys.contains(rowKey(row))) {
                    continue;
                }
                String sourcePath = row.getSourceDocumentPath();
                // 已建立身份的院按身份归因额外行（退役最后一个附加来源后仍生效，
                // 2026-10-08 外审 R3）；未建立身份的院维持源端删除前缀归因
                boolean attributed = multiSourceIdentity != null && multiSourceIdentity.lineageActive(profile)
                        ? multiSourceIdentity.belongsToStudy(job, profile, row)
                        : sourcePath != null && sourcePath.startsWith(historyPrefix);
                if (!attributed && sharedStudyDirectories != null) {
                    // 惰性解析：首个前缀外成功行才查关联目录
                    if (sharedPrefixes == null) {
                        sharedPrefixes = sharedStudyDirectories.sharedStudyPrefixes(
                                job.getHospitalCode(), job.getSourceId(),
                                job.getStudyInstanceUid(), profile);
                    }
                    for (String sibling : sharedPrefixes) {
                        if (sourcePath != null && sourcePath.startsWith(sibling)) {
                            attributed = true;
                            sharedSiblingRows++;
                            break;
                        }
                    }
                }
                if (attributed) {
                    attributedHistoryRows++;
                    continue;
                }
                throw new DataConflictException("Series 内存在无法归因的额外成功记录: "
                        + seriesUid + " " + row.getDocumentPath() + "/"
                        + row.getDocumentName());
            }
        }
        if (attributedHistoryRows > 0) {
            log.info("额外成功行按源端删除归因放行: job={} 检查目录历史行={}条",
                    job.getId(), attributedHistoryRows);
        }
        if (sharedSiblingRows > 0) {
            log.info("额外成功行按共享 Study 姊妹目录归因放行: job={} 姊妹目录行={}条",
                    job.getId(), sharedSiblingRows);
        }
    }

    /**
     * uk 认领跳过的工件终局化（v3.67 uk 批，发布事务内）：认领文件在我方
     * 检查根下 image360 零行，而 countPending 谓词＝PENDING 且未进 image360
     * ——不终局则该批文件恒计入悬行，注册完成后每轮追加检查都数到，无限
     * APPENDING。按 markFailedArtifacts 同款换算剥端点根前缀标 FAILED+
     * UK_CLAIMED；源端同路径重新发现时 upsert ODKU 复位 PENDING 重下载
     * （复活潮 ≈1,562 张一次性成本已接受）。前缀不符防御只告警跳过：
     * 跳过的行保持 PENDING，注册完成点扫尾按悬行显形。
     */
    private void markUkClaimedArtifacts(SyncJob job, HospitalProfile profile,
                                        List<String> endpointRelativePaths) {
        if (endpointRelativePaths.isEmpty()) {
            return;
        }
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        String endpointRoot = StudyDirectoryPolicy.prependDiscoveryRoot(
                discovery == null ? null : discovery.getDiscoveryRoot(),
                job.getRemoteStudyRoot());
        String prefix = endpointRoot.endsWith("/") ? endpointRoot : endpointRoot + "/";
        List<String> remotePaths = new ArrayList<String>(endpointRelativePaths.size());
        for (String relative : endpointRelativePaths) {
            if (!relative.startsWith(prefix)) {
                log.warn("uk 认领文件路径不含检查根前缀，跳过工件终局: job={} path={} prefix={}",
                        job.getId(), relative, prefix);
                continue;
            }
            remotePaths.add(relative.substring(prefix.length()));
        }
        if (!remotePaths.isEmpty()) {
            artifactRepository.markFailed(job.getId(), remotePaths, UK_CLAIMED_ERROR_CLASS);
        }
    }

    /** 6.9 现有状态口径：DICOM 与 jpg 附件要求 1/1；其他现网文件只要求 transport=1 */
    private boolean flagsSatisfied(Image360Record row, FileCategory category) {
        if (category.isDicomParseable() || category == FileCategory.IMAGE_ATTACHMENT) {
            return row.isSuccessRow();
        }
        return row.getTransportStatus() != null && row.getTransportStatus() == 1;
    }

    /**
     * 下载/解析失败记录（6.9 独立短事务边界，兼容旧 image360 行为）：
     * transport 失败写 transport=-1 且 parse 留空；解析失败写 1/-1。
     * 身份不完整只记日志不写库；作用域冲突/归属不一致同样只告警不写；
     * 已成功行绝不回退。任何写入都不得影响检查状态（保持 0 由编排负责）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void recordTransportFailure(StagedFileResult staged, HospitalProfile profile) {
        Image360Record failure = assembler.toTransportFailureRecord(staged, profile);
        if (failure == null) {
            log.warn("失败行身份不完整，只记日志不写 image360: {}",
                    staged.getSource() != null ? staged.getSource().getKey() : "no-source");
            return;
        }
        recordFailureBoundary(failure, isAttachment(staged));
    }

    @Transactional(rollbackFor = Exception.class)
    public void recordParseFailure(StagedFileResult staged, HospitalProfile profile) {
        Image360Record failure = assembler.toParseFailureRecord(staged, profile);
        if (failure == null) {
            log.warn("失败行身份不完整，只记日志不写 image360: {}",
                    staged.getSource() != null ? staged.getSource().getKey() : "no-source");
            return;
        }
        recordFailureBoundary(failure, isAttachment(staged));
    }

    private static boolean isAttachment(StagedFileResult staged) {
        return staged.getCategory() == FileCategory.IMAGE_ATTACHMENT;
    }

    /** 未经内容核验建立映射的旧行，只能保留注册工厂能够查到的原值/变换值。
     * 多来源已验证的任意旧键由 ImageIdentity 装配成 expected，走 identityEquals。 */
    private static boolean canKeepLegacyDcm(Image360Record existing, Image360Record expected,
                                            OracleWriteTransform transform) {
        return transform != null && existing.keepableLegacySuccessRow(expected,
                transform.applySeriesUid(expected.getSeriesInstanceUid()));
    }

    private void recordFailureBoundary(Image360Record failure, boolean failureAttachment) {
        ImageLookupResult found = repository.findScoped(failure.businessKey());
        if (found.bothEmpty()) {
            try {
                repository.insert(failure);
            } catch (DataIntegrityViolationException e) {
                if (!isDuplicateKey(e)) {
                    throw e;
                }
                // 失败行写入不参与检查状态语义，撞键按作用域冲突同口径只告警
                log.warn("失败行写入撞唯一索引，不写入: {} {}", scoped(failure),
                        shortDbMessage(e));
            }
            return;
        }
        List<Image360Record> rows = found.distinctRows();
        if (rows.size() > 1) {
            log.warn("失败行作用域存在多条记录，不写入保持告警: {}", scoped(failure));
            return;
        }
        Image360Record existing = rows.get(0);
        if (!existing.identityEquals(failure)) {
            log.warn("失败行与既有行归属不一致，不写入: {}", scoped(failure));
            return;
        }
        if (existing.isSuccessRow()) {
            log.warn("既有成功行不回退失败标志: {}", scoped(failure));
            return;
        }
        if (failureAttachment) {
            // 附件失败行不改写既有行（外审 C25-2 同口径）：identityEquals
            // 不含 file_type 与状态，附件 series 写变换字面后同系列旧行
            // （含 0/0 等未识别态）可命中，据此 repairExisting 即无守卫改写。
            // 失败行只是边界告警记录、不影响检查状态，保持旧行零损失。
            log.warn("附件失败行不改写既有行: {}", scoped(failure));
            return;
        }
        if (Objects.equals(existing.getTransportStatus(), failure.getTransportStatus())
                && Objects.equals(existing.getParseStatus(), failure.getParseStatus())) {
            return; // 同失败形态已记录，幂等跳过
        }
        int rowsAffected = repository.repairExisting(failure.businessKey(), failure);
        if (rowsAffected != 1) {
            throw new DataConflictException("失败行受限修复影响行数=" + rowsAffected
                    + "（应为 1）: " + scoped(failure));
        }
    }

    /** 计划与发布结果必须逐文件对应——顺序固化的一部分（发布结果只可能来自本计划） */
    private void correlatePlanWithPublication(FilePublicationPlan plan,
                                              FilePublicationResult publication) {
        Set<java.nio.file.Path> published = publication.byFinalPath().keySet();
        Set<java.nio.file.Path> planned = new HashSet<java.nio.file.Path>();
        for (StagedFileResult staged : requiredStaged(plan)) {
            planned.add(staged.getIntendedFinalPath());
        }
        if (!published.equals(planned)) {
            throw new ContractViolationException("发布结果与计划文件集不一致: planned="
                    + planned + " published=" + published);
        }
    }

    private List<StagedFileResult> requiredStaged(FilePublicationPlan plan) {
        if (plan.getStagedFiles() == null) {
            throw new ContractViolationException("发布计划缺少暂存结果");
        }
        for (StagedFileResult staged : plan.getStagedFiles()) {
            if (staged.getCategory().participatesInStatus2Gate() && (
                    staged.getIntendedFinalPath() == null
                            || staged.getAttributedSeries() == null)) {
                throw new ContractViolationException(
                        "参与状态 2 门禁的暂存结果缺少最终路径或归属 Series: "
                                + staged.getSource().getKey());
            }
        }
        return plan.getStagedFiles();
    }

    private void assertSingleConsistentRow(Image360Record expected, ImageLookupResult found,
                                           boolean expectedAttachment, OracleWriteTransform keepOldDcm,
                                           String phase) {
        List<Image360Record> rows = found.distinctRows();
        if (rows.size() > 1) {
            throw new DataConflictException("image360 " + phase + "：作用域存在多条记录: "
                    + scoped(expected));
        }
        Image360Record row = rows.get(0);
        // 附件面只认附件双分支判据（file_type＋明确状态钉死，2026-09-29
        // 族⑥）；identityEquals 不含类型/状态，附件 series 写变换字面后
        // 同系列旧行可命中，不得在附件面短路放行（外审 C25-2）。
        // DICOM 面维持三旧谓词原判据，keep-old dcm 保留旧行加认
        // keepableLegacySuccessRow（仅配变换院）；写入分流在发布事务 upsert 侧。
        boolean consistent = expectedAttachment
                ? row.absorbableAttachmentRow(expected) || row.keepableAttachmentRow(expected)
                : row.identityEquals(expected) || row.repairableFromFailureRow(expected)
                        || row.absorbableLegacyFailureRow(expected)
                        || canKeepLegacyDcm(row, expected, keepOldDcm);
        if (!consistent) {
            throw new DataConflictException("image360 " + phase + "：同键行归属不一致: "
                    + scoped(expected));
        }
    }

    /**
     * 最终路径成功行反查（只读，2026-09-24 换包批 B#3）：最终路径残骸吸收前
     * 的认领判据——该路径作用域（domain+documentPath+documentName）存在任一
     * 成功行（transport=1 且 parse=1）即有主，残骸是真冲突不得吸收删除。
     * 成功记录身份不完整（缺最终路径/归属）时无法证明无主，按有主处理。
     */
    public boolean hasSuccessRowUnderPath(StagedFileResult staged, HospitalProfile profile) {
        Image360Record expected;
        try {
            expected = assembler.toSuccessRecord(staged, profile);
        } catch (ContractViolationException e) {
            return true;
        }
        for (Image360Record row : repository.findByDomainPathAndName(
                expected.getDomainId(), expected.getDocumentPath(),
                expected.getDocumentName())) {
            if (row.isSuccessRow()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 域内 SOP 在库成功行反查（只读，归属冲突证据分拆 2026-10-13）：有成功行
     * ＝影像已在他检查名下发布（有主，纯登记侧指纹，监控失败面剔除口径的
     * 成立前提）；无成功行＝文件本体可能未同步（无主，真文件侧缺口，改写
     * UNATTRIBUTED 进失败面显形）。sop 判空在调用方（port 对空 sop 抛
     * ContractViolation）。
     */
    public boolean hasSuccessRowForSop(String domainId, String sopInstanceUid) {
        for (Image360Record row : repository.findByDomainAndSop(domainId, sopInstanceUid)) {
            if (row.isSuccessRow()) {
                return true;
            }
        }
        return false;
    }

    private String rowKey(Image360Record r) {
        return r.getDomainId() + '|' + r.getSeriesInstanceUid() + '|' + r.getSopInstanceUid()
                + '|' + r.getDocumentPath() + '|' + r.getDocumentName();
    }

    private String scoped(Image360Record r) {
        return r.businessKey().getDomainId() + " " + r.getDocumentPath() + "/"
                + r.getDocumentName();
    }
}
