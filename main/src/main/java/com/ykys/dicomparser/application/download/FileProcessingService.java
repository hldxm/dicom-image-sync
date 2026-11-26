package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.support.SeriesCandidateIndex;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.DicomValidationException;
import com.ykys.dicomparser.common.TransferVerificationException;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.DicomProcessingOutput;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.ProcessingFailure;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.TaskStagingArea;
import com.ykys.dicomparser.domain.model.TransferReceipt;
import com.ykys.dicomparser.application.support.FtpEndpointResolver;
import com.ykys.dicomparser.domain.policy.DicomValidationPolicy;
import com.ykys.dicomparser.domain.policy.FileTypePolicy;
import com.ykys.dicomparser.hospital.HospitalAdapter;
import com.ykys.dicomparser.hospital.HospitalAdapterRegistry;
import com.ykys.dicomparser.port.DicomProcessor;
import com.ykys.dicomparser.port.RemoteFileRepository;
import com.ykys.dicomparser.port.StagingFileRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 暂存批处理服务（代码设计 6.7 / 6.3，v6）：对快照内全部普通文件执行
 * 分类 → 下载到任务私有 .part → 大小复核 → .ready → （DICOM）解析与
 * 规范化成品 → UID 门禁 → Series 归属 → 最终路径推导。
 *
 * <p>v6 归属=同目录已解析内容（6.3），处理分两阶段：
 * 先处理全部 DICOM 类（解析成功即按文件内实际 Series UID 登记进
 * SeriesCandidateIndex），再处理附件——附件按确定性归属（唯一候选=该候选，
 * 多候选=最小 Series UID；2026-09-20 xxx5 切换提速批，对齐旧链对目录内
 * 全部文件一律写归属行 series/ftp 的行形状），仅零候选（批内无已解析
 * Series）保持归属冲突。单文件失败不中断整批——以
 * StagedFileResult.failure 携带分类结果；InitialFtpException 等连接级异常
 * 原样上抛走 FTP 故障策略。
 *
 * <p>暂存跨尝试复用（2026-09-20 同批）：工作区按 jobKey 收养既有 trace 目录，
 * 同键 .ready 且大小与快照一致时跳过 FTP 重复传输（重试轮的全量重传在
 * 巨检查上是纯带宽浪费，xxx5 首日实测同一 MRI 检查每小时重传整目录）。
 *
 * <p>下载/解析流水分离（2026-09-28 提速）：全批一次分类/复用探测后，传输
 * 阶段按逐院 file-download-parallelism 并发（缺省 1 单会话顺序传输，零行为
 * 变化），解析/校验/注册仍主线程顺序——归属索引首见保留的确定性不受并发
 * 影响；失败行归属由阶段 3 批终复判统一，下载提前于解析不改变任何行结果。
 * 队列空（全复用/全忽略批）零会话（惰性建连契约保持）。
 */
@Service
public class FileProcessingService {

    private static final Logger log = LoggerFactory.getLogger(FileProcessingService.class);

    /** 并行传输工作池命名序号（每批临时池，线程名供生产线程 dump 定位） */
    private static final AtomicInteger TRANSFER_POOL_SEQ = new AtomicInteger();

    @org.springframework.beans.factory.annotation.Autowired
    private MultiSourceIdentityService multiSourceIdentity;

    private final RemoteFileRepository remoteFileRepository;
    private final StagingFileRepository stagingFileRepository;
    private final DicomProcessor dicomProcessor;
    private final FileTypePolicy fileTypePolicy;
    private final DicomValidationPolicy dicomValidationPolicy;
    private final HospitalAdapterRegistry adapterRegistry;
    private final FtpEndpointResolver endpointResolver;
    private final SyncSeriesRepository seriesRepository;
    private final SyncMetrics metrics;

    public FileProcessingService(RemoteFileRepository remoteFileRepository,
                                 StagingFileRepository stagingFileRepository,
                                 DicomProcessor dicomProcessor,
                                 FileTypePolicy fileTypePolicy,
                                 DicomValidationPolicy dicomValidationPolicy,
                                 HospitalAdapterRegistry adapterRegistry,
                                 FtpEndpointResolver endpointResolver,
                                 SyncSeriesRepository seriesRepository,
                                 SyncMetrics metrics) {
        this.remoteFileRepository = remoteFileRepository;
        this.stagingFileRepository = stagingFileRepository;
        this.dicomProcessor = dicomProcessor;
        this.fileTypePolicy = fileTypePolicy;
        this.dicomValidationPolicy = dicomValidationPolicy;
        this.adapterRegistry = adapterRegistry;
        this.endpointResolver = endpointResolver;
        this.seriesRepository = seriesRepository;
        this.metrics = metrics;
    }

