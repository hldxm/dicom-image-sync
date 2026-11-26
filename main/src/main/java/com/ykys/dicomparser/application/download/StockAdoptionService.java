package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.registration.RegisteredFileLocator;
import com.ykys.dicomparser.application.support.LedgerStatusWriter;
import com.ykys.dicomparser.application.support.PendingArtifactSweeper;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.ClaimLostException;
import com.ykys.dicomparser.domain.model.DicomProcessingOutput;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.JobCounter;
import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.ParsedStudyMetadata;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StateTransitionResult;
import com.ykys.dicomparser.domain.model.StudyUidBindResult;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.policy.FileTypePolicy;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.port.DicomProcessor;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 存量接管判定与台账重建（2026-09-20 xxx5 切换批 + 二期三分岔，设计 v3.20）。
 * 切换日实证旧链已写检查的重写成品跨链字节不一致、归属行口径不同——重下重写
 * 必撞内容冲突（DataConflict 计数终局，xxx5 首日 25 例）。批处理发起前查
 * image360（检查根前缀 + 本批 ftp_code 双作用域）按文件分岔：
 *
 * <p>①整检查行集齐备且有 DICOM 行——介质门禁（行指向的成品文件必须存在
 * 可读，防轮转灾难窗的假成功行进注册链）+ 部署目录成品本地解析（零 FTP
 * 成本，每 Series 至多试 3 个文件）重建自有血缘：Study UID 首绑、检查级
 * DICOM 头落 sync_job、Series 头落 sync_series（行 UID 权威，2026-09-22：
 * Series 行 UID 取行集而非文件解析值——旧链行是 DWD 归属空间与设备 UID
 * 两套编号），随后直接落 PARSED 交既有
 * 注册链——注册计划本就只读自有血缘三表，Oracle 已注册的检查 ensure 幂等
 * 核对（①'）、缺注册的检查自动补录（②），下载侧无需任何 Oracle 代码。
 *
 * <p>②整检查行集齐备但无 DICOM 证据行（纯附件/其他现网文件检查）——注册链
 * 无可注册对象，沿 v3.19 口径直接 REGISTERED（接管完成点做 PENDING 悬行
 * 扫尾）；此类检查的 jpg 等附件不补 Oracle，口径=认旧链成品。
 *
 * <p>③部分文件有行（混装）——有行且本地成品在位的子集免重下（文件级跳过，
 * 跨链字节不一致实证重下必撞冲突；行在物不在时无冲突面，转待处理照常下载
 * 发布——2026-09-24 D07-0005，路径无法判定保守跳过），仅余文件进暂存处理；
 * 旧链 Series 的 sync_series 行
 * 同步重建（仅解析成功的 Series，否则纯旧链 Series 对注册计划不可见、
 * 永不注册），Study UID 由余文件的原链首绑提供——本地解析侧先行绑定后，
 * 余文件解析出不同 Study 即撞既有首绑冲突终局（混目录归属防线的补强）。
 *
 * <p>完成证据按文件类别（外部复审 F1）：三个 DICOM 类与 jpg 附件须
 * parse=1 行（现网成功行冻结口径），其他现网文件接受 parse=1 或 NULL；
 * transport=1 且 parse=-1 的失败边界行不算——全解析失败检查的重试轮不能
 * 被自己的失败行洗白。ftp_code 作用域防跨端点同相对路径误接管（F2）。
 * 不比内容（与 no-replace 门禁同理认旧链成品）。
 *
 * <p>降级口径：本地解析全部失败（①）回原链重做（重下撞旧行按冲突终局，
 * 属已知形态）；单 Series 解析失败时不落该 Series 行（2026-09-21 外审 P1：
 * 降级行只带行内 modality，Study 归属不经任何防线校验，错归属无痕；缺行
 * 有痕——事件 detail 带 degraded 计数，可按 image360 有行而 sync_series
 * 无行对查）；接管重建写失败原样上抛按退避重试
 * （全部写入幂等：bind 只允许空值首绑、元数据 NULL 不覆盖、sync_series
 * 首写为准）；混装接管的跳过以本地成品在位为准（D07-0005：注册门禁同款
 * RegisteredFileLocator 判据）——行在物不在转待处理重下由程序自愈，路径
 * 无法判定的行保守跳过、其文件缺失仍由注册计划文件门禁显形（REGISTERING
 * 等待消息，卡死巡检可见）；批内多 Study
 * 证据（任一形态）零写入直接 QUARANTINED——接管绕过编排层段 4.5 批内
 * 一致性检查，错归属比漏接管更糟（复审 F1）；任一重建 Series 在检查根
 * 前缀外存在成功行（跨目录污染）同判零写入终局（外审 F4-1）——接管
 * 不经发布事务的 verifyNoExtraSuccessRows，而注册计划按域+Series UID
 * 全量取行，外目录行必混入计划。降级回原链（含混装 R2 形态）
 * 记 download.stock-adopt-fallback 事件（detail 带 reason）。
 */
@Service
public class StockAdoptionService {

    private static final Logger log = LoggerFactory.getLogger(StockAdoptionService.class);

    /** 每 Series 本地解析尝试上限：单文件损坏不连坐整个 Series */
    private static final int PARSE_ATTEMPTS_PER_SERIES = 3;

    private final Image360Repository image360Repository;
    private final FileTypePolicy fileTypePolicy;
    private final RegisteredFileLocator fileLocator;
    private final DicomProcessor dicomProcessor;
    private final SyncJobRepository jobRepository;
    private final SyncSeriesRepository seriesRepository;
    private final LedgerStatusWriter ledgerWriter;
    private final SyncEventRepository eventRepository;
    private final PendingArtifactSweeper pendingSweeper;

    @org.springframework.beans.factory.annotation.Autowired
    private SharedStudyDirectoryService sharedStudyDirectories;

    private StudyUidBindResult linkSharedStudy(SyncJob job, HospitalProfile profile,
                                               Reconstruction reconstruction, StudyUidBindResult bind) {
        if (bind == StudyUidBindResult.CROSS_JOB_CONFLICT && sharedStudyDirectories != null
                && sharedStudyDirectories.tryLink(job, profile, reconstruction.studyInstanceUid,
                        reconstruction.studyHeaders)) return StudyUidBindResult.ALREADY_PRESENT;
        return bind;
    }

    public StockAdoptionService(Image360Repository image360Repository,
                                FileTypePolicy fileTypePolicy,
                                RegisteredFileLocator fileLocator,
                                DicomProcessor dicomProcessor,
                                SyncJobRepository jobRepository,
                                SyncSeriesRepository seriesRepository,
                                LedgerStatusWriter ledgerWriter,
                                SyncEventRepository eventRepository,
                                PendingArtifactSweeper pendingSweeper) {
        this.image360Repository = image360Repository;
        this.fileTypePolicy = fileTypePolicy;
        this.fileLocator = fileLocator;
        this.dicomProcessor = dicomProcessor;
        this.jobRepository = jobRepository;
        this.seriesRepository = seriesRepository;
        this.ledgerWriter = ledgerWriter;
        this.eventRepository = eventRepository;
        this.pendingSweeper = pendingSweeper;
    }

    /**
     * 批处理发起前的接管判定。返回值四分：
     * WHOLE_ADOPTED=整检查接管完成（调用方直接收尾，作业已落 PARSED/REGISTERED）；
     * PARTIAL_FILTERED=混装接管（getProcessingSnapshot 为剔除旧链已有行文件后的
     * 处理视图，稳定判据与发布仍用调用方原始快照——镜像 skipFailedArtifacts）；
     * QUARANTINED=行集解析出批内多 Study 证据，已终局（调用方按业务终局收尾，
     * 复审 F1——接管绕过编排层段 4.5，一致性门禁在此等效落地）；
     * PASS_THROUGH=不接管（走原链）。
     */
    public AdoptionOutcome tryAdopt(SyncJob job, HospitalProfile profile,
                                    BatchSnapshot before, String traceId) {
        SyncJobState entry = job.stateEnum();
        if (entry != SyncJobState.TRANSFERRING && entry != SyncJobState.STAGED
                && entry != SyncJobState.APPENDING) {
            return AdoptionOutcome.passThrough();
        }
        Map<String, FileCategory> expectedFiles = new LinkedHashMap<String, FileCategory>();
        String ftpCode = null;
        int otherCurrentFiles = 0;
        for (RemoteFileSnapshot file : before.getFiles().values()) {
            if (file.isDirectory()) {
                continue;
            }
            String sourceName = fileNameOf(file.getKey().getRemoteRelativePath());
            FileCategory category = fileTypePolicy.classify(sourceName, profile);
            if (category == FileCategory.IGNORED) {
                continue;
            }
            if (category == FileCategory.OTHER_CURRENT) {
                otherCurrentFiles++;
            }
            expectedFiles.put("/" + file.getKey().getRemoteRelativePath(), category);
            if (ftpCode == null) {
                ftpCode = file.getKey().getFtpEndpointId();
            }
        }
        if (expectedFiles.isEmpty()) {
            return AdoptionOutcome.passThrough();
        }
        String prefix = "/" + StudyDirectoryPolicy.prependDiscoveryRoot(
                profile.getDiscovery() == null ? null
                        : profile.getDiscovery().getDiscoveryRoot(),
                job.getRemoteStudyRoot()) + "/";
        Map<String, Image360Record> evidenceByPath = bestRowByPath(
                image360Repository.findTransportedRecordsUnder(prefix, ftpCode));

        Map<String, Image360Record> adopted = new LinkedHashMap<String, Image360Record>();
        Map<String, FileCategory> todo = new LinkedHashMap<String, FileCategory>();
        for (Map.Entry<String, FileCategory> expected : expectedFiles.entrySet()) {
            Image360Record row = evidenceByPath.get(expected.getKey());
            if (row != null && satisfiedBy(row.getParseStatus(), expected.getValue())) {
                adopted.put(expected.getKey(), row);
            } else {
                todo.put(expected.getKey(), expected.getValue());
            }
        }
        if (adopted.isEmpty()) {
            return AdoptionOutcome.passThrough();
        }
        if (otherCurrentFiles > 0) {
            // 观测面（文件名分类是接管分岔的地基）：非 DICOM 命名的现网文件按冻结
            // 契约不解析不进 Oracle——整检查全为此形态时走②直接 REGISTERED 跳过
            // 补录。出现即人工核对目录内命名形态是否医院侧正常形态
            log.warn("接管目录含非 DICOM 命名现网文件: job={} count={}", job.getId(),
                    otherCurrentFiles);
        }

        Map<String, List<Image360Record>> dicomRowsBySeries =
                new LinkedHashMap<String, List<Image360Record>>();
        for (Map.Entry<String, Image360Record> adoptedFile : adopted.entrySet()) {
            if (!expectedFiles.get(adoptedFile.getKey()).isDicomParseable()) {
                continue;
            }
            Image360Record row = adoptedFile.getValue();
            if (row.getSeriesInstanceUid() == null
                    || row.getSeriesInstanceUid().trim().isEmpty()) {
                // 解析类文件的合格证据行必带 Series UID（注册计划按 Series 取行集），
                // 缺失即血缘不可重建：整检查形态回原链，混装形态该行只作跳过重下证据
                log.warn("接管证据行缺 Series UID: job={} path={}", job.getId(),
                        adoptedFile.getKey());
                if (todo.isEmpty()) {
                    recordFallback(job, entry, "reason=missing-series-uid from="
                            + entry.name());
                    return AdoptionOutcome.passThrough();
                }
                continue;
            }
            String seriesUid = row.getSeriesInstanceUid().trim();
            List<Image360Record> rows = dicomRowsBySeries.get(seriesUid);
            if (rows == null) {
                rows = new ArrayList<Image360Record>();
                dicomRowsBySeries.put(seriesUid, rows);
            }
            rows.add(row);
        }

        // 跨目录成功行门禁（外审 F4-1 + 2026-10-13 共享目录贯通）不在此时
        // 判：须用本批解析出的 Study UID 判共享姊妹目录（tryLink 关联此时
        // 尚未建立，前缀外≠污染可能是同 Study 姊妹目录），下移到重建出 UID
        // 之后、任何台账写入之前（重建/介质门禁只读，零写入属性不变）
        if (todo.isEmpty()) {
            return adoptWholeExam(job, profile, entry, ftpCode, prefix, adopted,
                    dicomRowsBySeries, traceId);
        }
        return adoptPartialFiles(job, profile, entry, before, ftpCode, prefix, adopted, todo,
                expectedFiles, dicomRowsBySeries, traceId);
    }