    public List<StagedFileResult> processAll(SyncJob job, TaskStagingArea area,
                                             BatchSnapshot snapshot,
                                             HospitalProfile profile, String traceId) {
        HospitalAdapter adapter = adapterRegistry.forHospitalCode(profile.getHospitalCode());
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        if (discovery == null || isBlank(discovery.getFtpCode())) {
            throw new IllegalStateException("院未配置发现层 ftpCode: " + profile.getHospitalCode());
        }
        FtpEndpoint endpoint = endpointResolver.resolve(discovery.getFtpCode().trim());

        SeriesCandidateIndex candidates = new SeriesCandidateIndex();
        Map<String, StagedFileResult> byKey = new TreeMap<>();

        // 传输前置分类（2026-09-28 提速，下载/解析流水分离）：全批一次过——
        // 分类、建 .part 路径、复用探测；可复用直记传输产物，待下载进队列。
        // 传输与解析分两段后，解析期不再被单流传输串住；分类是名字+策略的
        // 纯函数，后续阶段重复调用结果一致
        Map<String, FileTransfer> transfers = new ConcurrentHashMap<>();
        Deque<TransferWork> pending = new ArrayDeque<>();
        Map<String, Path> verifiedReplicas = java.util.Collections.emptyMap();
        // 身份机器活跃的院探测已验证副本（含退役最后一个附加来源后仍已建立
        // 身份的院，2026-10-08 外审 R3）；服务未注入=手工构造测试形态
        if (multiSourceIdentity != null && !profile.isRewriteDicomOutput()) {
            if (multiSourceIdentity.lineageActive(profile)) {
                verifiedReplicas = multiSourceIdentity.reusableReplicas(job, profile, snapshot);
            } else {
                verifiedReplicas = multiSourceIdentity.verifiedImage360Replicas(job, profile, snapshot);
            }
            if (verifiedReplicas == null) {
                verifiedReplicas = java.util.Collections.emptyMap();
            }
            if (!verifiedReplicas.isEmpty()) {
                log.info("存量文件复用（跳过 FTP）: hospital={} job={} files={}",
                        profile.getHospitalCode(), job.getId(), verifiedReplicas.size());
            }
        }
        for (RemoteFileSnapshot file : snapshot.getFiles().values()) {
            if (file.isDirectory()) {
                continue;
            }
            String sourceName = fileNameOf(file.getKey().getRemoteRelativePath());
            if (fileTypePolicy.classify(sourceName, profile) == FileCategory.IGNORED) {
                log.debug("忽略清单命中，跳过: {} {}", traceId, file.getKey());
                continue;
            }
            Path partFile = stagingFileRepository.createPartPath(area, file.getKey());
            Path reusable = stagingFileRepository.findReusableReady(partFile, file.getSize());
            Path verified = verifiedReplicas.get(file.getKey().getRemoteRelativePath());
            if (reusable == null && verified != null) {
                try {
                    java.nio.file.Files.copy(verified, partFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    reusable = stagingFileRepository.markReady(partFile);
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("Cannot stage verified source replica", e);
                }
            }
            if (reusable != null) {
                log.debug("暂存成品复用（跳过传输）: {} {}", traceId, file.getKey());
                transfers.put(file.getKey().getRemoteRelativePath(),
                        FileTransfer.reused(partFile, reusable));
            } else {
                pending.add(new TransferWork(file, partFile));
            }
        }
        runTransfers(endpoint, pending, transfers, profile, traceId);

        // 阶段 1：DICOM 类先处理——解析成功即登记归属索引（6.3）
        for (RemoteFileSnapshot file : snapshot.getFiles().values()) {
            if (file.isDirectory()) {
                continue;
            }
            String sourceName = fileNameOf(file.getKey().getRemoteRelativePath());
            FileCategory category = fileTypePolicy.classify(sourceName, profile);
            if (category == FileCategory.IGNORED) {
                continue;
            }
            if (!category.isDicomParseable()) {
                continue; // 附件在阶段 2（依赖阶段 1 建好的归属索引）
            }
            byKey.put(file.getKey().getRemoteRelativePath(),
                    processDicom(job, file, transferOf(transfers, file), endpoint, sourceName,
                            category, candidates, profile, adapter, traceId));
        }

        // 阶段 1.5（2026-09-20 存量接管二期复审 F2）：批内无已解析 Series 时
        // 从本 job 的 sync_series 行集播种候选索引——混装接管剔除全部 DICOM
        // 后的纯附件剩余批，附件归属依据的是整批 DICOM 事实而非剩余子集，
        // 零候选会让必然成功的附件永陷归属冲突退避。正常链路零命中：
        // 首处理/重试轮发布前 sync_series 无本 job 行，追加轮批内自带
        // DICOM 候选（老文件仍在快照内被重新解析）。
        // 播种守卫（2026-09-21 复核加固）：行集无 Study UID 主线时不播种
        // ——混装接管解析全败落下的孤儿降级行（无首绑），被当作归属候选
        // 会让纯附件批零失败发布、把无身份 job 推进注册链永久等待。合法
        // 播种场景（接管成功分支先绑 UID、领取回读已绑值）UID 恒非空，
        // 守卫只拦孤儿形态；被拦批保持零候选走归属冲突响亮退避
        if (candidates.size() == 0) {
            String boundStudyUid = job.getStudyInstanceUid();
            if (boundStudyUid == null || boundStudyUid.trim().isEmpty()) {
                log.warn("行集无 Study UID 主线，跳过候选播种（附件保持零候选）: {}",
                        traceId);
            } else {
                for (ParsedSeriesMetadata rebuilt
                        : seriesRepository.findByJob(job.getId())) {
                    try {
                        candidates.register(rebuilt);
                    } catch (DataConflictException e) {
                        log.warn("接管 Series 候选播种冲突（跳过）: {} {} -> {}",
                                traceId, rebuilt.getSeriesInstanceUid(),
                                e.getMessage());
                    }
                }
            }
        }

        // 阶段 2：附件/其他现网文件——按归属索引候选唯一性归属
        for (RemoteFileSnapshot file : snapshot.getFiles().values()) {
            if (file.isDirectory()) {
                continue;
            }
            String sourceName = fileNameOf(file.getKey().getRemoteRelativePath());
            FileCategory category = fileTypePolicy.classify(sourceName, profile);
            if (category == FileCategory.IGNORED || category.isDicomParseable()) {
                continue;
            }
            byKey.put(file.getKey().getRemoteRelativePath(),
                    processAttachment(file, transferOf(transfers, file), endpoint, sourceName,
                            category, candidates, profile, adapter, traceId));
        }

        // 阶段 3：失败行归属复判（2026-09-11 灰度审查 P3）：阶段 1 按路径序
        // 迭代，失败行当场拍归属快照——坏文件排前（索引还空）与排后（兄弟
        // 文件已登记）归属结果不同，失败行是否落库随文件名排序漂移。统一改
        // 为以批终索引复判：确定性归属（唯一=该候选，多候选=最小 UID——与
        // 附件同权，2026-09-20 xxx5 切换提速批；旧链失败行同样携带目录归属
        // 行的 series），零候选不归属。仅复判传输/确定性非法/解析失败三类；
        // 门禁违例（UID 已读出但被判非法）与归属冲突行维持无归属——写向
        // 其它 Series 反而误导排障。
        Optional<ParsedSeriesMetadata> finalSole = candidates.deterministicCandidate();
        boolean finalSoleAttributed = finalSole.isPresent();
        for (Map.Entry<String, StagedFileResult> entry : byKey.entrySet()) {
            StagedFileResult result = entry.getValue();
            if (result.getFailure() == null
                    || !isReattributableFailure(result.getFailure())) {
                continue;
            }
            ParsedSeriesMetadata reattributed = finalSoleAttributed
                    ? finalSole.get() : null;
            boolean unchanged = reattributed == null
                    ? result.getAttributedSeries() == null
                    : reattributed.equals(result.getAttributedSeries());
            if (unchanged) {
                continue;
            }
            String sourceName = fileNameOf(result.getSource().getKey().getRemoteRelativePath());
            Path intendedFinal = reattributed == null ? null
                    : intendedFinal(adapter, profile, result.getSource(), endpoint,
                            reattributed, sourceName, result.getCategory());
            byKey.put(entry.getKey(), new StagedFileResult(result.getSource(),
                    result.getCategory(), result.isTransferSucceeded(),
                    result.isParseSucceeded(), result.getReadyPath(), intendedFinal,
                    result.getStagedSize(), result.getStagedSha256(),
                    result.getDicom(), result.getStudyTags(), result.getFailure(),
                    reattributed));
        }

        List<StagedFileResult> results = new ArrayList<>(byKey.values());
        recordTransferMetrics(profile.getHospitalCode(), results);
        return results;
    }

    /** 复判范围=解析前/解析中失败（索引快照顺序依赖的三类）；门禁违例与归属冲突不在其列 */
    private boolean isReattributableFailure(ProcessingFailure failure) {
        ProcessingFailure.Kind kind = failure.getKind();
        return kind == ProcessingFailure.Kind.TRANSFER_FAILED
                || kind == ProcessingFailure.Kind.DETERMINISTIC_INVALID
                || kind == ProcessingFailure.Kind.PARSE_FAILED;
    }

    /** 传输指标（13.2 一期）：按文件结果计成功/失败与字节数，不进任何业务表 */
    private void recordTransferMetrics(String hospitalCode, List<StagedFileResult> results) {
        for (StagedFileResult result : results) {
            String outcome = result.isTransferSucceeded() ? "success" : "failure";
            metrics.increment("sync_file_transfer_total",
                    "hospital=" + hospitalCode, "outcome=" + outcome,
                    "category=" + result.getCategory());
            if (result.isTransferSucceeded()) {
                metrics.add("sync_file_transfer_bytes_total", result.getStagedSize(),
                        "hospital=" + hospitalCode);
            }
        }
    }

    private StagedFileResult processDicom(SyncJob job, RemoteFileSnapshot file,
                                          FileTransfer transfer, FtpEndpoint endpoint,
                                          String sourceName, FileCategory category,
                                          SeriesCandidateIndex candidates,
                                          HospitalProfile profile, HospitalAdapter adapter,
                                          String traceId) {
        TreeSet<String> noPrefilter = new TreeSet<>();

        // 1. 传输失败（保持观察）：归属未定，确定性候选兜底记失败行
        //    （传输在解析前完成，失败行归属由阶段 3 以批终索引复判统一）
        if (transfer.isFailed()) {
            return transferFailedRow(file, transfer, category, sourceName, endpoint,
                    candidates, profile, adapter);
        }
        Path partFile = transfer.partFile;
        Path readyOriginal = transfer.readyPath;

        // 2. 解析 + 规范化成品 + 复读验证（确定性硬失败在此抛出）
        Path normalizedTarget = partFile.resolveSibling(
                partFile.getFileName().toString() + ".normalized");
        DicomProcessingOutput output;
        try {
            output = dicomProcessor.parseAndNormalize(readyOriginal, normalizedTarget,
                    noPrefilter, profile);
        } catch (DicomValidationException e) {
            log.warn("确定性硬失败（超限/复读失败等，保持观察）: {} {} -> {}",
                    traceId, file.getKey(), e.getMessage());
            Optional<ParsedSeriesMetadata> attributed = candidates.deterministicCandidate();
            return new StagedFileResult(file, category, true, false,
                    readyOriginal, intendedFinalOrNull(adapter, profile, file, endpoint, attributed, sourceName, category),
                    0L, null, null, null,
                    new ProcessingFailure(ProcessingFailure.Kind.DETERMINISTIC_INVALID, e.getMessage()),
                    attributed.orElse(null));
        }

        if (!output.isParseSucceeded()) {
            log.warn("解析失败（保持观察）: {} {} -> {}", traceId, file.getKey(), output.getFailureReason());
            Optional<ParsedSeriesMetadata> attributed = candidates.deterministicCandidate();
            return new StagedFileResult(file, category, true, false,
                    readyOriginal, intendedFinalOrNull(adapter, profile, file, endpoint, attributed, sourceName, category),
                    0L, null, null, null,
                    new ProcessingFailure(ProcessingFailure.Kind.PARSE_FAILED, output.getFailureReason()),
                    attributed.orElse(null));
        }

        // 3. UID 门禁（v6）：expectedStudyUid=台账已绑 UID（首绑前为 null，跳过比对由编排首绑）
        ParsedDicomMetadata metadata = output.getMetadata();
        // 宽松目录归属须在文件级门禁同步生效，否则 UID 漂移先被投影成失败，
        // 后续编排拿不到 studyTags，无法核对证据/发布文件。只豁免 Study 相等性；
        // 空 UID、Series 长度、SOP 等文件有效性门禁保持执行。
        String expectedStudy = com.ykys.dicomparser.domain.policy.DirectoryStudyDriftPolicy
                .permitsMetadata(profile, job, output.getStudyTags()) ? null : job.getStudyInstanceUid();
        List<String> violations = dicomValidationPolicy.validate(
                metadata, expectedStudy);
        if (!violations.isEmpty()) {
            ProcessingFailure failure = failureOf(violations);
            log.warn("UID 门禁违例（{}）: {} {} -> {}", failure.getKind(), traceId,
                    file.getKey(), violations);
            return new StagedFileResult(file, category, true, true,
                    output.getNormalizedFile(), null,
                    sizeOf(output.getNormalizedFile()), shaOf(output.getNormalizedFile()), metadata,
                    null, failure, null);
        }

        // 4. 干净成功：按文件内实际 UID 归属并登记索引（6.3）；
        //    Series 级字段来自解析头（4.7），端点码由发现配置补入
        ParsedSeriesMetadata attributed = output.getSeriesTags().withFtpCode(
                profile.getDiscovery().getFtpCode().trim());
        try {
            candidates.register(attributed);
        } catch (DataConflictException e) {
            // 字段冲突已在 register 内首见保留（WARN 观测），此处只剩端点码不一致/UID 缺失
            log.warn("Series 登记冲突（保持观察告警）: {} {} -> {}", traceId, file.getKey(), e.getMessage());
            return new StagedFileResult(file, category, true, true,
                    output.getNormalizedFile(), null,
                    sizeOf(output.getNormalizedFile()), shaOf(output.getNormalizedFile()), metadata,
                    null, new ProcessingFailure(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, e.getMessage()),
                    null);
        }
        return new StagedFileResult(file, category, true, true,
                output.getNormalizedFile(),
                intendedFinal(adapter, profile, file, endpoint, attributed, sourceName, category),
                sizeOf(output.getNormalizedFile()), shaOf(output.getNormalizedFile()), metadata,
                output.getStudyTags(), null, attributed);
    }

    private StagedFileResult processAttachment(RemoteFileSnapshot file,
                                               FileTransfer transfer, FtpEndpoint endpoint,
                                               String sourceName, FileCategory category,
                                               SeriesCandidateIndex candidates,
                                               HospitalProfile profile, HospitalAdapter adapter,
                                               String traceId) {
        long stagedSize;
        String stagedSha;
        // 传输失败与 DICOM 同口径（保持观察；归属由阶段 3 批终复判统一）
        if (transfer.isFailed()) {
            return transferFailedRow(file, transfer, category, sourceName, endpoint,
                    candidates, profile, adapter);
        }
        Path readyOriginal = transfer.readyPath;
        if (transfer.state == FileTransfer.State.REUSED) {
            stagedSize = sizeOf(readyOriginal);
            stagedSha = shaOf(readyOriginal);
        } else {
            // 本轮下载：字节数/摘要取传输回执真值
            stagedSize = transfer.receipt.getBytesTransferred();
            stagedSha = transfer.receipt.getSha256();
        }
        // 附件不解析（原样成品）；归属=确定性候选（6.3，2026-09-20 xxx5 切换
        // 提速批：多候选=最小 Series UID，行形状对齐旧链；零候选=批内无已解析
        // Series，仍按归属冲突保持观察）
        Optional<ParsedSeriesMetadata> attributed = candidates.deterministicCandidate();
        if (!attributed.isPresent()) {
            log.warn("附件归属无候选（保持观察告警）: {} {} 候选数=0", traceId, file.getKey());
            return new StagedFileResult(file, category, true, true,
                    readyOriginal, null,
                    stagedSize, stagedSha, null, null,
                    new ProcessingFailure(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT,
                            "附件归属无候选（候选数=0）"),
                    null);
        }
        if (candidates.size() > 1) {
            log.warn("附件归属多候选，按最小 Series UID 确定性归属: {} {} 候选数={}",
                    traceId, file.getKey(), candidates.size());
        }
        return new StagedFileResult(file, category, true, true,
                readyOriginal,
                intendedFinal(adapter, profile, file, endpoint, attributed.get(), sourceName, category),
                stagedSize, stagedSha, null,
                null, null, attributed.get());
    }

    /**
     * 纯附件停放视图（2026-09-30 全文件口径批）：批终零候选的归属冲突行
     * 改写为「下载成功、待注册停放」视图——清归属失败、补最终路径。附件
     * 无归属 Series，最终路径只经 HospitalAdapter 拼接（6.6 冻结契约：路径
     * 不依赖归属，attributed 传 null 不参与）。只改写非 DICOM 参与门禁类
     * （IMAGE_ATTACHMENT/OTHER_CURRENT）且失败为归属冲突、暂存成品在位的行；
     * 任一行不符（DICOM 分类混入＝可能真损坏、非归属冲突、成品缺失）返回
     * 空表，调用方退回原退避口径，不越权洗非附件失败。
     */
    public List<StagedFileResult> toAttachmentHoldView(SyncJob job, HospitalProfile profile,
                                                       List<StagedFileResult> staged,
                                                       String traceId) {
        HospitalAdapter adapter = adapterRegistry.forHospitalCode(profile.getHospitalCode());
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        if (discovery == null || isBlank(discovery.getFtpCode())) {
            throw new IllegalStateException("院未配置发现层 ftpCode: " + profile.getHospitalCode());
        }
        FtpEndpoint endpoint = endpointResolver.resolve(discovery.getFtpCode().trim());
        List<StagedFileResult> held = new ArrayList<>(staged.size());
        for (StagedFileResult file : staged) {
            if (file.getFailure() == null
                    || file.getFailure().getKind() != ProcessingFailure.Kind.ATTRIBUTION_CONFLICT
                    || file.getCategory().isDicomParseable()
                    || file.getCategory() == FileCategory.IGNORED
                    || file.getReadyPath() == null) {
                log.warn("纯附件停放视图构造放弃（存在不可停放行，退回退避口径）: {} {} 类别={} 失败={}",
                        traceId, file.getSource().getKey(), file.getCategory(),
                        file.getFailure() == null ? "无" : file.getFailure().getKind());
                return Collections.emptyList();
            }
            String sourceName = fileNameOf(file.getSource().getKey().getRemoteRelativePath());
            held.add(new StagedFileResult(file.getSource(), file.getCategory(), true, true,
                    file.getReadyPath(),
                    intendedFinal(adapter, profile, file.getSource(), endpoint,
                            null, sourceName, file.getCategory()),
                    file.getStagedSize(), file.getStagedSha256(), null, null, null, null));
        }
        return held;
    }

    /**
     * 归属冲突停放改写（2026-10-14 下载零容忍批）：失败=归属冲突且成品在位
     * 的行——字节已从 FTP 完整到手，只是目录锚与文件头归属对不上（UID 门禁
     * Study 不符/Series 登记冲突/附件零候选）——改写为「下载停放」行：清失败、
     * 补镜像最终路径（6.6 冻结契约：路径不依赖归属），注册暂缓待归属证据。
     * 非归属冲突失败（真损坏/传输失败/UID 缺失类门禁）原样保留走原投影口径，
     * 不越权洗非归属失败。路径推导抛异常的行防御性保留原失败行（宁可晚停放
     * 不误停放），WARN 留痕。remaining 与输入同序（未改写行原样、改写行剔除），
     * held 为改写后的停放行。
     */
    public AttributionHoldRewrite rewriteAttributionConflictsToHold(SyncJob job,
                                                                    HospitalProfile profile,
                                                                    List<StagedFileResult> staged,
                                                                    String traceId) {
        HospitalAdapter adapter = adapterRegistry.forHospitalCode(profile.getHospitalCode());
        HospitalProfile.DiscoverySettings discovery = profile.getDiscovery();
        if (discovery == null || isBlank(discovery.getFtpCode())) {
            throw new IllegalStateException("院未配置发现层 ftpCode: " + profile.getHospitalCode());
        }
        FtpEndpoint endpoint = endpointResolver.resolve(discovery.getFtpCode().trim());
        List<StagedFileResult> remaining = new ArrayList<>(staged.size());
        List<StagedFileResult> held = new ArrayList<>();
        for (StagedFileResult file : staged) {
            if (file.getFailure() == null
                    || file.getFailure().getKind() != ProcessingFailure.Kind.ATTRIBUTION_CONFLICT
                    || file.getCategory() == FileCategory.IGNORED
                    || file.getReadyPath() == null) {
                remaining.add(file);
                continue;
            }
            String sourceName = fileNameOf(file.getSource().getKey().getRemoteRelativePath());
            try {
                held.add(new StagedFileResult(file.getSource(), file.getCategory(), true, true,
                        file.getReadyPath(),
                        intendedFinal(adapter, profile, file.getSource(), endpoint,
                                null, sourceName, file.getCategory()),
                        file.getStagedSize(), file.getStagedSha256(), null, null, null, null));
            } catch (RuntimeException e) {
                log.warn("归属冲突停放路径推导失败，该行保持原失败口径: {} {} {}",
                        traceId, file.getSource().getKey(), e.getMessage());
                remaining.add(file);
            }
        }
        return new AttributionHoldRewrite(remaining, held);
    }

    /** 归属冲突停放改写结果：remaining=未改写行（原序），held=改写后的停放行 */
    public static final class AttributionHoldRewrite {
        private final List<StagedFileResult> remaining;
        private final List<StagedFileResult> held;

        AttributionHoldRewrite(List<StagedFileResult> remaining, List<StagedFileResult> held) {
            this.remaining = remaining;
            this.held = held;
        }

        public List<StagedFileResult> getRemaining() {
            return remaining;
        }

        public List<StagedFileResult> getHeld() {
            return held;
        }
    }

    /** 传输失败行（保持观察）：归属按确定性候选兜底，阶段 3 批终复判统一改写 */
    private StagedFileResult transferFailedRow(RemoteFileSnapshot file, FileTransfer transfer,
                                               FileCategory category, String sourceName,
                                               FtpEndpoint endpoint,
                                               SeriesCandidateIndex candidates,
                                               HospitalProfile profile, HospitalAdapter adapter) {
        Optional<ParsedSeriesMetadata> attributed = candidates.deterministicCandidate();
        return new StagedFileResult(file, category, false, false,
                null, intendedFinalOrNull(adapter, profile, file, endpoint, attributed, sourceName, category),
                0L, null, null, null,
                new ProcessingFailure(ProcessingFailure.Kind.TRANSFER_FAILED, transfer.failureReason),
                attributed.orElse(null));
    }

    /**
     * 传输阶段（2026-09-28 提速，下载/解析流水分离）：缺省 1 单会话顺序传输
     * （一批一会话不变）；&gt;1 按院旋钮开多条会话并发取文件——每工作线程
     * 独占一条会话（5.3 属主约束），队列空=零会话（惰性建连契约：全复用/
     * 全忽略批连会话对象都不建）。单文件传输失败只记失败行保持观察；
     * 连接级异常（登录失败等）停取新文件、整批上抛走 FTP 故障策略
     * （与单会话路径同口径；已在传输中的文件必跑完）。
     */
    private void runTransfers(FtpEndpoint endpoint, Deque<TransferWork> pending,
                              Map<String, FileTransfer> transfers,
                              HospitalProfile profile, String traceId) {
        if (pending.isEmpty()) {
            return;
        }
        int parallelism = profile.getFileDownloadParallelism() <= 1
                ? 1 : profile.getFileDownloadParallelism();
        if (parallelism == 1) {
            try (RemoteFileRepository.DownloadSession downloadSession =
                         remoteFileRepository.openDownloadSession(endpoint)) {
                drainTransferQueue(downloadSession, pending, transfers, traceId, null);
            }
            return;
        }
        Queue<TransferWork> queue = new ConcurrentLinkedDeque<>(pending);
        final AtomicReference<RuntimeException> batchFailure = new AtomicReference<>();
        final int poolSeq = TRANSFER_POOL_SEQ.incrementAndGet();
        final AtomicInteger threadSeq = new AtomicInteger();
        ThreadFactory threadFactory = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable,
                        "file-transfer-" + poolSeq + "-" + threadSeq.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(parallelism, threadFactory);
        final CountDownLatch done = new CountDownLatch(parallelism);
        for (int i = 0; i < parallelism; i++) {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    try (RemoteFileRepository.DownloadSession downloadSession =
                                 remoteFileRepository.openDownloadSession(endpoint)) {
                        drainTransferQueue(downloadSession, queue, transfers, traceId,
                                batchFailure);
                    } catch (RuntimeException e) {
                        // 连接级异常整批失败（与单会话上抛同口径），首个胜出
                        batchFailure.compareAndSet(null, e);
                    } finally {
                        done.countDown();
                    }
                }
            });
        }
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并行传输被中断", e);
        } finally {
            pool.shutdownNow();
        }
        RuntimeException failure = batchFailure.get();
        if (failure != null) {
            throw failure;
        }
    }

    /** 逐文件传输并记录产物；传输验证失败记失败行保持观察，连接级异常上抛 */
    private void drainTransferQueue(RemoteFileRepository.DownloadSession downloadSession,
                                     Queue<TransferWork> queue,
                                     Map<String, FileTransfer> transfers, String traceId,
                                     AtomicReference<RuntimeException> stopFlag) {
        TransferWork work;
        while ((stopFlag == null || stopFlag.get() == null)
                && (work = queue.poll()) != null) {
            String key = work.file.getKey().getRemoteRelativePath();
            try {
                TransferReceipt receipt = downloadSession.download(work.file, work.partFile);
                stagingFileRepository.verifySize(work.partFile, work.file.getSize());
                Path ready = stagingFileRepository.markReady(work.partFile);
                transfers.put(key, FileTransfer.downloaded(work.partFile, ready, receipt));
            } catch (TransferVerificationException e) {
                log.warn("传输失败（保持观察）: {} {} -> {}", traceId, work.file.getKey(), e.getMessage());
                transfers.put(key, FileTransfer.failed(work.partFile, e.getMessage()));
            }
        }
    }

    /** 前置分类覆盖全部非忽略文件，这里只做存在性防御（缺产物=流水分离装配错误） */
    private static FileTransfer transferOf(Map<String, FileTransfer> transfers,
                                           RemoteFileSnapshot file) {
        FileTransfer transfer = transfers.get(file.getKey().getRemoteRelativePath());
        if (transfer == null) {
            throw new IllegalStateException("文件缺传输产物（前置分类遗漏）: "
                    + file.getKey().getRemoteRelativePath());
        }
        return transfer;
    }

    // ==================== 值对象 ====================

    /** 待传输工作项（前置分类产物：快照条目 + .part 目标路径） */
    private static final class TransferWork {

        final RemoteFileSnapshot file;
        final Path partFile;

        TransferWork(RemoteFileSnapshot file, Path partFile) {
            this.file = file;
            this.partFile = partFile;
        }
    }

    /** 单文件传输结果：REUSED=复用既有 .ready；DOWNLOADED=本轮下载完成；FAILED=传输失败（保持观察） */
    private static final class FileTransfer {

        enum State { REUSED, DOWNLOADED, FAILED }

        final State state;
        final Path partFile;
        final Path readyPath;
        final TransferReceipt receipt;
        final String failureReason;

        private FileTransfer(State state, Path partFile, Path readyPath,
                             TransferReceipt receipt, String failureReason) {
            this.state = state;
            this.partFile = partFile;
            this.readyPath = readyPath;
            this.receipt = receipt;
            this.failureReason = failureReason;
        }

        static FileTransfer reused(Path partFile, Path readyPath) {
            return new FileTransfer(State.REUSED, partFile, readyPath, null, null);
        }

        static FileTransfer downloaded(Path partFile, Path readyPath, TransferReceipt receipt) {
            return new FileTransfer(State.DOWNLOADED, partFile, readyPath, receipt, null);
        }

        static FileTransfer failed(Path partFile, String reason) {
            return new FileTransfer(State.FAILED, partFile, null, null, reason);
        }

        boolean isFailed() {
            return state == State.FAILED;
        }
    }

    /** 门禁违例映射：SOP 空→-22 候选；Series UID 空/非法→v6 UNPARSEABLE 候选；其余归属冲突 */
    private ProcessingFailure failureOf(List<String> violations) {
        for (String violation : violations) {
            if (violation.contains("-22 候选")) {
                return new ProcessingFailure(ProcessingFailure.Kind.BLANK_SOP_UID, join(violations));
            }
        }
        for (String violation : violations) {
            if (violation.contains("Series UID")) {
                return new ProcessingFailure(ProcessingFailure.Kind.SERIES_UID_INVALID, join(violations));
            }
        }
        return new ProcessingFailure(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT, join(violations));
    }

    private String normalizedEndpointRoot(FtpEndpoint endpoint) {
        String root = endpoint.getRemoteRoot();
        if (root == null || root.trim().isEmpty() || "/".equals(root.trim())) {
            return "/";
        }
        return "/" + root.replace('\\', '/').replaceAll("^/+", "").replaceAll("/+$", "").trim();
    }

    private Path intendedFinalOrNull(HospitalAdapter adapter, HospitalProfile profile,
                                     RemoteFileSnapshot file, FtpEndpoint endpoint,
                                     Optional<ParsedSeriesMetadata> attributed, String sourceName,
                                     FileCategory category) {
        return attributed.isPresent()
                ? intendedFinal(adapter, profile, file, endpoint, attributed.get(), sourceName, category)
                : null;
    }

    /**
     * 最终路径推导（6.6 只经 HospitalAdapter）：检查根=快照条目携带的绝对扫描根
     * （与旧 DWD SERIESPATH 同形，含端点根前缀），文件绝对路径=端点根+键相对路径，
     * 剥检查根前缀得相对路径，文件名段替换为现网改名契约结果，再交适配器拼接。
     */
    private Path intendedFinal(HospitalAdapter adapter, HospitalProfile profile,
                               RemoteFileSnapshot file, FtpEndpoint endpoint,
                               ParsedSeriesMetadata attributed,
                               String sourceName, FileCategory category) {
        String seriesRoot = file.getSeriesPath();
        String base = normalizedEndpointRoot(endpoint);
        String absoluteFile = ("/".equals(base) ? "" : base) + "/"
                + file.getKey().getRemoteRelativePath();
        if (seriesRoot == null || seriesRoot.isEmpty()
                || (!absoluteFile.startsWith(seriesRoot + "/") && !absoluteFile.equals(seriesRoot))) {
            // 段边界判断："/a" 不是 "/ab/x" 的祖先
            throw new IllegalStateException("远端文件不在检查根之下: " + absoluteFile
                    + " 根=" + seriesRoot);
        }
        String under = absoluteFile.substring(seriesRoot.length());
        while (under.startsWith("/")) {
            under = under.substring(1);
        }
        String finalName = adapter.normalizeFinalFileName(sourceName, category);
        int slash = under.lastIndexOf('/');
        String renamedRelative = slash < 0 ? finalName : under.substring(0, slash + 1) + finalName;
        return adapter.resolveFinalAbsolutePath(profile, seriesRoot, attributed, renamedRelative);
    }

    private long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (java.io.IOException e) {
            throw new UncheckedIOException("暂存成品大小读取失败: " + file, e);
        }
    }

    private String shaOf(Path file) {
        return stagingFileRepository.sha256(file);
    }

    private String fileNameOf(String remoteRelativePath) {
        int slash = remoteRelativePath.lastIndexOf('/');
        return slash < 0 ? remoteRelativePath : remoteRelativePath.substring(slash + 1);
    }

    private String join(List<String> violations) {
        StringBuilder sb = new StringBuilder();
        for (String violation : violations) {
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append(violation);
        }
        return sb.toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