    /**
     * 整检查接管：有 DICOM 证据行走重建后落 PARSED（交注册链核/补 Oracle），
     * 无 DICOM 证据行（纯附件/其他现网文件）沿 v3.19 口径直接 REGISTERED——
     * 注册链无可注册对象，PARSED 只会空转等待。
     */
    private AdoptionOutcome adoptWholeExam(SyncJob job, HospitalProfile profile,
                                           SyncJobState entry, String ftpCode, String prefix,
                                           Map<String, Image360Record> adopted,
                                           Map<String, List<Image360Record>> dicomRowsBySeries,
                                           String traceId) {
        if (dicomRowsBySeries.isEmpty()) {
            ledgerWriter.clearCounter(job, JobCounter.PARSE_FAILURE);
            ledgerWriter.transition(job, entry, SyncJobState.REGISTERED,
                    "存量接管：旧链已完成 " + adopted.size() + " 个文件，免重下", true);
            eventRepository.record(job.getId(), job.getHospitalCode(),
                    SyncEventTypes.DOWNLOAD_STOCK_ADOPTED,
                    "files=" + adopted.size() + " from=" + entry.name());
            log.info("存量接管完成（无 DICOM 行集，直接完成）: job={} files={} 入口态={} traceId={}",
                    job.getId(), adopted.size(), entry, traceId);
            pendingSweeper.sweepCompletedToAppending(job, profile, "存量接管");
            return AdoptionOutcome.wholeExam();
        }
        // 介质门禁：接管即认旧链成品，行指向的文件必须真实存在可读——
        // 轮转灾难窗（文件本体已被搬走）的假成功行不得进入注册链
        for (List<Image360Record> rows : dicomRowsBySeries.values()) {
            for (Image360Record row : rows) {
                Path file = fileLocator.locate(profile, row);
                if (!fileLocator.isReadableFile(file)) {
                    log.warn("存量接管证据文件不可读，回原链重做: job={} path={}",
                            job.getId(), file);
                    recordFallback(job, entry, "reason=gate path="
                            + row.getSourceDocumentPath() + " from=" + entry.name());
                    return AdoptionOutcome.passThrough();
                }
            }
        }
        Reconstruction reconstruction = reconstructLineage(job, profile, ftpCode,
                dicomRowsBySeries);
        if (reconstruction.isMixedStudyEvidence()) {
            return quarantineMixedStudy(job, entry, reconstruction, traceId);
        }
        if (reconstruction.studyInstanceUid == null) {
            // 全部本地解析失败：无从绑定 Study UID，重建不成立——回原链重做
            // （跨目录门禁同缺 UID 无从判姊妹目录，回原链后由发布链
            // verifyNoExtraSuccessRows 承载）
            log.warn("存量接管本地解析全部失败，回原链重做: job={} traceId={}",
                    job.getId(), traceId);
            recordFallback(job, entry, "reason=parse-failed from=" + entry.name());
            return AdoptionOutcome.passThrough();
        }
        String foreign = foreignSuccessRowUid(job, profile, prefix,
                reconstruction.studyInstanceUid, dicomRowsBySeries.keySet());
        if (foreign != null) {
            return quarantineForeignSuccessRows(job, entry, foreign, traceId);
        }
        StudyUidBindResult bind = jobRepository.bindStudyUid(
                job.getId(), reconstruction.studyInstanceUid);
        bind = linkSharedStudy(job, profile, reconstruction, bind);
        if (bind != StudyUidBindResult.BOUND && bind != StudyUidBindResult.ALREADY_PRESENT) {
            // 首绑冲突=目录归属异常证据：交原链，段 5 首绑冲突终局照旧显形
            log.warn("存量接管 Study UID 首绑冲突，交原链处置: job={} result={}",
                    job.getId(), bind);
            recordFallback(job, entry, "reason=bind-conflict from=" + entry.name());
            return AdoptionOutcome.passThrough();
        }
        job.setStudyInstanceUid(reconstruction.studyInstanceUid);
        if (!jobRepository.updateStudyMetadata(job.getId(), job.getClaimToken(),
                reconstruction.studyTags)) {
            throw new ClaimLostException(StateTransitionResult.CLAIM_LOST,
                    "job=" + job.getId() + " 存量接管检查级元数据写入令牌被接管");
        }
        refreshIdentityMetadata(job, reconstruction.studyTags);
        // upsertBatch 无 claim_token 谓词（外部复审 R3 已接受的取舍）：Series
        // 重建允许非事务、只增补的幂等写入；租约丢失不会回滚此前已提交的行。
        // 不同解析尝试可能选择不同文件（每 Series 取首个成功解析的文件），
        // 字段分歧沿用既定首写保留/补空策略（uk(job_id, series_uid)+
        // COALESCE）。后续令牌检查（clearCounter/transition 抛
        // ClaimLostException）阻止失去租约的尝试推进受保护状态，成功事件与
        // 收尾在其后；该取舍不提供完整事务原子性
        seriesRepository.upsertBatch(job.getId(), reconstruction.seriesRows);
        ledgerWriter.clearCounter(job, JobCounter.PARSE_FAILURE);
        ledgerWriter.transition(job, entry, SyncJobState.PARSED,
                "存量接管：旧链已完成 " + adopted.size() + " 个文件，免重下交注册", true);
        eventRepository.record(job.getId(), job.getHospitalCode(),
                SyncEventTypes.DOWNLOAD_STOCK_ADOPTED,
                "files=" + adopted.size() + " from=" + entry.name() + " mode=whole"
                        + " parsed=" + reconstruction.seriesRows.size()
                        + " degraded=" + reconstruction.degradedCount
                        + " uidFormMismatch=" + reconstruction.uidFormMismatchCount
                        + " elapsedMs=" + reconstruction.elapsedMs);
        log.info("存量接管完成（重建台账交注册链）: job={} files={} series={} 入口态={} traceId={}",
                job.getId(), adopted.size(), reconstruction.seriesRows.size(), entry, traceId);
        return AdoptionOutcome.wholeExam();
    }

    /**
     * 混装接管（文件级跳过）：有行且本地成品在位的子集不再重下，行在物不在
     * （成品明确缺失，文件仍在源端清单内）的转待处理照常下载发布（D07-0005：
     * 该形态无冲突面，由程序自愈，不再落注册计划文件门禁永久等待；发布期
     * no-replace 与残骸吸收仍是终局兜底），余文件交调用方原链处理。
     * 旧链 Series 的 sync_series 行在此重建——否则纯旧链 Series（余文件不含
     * 该 Series 的文件）对注册计划不可见，旧链行集永不进 Oracle。Study UID
     * 能绑则先绑；首绑冲突=零写入终局（外部复审 R1：冲突文件已被剔出处理
     * 视图，交原链则冲突证据不可再显形，段 5 同款隔离）。
     */
    private AdoptionOutcome adoptPartialFiles(SyncJob job, HospitalProfile profile,
                                              SyncJobState entry, BatchSnapshot before,
                                              String ftpCode, String prefix,
                                              Map<String, Image360Record> adopted,
                                              Map<String, FileCategory> todo,
                                              Map<String, FileCategory> expectedFiles,
                                              Map<String, List<Image360Record>> dicomRowsBySeries,
                                              String traceId) {
        requeueAdoptedWithoutLocalProduct(profile, job, adopted, todo, expectedFiles);
        Reconstruction reconstruction = null;
        String adoptedStudyUid = null;
        if (!dicomRowsBySeries.isEmpty()) {
            reconstruction = reconstructLineage(job, profile, ftpCode,
                    dicomRowsBySeries);
            if (reconstruction.isMixedStudyEvidence()) {
                return quarantineMixedStudy(job, entry, reconstruction, traceId);
            }
            if (reconstruction.studyInstanceUid != null) {
                String foreign = foreignSuccessRowUid(job, profile, prefix,
                        reconstruction.studyInstanceUid, dicomRowsBySeries.keySet());
                if (foreign != null) {
                    return quarantineForeignSuccessRows(job, entry, foreign, traceId);
                }
                StudyUidBindResult bind = jobRepository.bindStudyUid(
                        job.getId(), reconstruction.studyInstanceUid);
                bind = linkSharedStudy(job, profile, reconstruction, bind);
                if (bind == StudyUidBindResult.BOUND
                        || bind == StudyUidBindResult.ALREADY_PRESENT) {
                    job.setStudyInstanceUid(reconstruction.studyInstanceUid);
                    if (!jobRepository.updateStudyMetadata(job.getId(), job.getClaimToken(),
                            reconstruction.studyTags)) {
                        throw new ClaimLostException(StateTransitionResult.CLAIM_LOST,
                                "job=" + job.getId() + " 混装接管检查级元数据写入令牌被接管");
                    }
                    refreshIdentityMetadata(job, reconstruction.studyTags);
                    // upsertBatch 幂等取舍见 adoptWholeExam 注释（外部复审 R3）
                    seriesRepository.upsertBatch(job.getId(), reconstruction.seriesRows);
                    adoptedStudyUid = reconstruction.studyInstanceUid;
                } else {
                    return quarantineBindConflict(job, entry, bind);
                }
            } else if (!todoHasDicomParseable(todo)) {
                // 本地解析全部失败且余文件全是附件/其他现网文件（外部复审
                // R2）：已无任何首绑素材，不写行回原链重做（整检查形态同款
                // 语义），原链重传解析成功后正常首绑
                log.warn("混装接管本地解析全部失败且余文件无解析类，回原链重做: "
                        + "job={} traceId={}", job.getId(), traceId);
                recordFallback(job, entry, "reason=parse-failed mode=partial from="
                        + entry.name());
                return AdoptionOutcome.passThrough();
            }
            // 余文件含解析类：Study UID 留给余文件的原链首绑，本轮无 Series
            // 行可写——解析失败的 Series 不落行（见类注释降级口径，外审 P1），
            // 余文件原链发布时按自有血缘重建行集，纯旧链 Series 缺行有痕
        }
        String detail = "files=" + adopted.size() + " todo=" + todo.size()
                + " from=" + entry.name() + " mode=partial";
        if (reconstruction != null) {
            detail += " parsed=" + reconstruction.seriesRows.size()
                    + " degraded=" + reconstruction.degradedCount
                    + " uidFormMismatch=" + reconstruction.uidFormMismatchCount
                    + " elapsedMs=" + reconstruction.elapsedMs;
        }
        eventRepository.record(job.getId(), job.getHospitalCode(),
                SyncEventTypes.DOWNLOAD_STOCK_ADOPTED, detail);
        log.info("混装接管（文件级跳过）: job={} 旧链已有={} 待处理={} 入口态={} traceId={}",
                job.getId(), adopted.size(), todo.size(), entry, traceId);
        return AdoptionOutcome.partial(filterToTodo(before, todo.keySet()), adoptedStudyUid);
    }

    /**
     * 混装跳过判据收窄（2026-09-24 D07-0005 裁定）：文件级跳过的目的是防
     * 重下撞 final 上的旧链成品（跨链字节不一致实证必撞冲突），故判据补齐
     * "本地成品在位"——判据用注册门禁同款 {@link RegisteredFileLocator#isReadableFile}
     * （单一来源防漂移）。旧链行存在但成品明确不在位（行在物不在）时无任何
     * 冲突面，照常归 todo 下载发布（此前该形态被跳过后由注册计划文件门禁
     * 显形为永久等待，与"源端真缺失"外显相同、该自愈的不该交人工）。路径
     * 重建无法判定（身份字段不完整）或异常：保守保持跳过（现行形态，不引入
     * 新面），其文件缺失仍由注册计划文件门禁显形。须在 reconstructLineage
     * 之前执行——转待处理影响"解析全败回原链"的余文件类别判断。
     */
    private void requeueAdoptedWithoutLocalProduct(HospitalProfile profile, SyncJob job,
                                                   Map<String, Image360Record> adopted,
                                                   Map<String, FileCategory> todo,
                                                   Map<String, FileCategory> expectedFiles) {
        List<String> requeuePaths = null;
        for (Map.Entry<String, Image360Record> adoptedFile : adopted.entrySet()) {
            Path local;
            try {
                local = fileLocator.locate(profile, adoptedFile.getValue());
            } catch (Exception e) {
                log.warn("混装跳过文件路径重建异常，保守保持跳过: job={} path={}",
                        job.getId(), adoptedFile.getKey(), e);
                continue;
            }
            if (local == null || fileLocator.isReadableFile(local)) {
                // 身份不完整（无法判定）或成品在位：保持现行跳过
                continue;
            }
            if (requeuePaths == null) {
                requeuePaths = new ArrayList<String>();
            }
            requeuePaths.add(adoptedFile.getKey());
        }
        if (requeuePaths == null) {
            return;
        }
        for (String path : requeuePaths) {
            adopted.remove(path);
            todo.put(path, expectedFiles.get(path));
            log.warn("旧链行在但本地成品不在位，转重下: job={} path={}", job.getId(), path);
        }
    }

    /** 余文件里是否还有解析类（三个 DICOM 类别）——决定解析全败时 job 的
     * Study UID 还有没有原链首绑素材：有则维持接管零行落 partial，无则连
     * 首绑素材都没有、回原链重做（外部复审 R2） */
    private static boolean todoHasDicomParseable(Map<String, FileCategory> todo) {
        for (FileCategory category : todo.values()) {
            if (category.isDicomParseable()) {
                return true;
            }
        }
        return false;
    }

    /** 降级留痕（观测面）：接管尝试未能走到底回原链时记事件，detail 只带
     * 原因与入口态（gate 形态额外带定位路径、混装回退带 mode=partial），
     * 正常接管与终局隔离不出现 */
    private void recordFallback(SyncJob job, SyncJobState entry, String detail) {
        eventRepository.record(job.getId(), job.getHospitalCode(),
                SyncEventTypes.DOWNLOAD_STOCK_ADOPT_FALLBACK, detail);
    }

    /**
     * 批内多 Study 证据终局（段 4.5 同款在接管侧的等效落地，复审 F1）：
     * 整检查接管提前返回绕过编排层批内一致性检查，门禁必须在此先行——
     * 混装目录照收会把 B 检查的 Series 挂到 A 名下（注册计划按 job 的
     * Study UID 归并全部 Series）。此时尚未发生任何台账写入（bind/
     * upsert/计数清理均在其后），零写入直接终局。
     */
    private AdoptionOutcome quarantineMixedStudy(SyncJob job, SyncJobState entry,
                                                 Reconstruction reconstruction,
                                                 String traceId) {
        log.error("存量接管批内多 Study 证据，终态 QUARANTINED: job={} study数={} traceId={}",
                job.getId(), reconstruction.studyEvidenceCount, traceId);
        ledgerWriter.toTerminal(job, entry, SyncJobState.QUARANTINED,
                "目录归属冲突：批内含 " + reconstruction.studyEvidenceCount
                        + " 个 Study，转人工裁决");
        eventRepository.record(job.getId(), job.getHospitalCode(),
                SyncEventTypes.JOB_STATE_CHANGED,
                "quarantined: multi-study directory ("
                        + reconstruction.studyEvidenceCount + ")");
        return AdoptionOutcome.quarantined();
    }

    /**
     * 混装首绑冲突终局（段 5 同款在接管侧的等效落地，外部复审 R1）：冲突
     * 文件恰是被剔出处理视图的接管子集，若交原链处置则原链只见余文件、
     * 冲突证据不可再显形——纯旧链 Series 永不进注册计划（Oracle 缺口
     * 遗留）。此时尚未发生任何台账写入（bindStudyUid 冲突形态零写入、
     * upsert/检查级元数据均在其后），零写入直接隔离，消息/事件形态与
     * 段 5 首绑冲突逐字对齐（APPENDING 入口用追加变体）。NOT_FOUND（行
     * 不存在，全库无 sync_job 删除路径，不可达兜底）同落本分支：toTerminal
     * 对不存在行 CAS 零命中抛 ClaimLost 按租约丢失中止，仅日志文案归入
     * 冲突口径。
     */
    private AdoptionOutcome quarantineBindConflict(SyncJob job, SyncJobState entry,
                                                   StudyUidBindResult bind) {
        boolean appending = entry == SyncJobState.APPENDING;
        String reason = (appending ? "追加文件目录归属冲突：" : "目录归属冲突：")
                + (bind == StudyUidBindResult.CROSS_JOB_CONFLICT
                        ? "同院另一目录已绑定该 Study"
                        : "文件内Study UID与已绑定不一致");
        log.error("混装接管 Study UID 首绑冲突，终态 QUARANTINED: job={} {}",
                job.getId(), reason);
        ledgerWriter.toTerminal(job, entry, SyncJobState.QUARANTINED, reason);
        eventRepository.record(job.getId(), job.getHospitalCode(),
                SyncEventTypes.JOB_STATE_CHANGED,
                appending ? "quarantined: appending study-uid bind conflict"
                          : "quarantined: study-uid bind conflict");
        return AdoptionOutcome.quarantined();
    }

    /**
     * 跨目录成功行探查（发布链 verifyNoExtraSuccessRows 同款口径，外审
     * F4-1；2026-10-13 共享目录贯通）：检查根前缀内的成功行=本目录自己的
     * 历史（含旧链行）放行；前缀外=跨目录污染，返回该 Series UID——除非
     * 落在与本批 Study UID 建立关联的姊妹目录（已绑主目录/已 link 兄弟目录，
     * SharedStudyDirectoryService 同源查询）之下，同 Study 自己的历史行
     * 放行。sourceDocumentPath 为空的老行无法归因保守判污染（发布口径同款）。
     * 只查将被重建的 Series——只有它们进注册计划的取行集范围。调用点在
     * 重建出 Study UID 之后、任何台账写入之前（介质门禁/重建只读，零写入）。
     */
    private String foreignSuccessRowUid(SyncJob job, HospitalProfile profile, String prefix,
                                        String studyUid, java.util.Set<String> seriesUids) {
        List<String> sharedPrefixes = sharedStudyDirectories == null
                ? java.util.Collections.<String>emptyList()
                : sharedStudyDirectories.sharedStudyPrefixes(
                        job.getHospitalCode(), job.getSourceId(), studyUid, profile);
        for (String seriesUid : seriesUids) {
            for (Image360Record row : image360Repository.findByDomainAndSeries(
                    profile.getDomainId(), seriesUid)) {
                if (!row.isSuccessRow()) {
                    continue;
                }
                String path = row.getSourceDocumentPath();
                if (path == null || path.isEmpty()) {
                    return seriesUid;
                }
                if (path.startsWith(prefix)) {
                    continue;
                }
                boolean sibling = false;
                for (String shared : sharedPrefixes) {
                    if (path.startsWith(shared)) {
                        sibling = true;
                        break;
                    }
                }
                if (!sibling) {
                    return seriesUid;
                }
                log.info("接管 Series 成功行按共享 Study 姊妹目录归因放行: job={} "
                        + "series={} path={}", job.getId(), seriesUid, path);
            }
        }
        return null;
    }

    /**
     * 跨目录成功行终局（外审 F4-1）：注册计划按域+Series UID 全量取成功行，
     * 外目录行必混入计划——不隔离=错挂影像。零写入终局（调用点先于介质
     * 门禁与全部台账写入），文案归入归属冲突族，与发布链 DataConflict 计数
     * 终局同归宿但免整目录重下。
     */
    private AdoptionOutcome quarantineForeignSuccessRows(SyncJob job, SyncJobState entry,
                                                         String seriesUid, String traceId) {
        log.error("接管 Series 存在检查目录外成功行，终态 QUARANTINED: job={} series={} 入口态={} traceId={}",
                job.getId(), seriesUid, entry, traceId);
        ledgerWriter.toTerminal(job, entry, SyncJobState.QUARANTINED,
                "目录归属冲突：Series 在其他检查目录存在成功行，转人工裁决");
        eventRepository.record(job.getId(), job.getHospitalCode(),
                SyncEventTypes.JOB_STATE_CHANGED,
                "quarantined: cross-directory series success rows");
        return AdoptionOutcome.quarantined();
    }

    private static void refreshIdentityMetadata(SyncJob job, ParsedStudyMetadata metadata) {
        if (metadata == null) return;
        // 与 updateStudyMetadata 的 COALESCE(新值, 旧值) 一致；同轮剩余文件的
        // 文件级门禁/绑定裁决必须读取接管刚落库的身份，不能保留领取时的空快照。
        if (metadata.getPatientId() != null) job.setPatientId(metadata.getPatientId());
        if (metadata.getPatientName() != null) job.setPatientName(metadata.getPatientName());
        if (metadata.getPatientBirthDate() != null) job.setPatientBirthDate(metadata.getPatientBirthDate());
        if (metadata.getStudyDate() != null) job.setStudyDate(metadata.getStudyDate());
        if (metadata.getAccessionNumber() != null) job.setAccessionNumber(metadata.getAccessionNumber());
    }

    /**
     * 本地血缘重建：逐 Series 解析部署目录成品（零 FTP 成本）取 Series 级
     * DICOM 头；首个成功解析同时取检查级头与 Study UID。单 Series 至多试
     * {@link #PARSE_ATTEMPTS_PER_SERIES} 个文件（行序），全部失败不落该
     * Series 行（2026-09-21 外审 P1：降级行的 Study 归属不经任何防线校验，
     * 错归属无痕；缺行有痕，degraded 计数进事件）。Series 行 UID 取行集
     * （行 UID 权威，2026-09-22：旧链行集 UID 是 DWD/工具A 归属空间，与
     * 文件内设备 UID 属两套编号且 DWD 归属可异于文件内容——不比不换算，
     * 解析输出只供其余 Series 头与 Study 证据，形态失配计数进事件）。
     * 解析异常（含确定性硬失败）按该文件不可用处理；宽松决策的事件写入失败上抛重试。
     */
    private Reconstruction reconstructLineage(SyncJob job, HospitalProfile profile,
                                              String ftpCode,
                                              Map<String, List<Image360Record>> dicomRowsBySeries) {
        long startedNanos = System.nanoTime();
        String studyInstanceUid = null;
        ParsedStudyMetadata studyTags = null;
        List<ParsedSeriesMetadata> seriesRows = new ArrayList<ParsedSeriesMetadata>();
        List<ParsedStudyMetadata> studyHeaders = new ArrayList<>();
        TreeSet<String> distinctStudies = new TreeSet<String>();
        int degradedCount = 0;
        int uidFormMismatchCount = 0;
        for (Map.Entry<String, List<Image360Record>> seriesEntry
                : dicomRowsBySeries.entrySet()) {
            String seriesUid = seriesEntry.getKey();
            List<Image360Record> rows = seriesEntry.getValue();
            ParsedSeriesMetadata parsed = null;
            int attempts = Math.min(PARSE_ATTEMPTS_PER_SERIES, rows.size());
            for (int i = 0; i < attempts && parsed == null; i++) {
                DicomProcessingOutput output = parseQuietly(
                        fileLocator.locate(profile, rows.get(i)), profile);
                if (output == null || !output.isParseSucceeded()) {
                    continue;
                }
                ParsedDicomMetadata metadata = output.getMetadata();
                if (metadata == null || metadata.getStudyInstanceUid() == null
                        || metadata.getStudyInstanceUid().trim().isEmpty()) {
                    continue;
                }
                ParsedSeriesMetadata seriesTags = output.getSeriesTags();
                if (seriesTags == null) {
                    continue;
                }
                // 行 UID 权威（2026-09-22）：Series 行落库用行集 UID——旧链
                // 行是 DWD 归属空间（第 3 段恒换字面量 933），与文件设备 UID
                // 两套编号且 DWD 归属可异于文件内容，比对/换算都不可行；解析
                // 值只供其余 Series 头。形态失配计数留痕（uidFormMismatch）
                if (!seriesUid.equals(seriesTags.getSeriesInstanceUid())) {
                    uidFormMismatchCount++;
                }
                parsed = seriesTags.withFtpCode(ftpCode).withSeriesInstanceUid(seriesUid);
                // 各成功 Series 的 Study UID 全量入证据集（复审 F1）：
                // 只存首个会掩盖混装目录——第二个不同 UID 不比较不拒绝，
                // 两 Series 同落一个 job 后注册计划按 job 的 Study UID 归并
                distinctStudies.add(metadata.getStudyInstanceUid().trim());
                studyHeaders.add(output.getStudyTags());
                if (studyInstanceUid == null) {
                    studyInstanceUid = metadata.getStudyInstanceUid().trim();
                    studyTags = output.getStudyTags();
                }
            }
            if (parsed == null) {
                log.warn("存量接管 Series 本地解析失败，不落行: job={} series={} 尝试文件数={}",
                        job.getId(), seriesUid, attempts);
                degradedCount++;
                continue;
            }
            seriesRows.add(parsed);
        }
        boolean driftAccepted = studyInstanceUid != null
                && com.ykys.dicomparser.domain.policy.DirectoryStudyDriftPolicy
                    .toleratesMetadata(profile, job, studyHeaders)
                && (distinctStudies.size() > 1 || (job.getStudyInstanceUid() != null
                    && !job.getStudyInstanceUid().trim().isEmpty()
                    && !studyInstanceUid.equals(job.getStudyInstanceUid())));
        if (driftAccepted) {
            if (job.getStudyInstanceUid() == null || job.getStudyInstanceUid().trim().isEmpty()) {
                // 身份先于首绑持久化，失败重试不会留下只有 UID、没有身份依据的任务。
                if (!jobRepository.updateStudyMetadata(job.getId(), job.getClaimToken(), studyTags))
                    throw new ClaimLostException(StateTransitionResult.CLAIM_LOST,
                            "首次混装接管身份写入令牌失守");
                refreshIdentityMetadata(job, studyTags);
            } else {
                studyInstanceUid = job.getStudyInstanceUid();
            }
            eventRepository.record(job.getId(), job.getHospitalCode(),
                    SyncEventTypes.DOWNLOAD_STUDY_UID_DRIFT_ACCEPTED,
                    "phase=stock-adoption studyCount=" + distinctStudies.size());
        }
        return new Reconstruction(studyInstanceUid,
                studyTags != null && studyTags.isBlank() ? null : studyTags, studyHeaders, seriesRows,
                distinctStudies.size(), driftAccepted, degradedCount, uidFormMismatchCount,
                (System.nanoTime() - startedNanos) / 1000000L);
    }

    /** 独立解析一次旧链成品：规范化产物写临时文件即弃（只取头信息） */
    private DicomProcessingOutput parseQuietly(Path source, HospitalProfile profile) {
        if (source == null) {
            return null;
        }
        Path scratch = null;
        try {
            scratch = Files.createTempFile("stock-adopt-", ".dcm");
            return dicomProcessor.parseAndNormalize(source, scratch,
                    new TreeSet<String>(), profile);
        } catch (Exception e) {
            return null;
        } finally {
            if (scratch != null) {
                try {
                    Files.deleteIfExists(scratch);
                } catch (Exception ignored) {
                    // 临时文件清理失败不影响判定
                }
            }
        }
    }

    /** 同路径多行取最优证据：parse=1 > parse 留空 > 其他（失败边界行垫底） */
    private static Map<String, Image360Record> bestRowByPath(List<Image360Record> rows) {
        Map<String, Image360Record> best = new LinkedHashMap<String, Image360Record>();
        for (Image360Record row : rows) {
            String path = row.getSourceDocumentPath();
            if (path == null || path.isEmpty()) {
                continue;
            }
            Image360Record existing = best.get(path);
            if (existing == null) {
                best.put(path, row);
                continue;
            }
            // 同路径多行（旧链脏行形态）WARN 留痕：接管不经发布事务的
            // verifyNoExtraSuccessRows，重复行只在日志可见（外审 P1 附带）
            log.warn("接管证据同路径多行，取 parse 最优: path={} parse={}/{}", path,
                    existing.getParseStatus(), row.getParseStatus());
            if (parseRank(row.getParseStatus()) > parseRank(existing.getParseStatus())) {
                best.put(path, row);
            }
        }
        return best;
    }

    /** 完成判据（F1 类别口径）：解析类与 jpg 附件须 parse=1；其他现网文件容 1 或 NULL */
    private static boolean satisfiedBy(Integer parseStatus, FileCategory category) {
        boolean parseRequired = category.isDicomParseable()
                || category == FileCategory.IMAGE_ATTACHMENT;
        if (parseStatus != null && parseStatus == 1) {
            return true;
        }
        return parseStatus == null && !parseRequired;
    }

    private static int parseRank(Integer parseStatus) {
        if (parseStatus != null && parseStatus == 1) {
            return 2;
        }
        return parseStatus == null ? 1 : 0;
    }

    /**
     * 处理视图过滤（镜像 skipFailedArtifacts）：只剥喂给暂存处理的旧链已有行
     * 文件（视图收敛到 todo 集）；稳定判据与发布仍用调用方原始快照（过滤视图
     * 进 compare 会伪造"文件被删"的不稳定信号）。目录条目原样保留。
     */
    private static BatchSnapshot filterToTodo(BatchSnapshot before,
                                              java.util.Set<String> todoPaths) {
        SortedMap<RemoteFileKey, RemoteFileSnapshot> filtered = new TreeMap<RemoteFileKey, RemoteFileSnapshot>(
                Comparator.comparing(RemoteFileKey::toString));
        for (Map.Entry<RemoteFileKey, RemoteFileSnapshot> entry : before.getFiles().entrySet()) {
            RemoteFileSnapshot file = entry.getValue();
            if (!file.isDirectory() && !todoPaths.contains(
                    "/" + file.getKey().getRemoteRelativePath())) {
                continue;
            }
            filtered.put(entry.getKey(), file);
        }
        return new BatchSnapshot(before.getJobKey(), before.getRemoteStudyRoot(),
                filtered, before.getObservedAt());
    }

    private static String fileNameOf(String remoteRelativePath) {
        int slash = remoteRelativePath.lastIndexOf('/');
        return slash < 0 ? remoteRelativePath : remoteRelativePath.substring(slash + 1);
    }

    /** 重建产物：studyInstanceUid 为 null = 全部解析失败（seriesRows 为空，
     *  degradedCount = Series 总数）；studyEvidenceCount 为成功解析行 distinct
     *  Study UID 数，>1 = 混装目录证据；degradedCount/uidFormMismatchCount/
     *  elapsedMs 进事件 detail（观测面，外审 P3 + 2026-09-22 行 UID 权威批） */
    private static final class Reconstruction {
        final String studyInstanceUid;
        final ParsedStudyMetadata studyTags;
        final List<ParsedStudyMetadata> studyHeaders;
        final List<ParsedSeriesMetadata> seriesRows;
        final int studyEvidenceCount;
        final boolean driftAccepted;
        final int degradedCount;
        final int uidFormMismatchCount;
        final long elapsedMs;

        Reconstruction(String studyInstanceUid, ParsedStudyMetadata studyTags,
                       List<ParsedStudyMetadata> studyHeaders, List<ParsedSeriesMetadata> seriesRows,
                       int studyEvidenceCount, boolean driftAccepted,
                       int degradedCount, int uidFormMismatchCount, long elapsedMs) {
            this.studyInstanceUid = studyInstanceUid;
            this.studyTags = studyTags;
            this.studyHeaders = studyHeaders;
            this.seriesRows = seriesRows;
            this.studyEvidenceCount = studyEvidenceCount;
            this.driftAccepted = driftAccepted;
            this.degradedCount = degradedCount;
            this.uidFormMismatchCount = uidFormMismatchCount;
            this.elapsedMs = elapsedMs;
        }

        boolean isMixedStudyEvidence() {
            return studyEvidenceCount > 1 && !driftAccepted;
        }
    }

    /** 接管判定结果（见 {@link #tryAdopt}） */
    public static final class AdoptionOutcome {

        public enum Kind { PASS_THROUGH, WHOLE_ADOPTED, PARTIAL_FILTERED, QUARANTINED }

        private final Kind kind;
        private final BatchSnapshot processingSnapshot;
        private final String adoptedStudyUid;

        private AdoptionOutcome(Kind kind, BatchSnapshot processingSnapshot,
                                String adoptedStudyUid) {
            this.kind = kind;
            this.processingSnapshot = processingSnapshot;
            this.adoptedStudyUid = adoptedStudyUid;
        }

        static AdoptionOutcome passThrough() {
            return new AdoptionOutcome(Kind.PASS_THROUGH, null, null);
        }

        static AdoptionOutcome wholeExam() {
            return new AdoptionOutcome(Kind.WHOLE_ADOPTED, null, null);
        }

        static AdoptionOutcome partial(BatchSnapshot processingSnapshot,
                                       String adoptedStudyUid) {
            return new AdoptionOutcome(Kind.PARTIAL_FILTERED, processingSnapshot,
                    adoptedStudyUid);
        }

        static AdoptionOutcome quarantined() {
            return new AdoptionOutcome(Kind.QUARANTINED, null, null);
        }

        public boolean isWholeAdopted() {
            return kind == Kind.WHOLE_ADOPTED;
        }

        /** 批内多 Study 证据终局（已写 QUARANTINED，调用方按业务终局收尾） */
        public boolean isQuarantined() {
            return kind == Kind.QUARANTINED;
        }

        /** 混装接管后的处理视图；非混装形态为 null（调用方用原始快照） */
        public BatchSnapshot getProcessingSnapshot() {
            return processingSnapshot;
        }

        /** 混装接管本轮已验证绑定成功的 Study UID（未重建/未绑定时 null）——
         *  编排层失败投影的证据补全（外审 F4-2）：接管子集被剔出 staged，
         *  余文件全坏时批内 Study 证据需由此提供 */
        public String getAdoptedStudyUid() {
            return adoptedStudyUid;
        }
    }
}
