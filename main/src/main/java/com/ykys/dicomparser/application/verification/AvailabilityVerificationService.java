package com.ykys.dicomparser.application.verification;

import com.ykys.dicomparser.application.registration.OracleRegistrationTransaction;
import com.ykys.dicomparser.application.registration.RegisteredFileLocator;
import com.ykys.dicomparser.application.registration.PublishedImageResolver;
import com.ykys.dicomparser.application.registration.RegistrationAlertPublisher;
import com.ykys.dicomparser.application.support.StatusMessageFormatter;
import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.config.SyncVerificationProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.MessageUpdateResult;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.RegistrationPlan;
import com.ykys.dicomparser.application.registration.ExistingOracleRegistrationProof;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.domain.model.UkClaimRecord;
import com.ykys.dicomparser.domain.model.VerificationLevel;
import com.ykys.dicomparser.domain.model.VerificationResult;
import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.OracleRegistrationRepository;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.UkClaimLedgerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 只读可见性验证（代码设计 12 章 / 18.8，v6）：REGISTERED = "Oracle 注册完成"，
 * 是否可调阅由分级验证回答——accepted 只存在于验证结果/指标/告警/验证备注，
 * 绝不回退 REGISTERED、不改状态与其余列；验证失败仅在 sync_job.verify_remark
 * 写固定前缀备注（复核通过自动清除），供运维 SQL 定位（9.3）。
 *
 * <p>v6 验证期望源全部自有（不再读 DWD）：DATABASE 以注册计划（台账行集）
 * 为期望；PATH 以 image360 为期望——与 Oracle 实际行集独立对比，才有检测力。
 * 入口：注册 CAS REGISTERING→REGISTERED 命中后立即异步触发（verifyAsync）；
 * 定期抽样复核由 PR-V5 在台账 REGISTERED 上重建。验证失败同步写
 * sync_event(availability.verify.failed)。
 *
 * <p>验证失败告警（hospital/job/studyUid 短码/reportId/traceId/等级）
 * 并写验证备注，不记录患者姓名、患者 ID 与完整 DICOM 数据。
 * 查询异常按未通过处理并告警（备注措辞区分"验证查询异常"）。
 */
@Service
public class AvailabilityVerificationService {

    private static final Logger log = LoggerFactory.getLogger(AvailabilityVerificationService.class);

    private final SyncVerificationProperties properties;
    private final OracleRegistrationRepository oracleRepository;
    private final Image360Repository image360Repository;
    private final SyncSeriesRepository seriesRepository;
    private final SyncJobRepository jobRepository;
    private final SyncEventRepository eventRepository;
    private final RegistrationAlertPublisher alertPublisher;
    private final StatusMessageFormatter messageFormatter;
    private final SyncMetrics metrics;
    private final ThreadPoolTaskExecutor verificationExecutor;
    private final RegisteredFileLocator fileLocator;
    private final PublishedImageResolver publishedImages;
    private final UkClaimLedgerRepository ukClaimLedger;

    public AvailabilityVerificationService(SyncVerificationProperties properties,
                                           OracleRegistrationRepository oracleRepository,
                                           Image360Repository image360Repository,
                                           SyncSeriesRepository seriesRepository,
                                           SyncJobRepository jobRepository,
                                           SyncEventRepository eventRepository,
                                           RegistrationAlertPublisher alertPublisher,
                                           StatusMessageFormatter messageFormatter,
                                           SyncMetrics metrics,
                                           @Qualifier("syncVerificationExecutor") ThreadPoolTaskExecutor verificationExecutor,
                                           RegisteredFileLocator fileLocator,
                                           PublishedImageResolver publishedImages,
                                           UkClaimLedgerRepository ukClaimLedger) {
        this.properties = properties;
        this.oracleRepository = oracleRepository;
        this.image360Repository = image360Repository;
        this.seriesRepository = seriesRepository;
        this.jobRepository = jobRepository;
        this.eventRepository = eventRepository;
        this.alertPublisher = alertPublisher;
        this.messageFormatter = messageFormatter;
        this.metrics = metrics;
        this.verificationExecutor = verificationExecutor;
        this.fileLocator = fileLocator;
        this.publishedImages = publishedImages;
        this.ukClaimLedger = ukClaimLedger;
    }

    /** 注册成功后异步触发；任何异常不得影响已完成的注册结果 */
    public void verifyAsync(SyncJob job, HospitalProfile profile,
                            RegistrationPlan plan, String traceId) {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            verificationExecutor.execute(() -> {
                try {
                    verifyWithPlan(job, profile, plan, traceId);
                } catch (RuntimeException e) {
                    log.error("注册后验证执行异常: job={} {}", job.getId(), e.getMessage(), e);
                }
            });
        } catch (RuntimeException e) {
            log.warn("注册后验证提交失败（不影响注册结果）: job={} {}", job.getId(), e.getMessage());
        }
    }

    /**
     * 注册后立即触发：Series 期望取注册计划（台账行集），影像期望仍取 image360。
     * 变换档（2026-09-24 写侧转化批）：注册事务把插入路径的计划行对象改写为
     * 落库字面值，计划不再承载文件真值——期望改取台账行集（恒真值，与周期
     * 复核同源）；未配变换计划即真值，维持零额外查询的原路径。
     */
    void verifyWithPlan(SyncJob job, HospitalProfile profile,
                        RegistrationPlan plan, String traceId) {
        if (plan.getTransform() == null) {
            List<String> seriesUids = new ArrayList<String>();
            for (Series series : plan.getSeries()) {
                seriesUids.add(series.getSeriesInstanceUid());
            }
            verifyExpectation(job, profile, seriesUids, profile.getVerificationLevel(), traceId);
            return;
        }
        verifyRegistered(job, profile, traceId);
    }

    /**
     * 核心核对（全部只读）：
     * DATABASE——Study 1 行（锚定形态直查 0 行时经期望 Series 行归属反查
     *           锚定检查行，形态等价门禁，见 resolveAnchoredStudy）；
     *           每个期望 Series UID 恰 1 行且归属该 Study；
     * PATH——image360 成功 dcm 行（独立期望源）与 Oracle 行的
     *        path/name/storage 逐一一致；
     * FILE——最终文件存在、可读、大小 > 0。
     * VIEWER 无探针按 FILE 执行并注明。期望外的 Oracle 多余行不判失败
     * （历史遗留重复行不影响调阅，检测留给注册事务的归属校验）。
     * 变换孪生合并档（2026-09-30）：期望键是孪生字面而注册锚定真值空间时，
     * 按成对真值键补查（「孪生真值Series命中」）——与注册事务同一归属裁定。
     * B7-2（2026-09-30 0015 复核）：Study 锚定与逐 Series 验证共用
     * resolveSeriesRows 同一身份解析链（锚定遍历全部期望键），验证结论
     * 不依赖 sync_series 字符串排序。
     */
    VerificationResult verifyExpectation(SyncJob job, HospitalProfile profile,
                                         List<String> seriesUids, VerificationLevel declared,
                                         String traceId) {
        VerificationLevel executed = declared == VerificationLevel.VIEWER
                ? VerificationLevel.FILE : declared;
        String reportId = shortReportId();
        List<String> failures = new ArrayList<String>();
        List<String> notes = new ArrayList<String>();
        if (declared == VerificationLevel.VIEWER) {
            notes.add("VIEWER探针未接入，按FILE执行");
        }
        String domainId = profile.getDomainId();
        String finalRoot = profile == null ? null : profile.getFinalRoot();
        String hospital = profile.getHospitalCode();
        // 变换档（2026-09-24 写侧转化批）：注册落库的是变换值（Series 933 形/
        // Study 936 形），期望仍是台账真值——Series/锚定反查按真值 0 行时用
        // 变换值再查；image360 期望源恒按真值（台账即真值）
        OracleWriteTransform transform = OracleWriteTransform.from(profile);
        // keep-old dcm（2026-10 扩展批）：字面桶期望行的检查根前缀（发现根+
        // 检查根，端点根口径——与发布面 extra-success 归因同一换算）
        String examRootPrefix = "/" + StudyDirectoryPolicy.prependDiscoveryRoot(
                profile.getDiscovery() == null ? null
                        : profile.getDiscovery().getDiscoveryRoot(),
                job.getRemoteStudyRoot()) + "/";

        try {
            // 认领影像挂他检查名下：按 SOP 验在场，FILE 核验保留 Oracle 实际行，
            // 不套本检查归属/路径。全认领的 Study/Series 空缺信号在循环后裁决。
            Set<String> claimedSops = loadClaimedSops(job.getId());
            if (!claimedSops.isEmpty()) {
                Map<String, List<Image>> claimedOracleBySop = new LinkedHashMap<String, List<Image>>();
                for (Image row : oracleRepository.findImagesBySopInstanceUids(
                        new ArrayList<String>(claimedSops))) {
                    if (claimedSops.contains(row.getSopInstanceUid())) {
                        claimedOracleBySop.computeIfAbsent(row.getSopInstanceUid(),
                                key -> new ArrayList<Image>()).add(row);
                    }
                }
                if (claimedOracleBySop.size() == claimedSops.size()) {
                    notes.add("uk认领在场核验通过 " + claimedSops.size() + " 影像");
                } else {
                    for (String sop : claimedSops) {
                        if (!claimedOracleBySop.containsKey(sop)) {
                            failures.add("认领影像Oracle缺行 sop=" + shortUid(sop));
                        }
                    }
                }
                if (profile.isReuseExistingOracleRegistration()) {
                    Study expectedStudy = new Study();
                    expectedStudy.setHospitalId(profile.getOracleHospitalId());
                    expectedStudy.setPatientId(job.getPatientId());
                    try {
                        new ExistingOracleRegistrationProof(oracleRepository).verify(
                                expectedStudy, transform, claimedSops, claimedOracleBySop);
                    } catch (ContractViolationException e) {
                        failures.add("复用登记关联核验失败：" + e.getMessage());
                    }
                }
                // claimed-elsewhere 可保留与 MySQL 副本不同的 Oracle 路径；SOP
                // 唯一不能证明两库指向同一文件。只能检查 Oracle 实际保留资产，
                // 行不唯一或本地存储/路径映射未知时明确记未验证，不择一或猜路径。
                if (executed.includes(VerificationLevel.FILE)) {
                    int unverifiedFiles = 0;
                    for (String sop : claimedSops) {
                        List<Image> oracleRows = claimedOracleBySop.get(sop);
                        if (oracleRows == null) {
                            continue; // Oracle 缺行已响亮，不重复核文件
                        }
                        if (oracleRows.size() != 1) {
                            unverifiedFiles++;
                            continue;
                        }
                        Path absolute = fileLocator.locateOracle(profile, oracleRows.get(0));
                        if (absolute == null) {
                            unverifiedFiles++;
                            continue;
                        }
                        if (!fileLocator.isReadableFile(absolute)) {
                            failures.add("认领影像对手文件缺失或不可读 sop="
                                    + shortUid(sop));
                        } else {
                            try {
                                if (Files.size(absolute) <= 0) {
                                    failures.add("认领影像对手文件大小为0 sop="
                                            + shortUid(sop));
                                }
                            } catch (java.io.IOException e) {
                                failures.add("认领影像对手文件大小读取失败 sop="
                                        + shortUid(sop));
                            }
                        }
                    }
                    if (unverifiedFiles > 0) {
                        notes.add("认领影像文件级核验未完成 " + unverifiedFiles
                                + " 影像（Oracle行不唯一/存储或路径契约外）");
                    }
                }
            }
            // 空缺型结构失败（Study/Series 行数=0）延后裁决：全认领形态下本检查
            // Oracle 合法零行，不判失败；非全认领（含无认领）维持原口径
            List<String> absenceFailures = new ArrayList<String>();
            int unclaimedExpectationRows = 0;

            // ===== DATABASE：Study / Series 行集与归属 =====
            Map<String, List<Image360Record>> proven = null;
            // 已建立身份的院退役最后一个附加来源后仍走身份解析（2026-10-08 外审 R3）
            if (publishedImages.appliesTo(profile)) {
                proven = new LinkedHashMap<>();
                for (String uid : seriesUids) {
                    List<Image360Record> resolved = publishedImages.resolve(job, profile, uid);
                    if (resolved != null) proven.put(uid, resolved);
                }
            }
            String studyUid = job.getStudyInstanceUid();
            // 归属裁决与逐影像核验共用同一份准入行；无合格影像的历史系列
            // 不在注册计划中，不能用它的旧空壳决定本次影像的检查归属。
            Map<String, List<Image360Record>> expectations = new LinkedHashMap<>();
            for (String uid : seriesUids) {
                expectations.put(uid, expectationImages(uid, seriesUids, transform,
                        domainId, examRootPrefix, proven));
            }
            // v3.73（外审 R2/R3）：逐系列身份解析一次收齐（直查→变换→孪生
            // →SOP 锚定），锚定反查与归属裁决共用同一解析结果——容忍与否
            // 不再取决于「经哪个查询分支命中」（直查命中与 SOP 锚定同判）
            Map<String, SeriesLookup> lookups = new LinkedHashMap<String, SeriesLookup>();
            for (String uid : seriesUids) {
                lookups.put(uid, resolveSeriesRows(uid, seriesUids, transform,
                        domainId, examRootPrefix, studyUid, proven));
            }
            // v3.74（外审 R3）：全量认领系列（该系列全部准入期望 SOP 均在认领
            // 台账）按认领资产规则另行核验（方法头在场核验＋对手文件核验），
            // 不参与锚定选择与本检查归属裁决——否则契约允许的「全量认领、
            // 自有结构零行」形态（周期复核正常形态）被误报 Series归属不符
            // 且不自愈。无合格影像的系列同样不提供归属锚点；混合系列照常
            // 参与。这里只排除归属证据，逐系列结构、身份及文件检查仍执行。
            Set<String> nonAttributingSeries = nonAttributingSeriesUids(expectations, claimedSops);
            boolean fullyReused = profile.isReuseExistingOracleRegistration()
                    && !claimedSops.isEmpty() && nonAttributingSeries.containsAll(seriesUids);
            List<Study> studies = oracleRepository.findStudiesByInstanceUid(studyUid);
            boolean studyFromDirectQuery = !studies.isEmpty();
            if (studies.isEmpty() && !seriesUids.isEmpty()) {
                // 锚定形态（外审 U2）：注册事务锚定复用旧 Study 时，Oracle 检查
                // 行是旧链 936 形 UID、job 绑的是文件真值——直查恒 0 行，逐次
                // 验证与周期复核全误报。经期望 Series 行归属反查锚定检查行，
                // 形态等价才认（与注册锚定前置同一判据）；反查不到/不等价维持
                // 原失败（真缺行或跨检查污染，正确的失败信号）。
                // B7-2（2026-09-30 0015 复核）：反查遍历全部期望键并共用逐
                // Series 的同一身份解析（直查→变换→孪生成对）——锚定不得只
                // 吃首项，验证结论不得依赖 sync_series 的字符串排序
                Study anchored = resolveAnchoredStudy(lookups, nonAttributingSeries, studyUid,
                        seriesUids, transform, domainId, examRootPrefix, proven);
                if (anchored != null) {
                    studies = Collections.singletonList(anchored);
                    // v3.70：锚定经影像全集证据容忍（非形态等价∨窄通道）时备注
                    // 留痕，与注册锚定三态日志同一口径
                    boolean anchoredTolerated = !OracleRegistrationTransaction.formEquivalentStudyUid(
                            studyUid, anchored.getStudyInstanceUid())
                            && !OracleRegistrationTransaction.narrowChannelApplicable(studyUid);
                    notes.add("锚定检查验证 uid=" + shortUid(anchored.getStudyInstanceUid())
                            + (anchoredTolerated ? "（形态不等价容忍）" : ""));
                }
            }
            if (studies.size() != 1 && !fullyReused) {
                if (studies.isEmpty()) {
                    absenceFailures.add("Study行数=" + studies.size());
                } else {
                    failures.add("Study行数=" + studies.size());
                }
            }
            Integer studyId = studies.isEmpty() ? null : studies.get(0).getCommonStudyId();

            // ===== 归属统一裁决（v3.73 外审 R2/R3；v3.74 补全体统一与认领排除）=====
            // 系列行挂的检查与验证参照 Study 不一致时，容忍不再取决于「经哪个
            // 查询分支命中」：参照来自 job 直查时，统一按「形态不等价（modeB
            // 源头不一致）∧非窄通道∧该系列影像全集证据（sopsFullyOnEntity，
            // 与注册认领同一判据）」判容忍——直查命中的系列（R3）与 SOP 锚定
            // 命中的系列（v3.72）同判。放行要求全体非认领系列共同支持同一个
            // 实际检查：容忍系列自身锚定同一检查、该检查行唯一在场且行 ID
            // 与系列挂接一致（v3.74 外审 R2），并且不与匹配参照检查的本检查
            // 系列混存（own＋tolerated＝期望内跨检查分裂，注册锚定环同判
            // 拒绝，v3.74 外审 R1）；分裂/缺行/多行/ID 不符逐系列响亮。参照
            // 来自锚定解析（job 直查空）时注册已锚定单一检查，异检查系列
            // 响亮；直查/变换/孪生命中与多行等不确定信号维持原口径。全量
            // 认领系列和无合格影像的系列不进本裁决（见 nonAttributingSeriesUids）
            List<String> toleratedSeriesUids = new ArrayList<String>();
            Series toleratedAnchor = null;
            boolean toleratedSplit = false;
            boolean ownSeriesPresent = false;
            if (studyId != null) {
                for (Map.Entry<String, SeriesLookup> entry : lookups.entrySet()) {
                    if (nonAttributingSeries.contains(entry.getKey())) {
                        continue;
                    }
                    SeriesLookup lookup = entry.getValue();
                    if (lookup.rows.size() != 1) {
                        continue;
                    }
                    Series row = lookup.rows.get(0);
                    if (studyId.equals(row.getCommonStudyId())) {
                        ownSeriesPresent = true;
                        continue;
                    }
                    if (!studyFromDirectQuery
                            || OracleRegistrationTransaction.formEquivalentStudyUid(
                                    studyUid, row.getStudyInstanceUid())
                            || OracleRegistrationTransaction.narrowChannelApplicable(studyUid)
                            || !sopsFullyOnEntity(entry.getKey(), seriesUids, transform,
                                    domainId, examRootPrefix, proven, row.getCommonSeriesId())) {
                        failures.add("Series归属不符 uid=" + shortUid(entry.getKey()));
                        continue;
                    }
                    if (toleratedAnchor == null) {
                        toleratedAnchor = row;
                    } else if (!Objects.equals(toleratedAnchor.getStudyInstanceUid(),
                            row.getStudyInstanceUid())
                            || !Objects.equals(toleratedAnchor.getCommonStudyId(),
                                    row.getCommonStudyId())) {
                        toleratedSplit = true;
                    }
                    toleratedSeriesUids.add(entry.getKey());
                }
            }
            if (!toleratedSeriesUids.isEmpty()) {
                if (ownSeriesPresent || toleratedSplit) {
                    // 本检查系列与异检查容忍系列混存＝期望内系列分属两个
                    // 检查（v3.74 外审 R1）：容忍子集内部一致也不放行
                    for (String uid : toleratedSeriesUids) {
                        failures.add("Series归属不符 uid=" + shortUid(uid));
                    }
                } else {
                    List<Study> anchorStudies = oracleRepository.findStudiesByInstanceUid(
                            toleratedAnchor.getStudyInstanceUid());
                    if (anchorStudies.size() != 1) {
                        for (String uid : toleratedSeriesUids) {
                            failures.add("Series归属不符 uid=" + shortUid(uid));
                        }
                        failures.add("Series锚定检查行数=" + anchorStudies.size()
                                + " uid=" + shortUid(toleratedAnchor.getStudyInstanceUid()));
                    } else if (!Objects.equals(anchorStudies.get(0).getCommonStudyId(),
                            toleratedAnchor.getCommonStudyId())) {
                        // UID 行唯一不证明系列挂接的检查 ID 仍由该行承接
                        //（v3.74 外审 R2）：系列引用的父 ID 无人承接＝悬空，
                        // 影像对系列的 ID 核对补不上系列对检查这一层
                        for (String uid : toleratedSeriesUids) {
                            failures.add("Series归属不符 uid=" + shortUid(uid));
                        }
                        failures.add("Series锚定检查行ID不符 uid="
                                + shortUid(toleratedAnchor.getStudyInstanceUid())
                                + " studyId库内=" + anchorStudies.get(0).getCommonStudyId()
                                + " studyId系列挂接=" + toleratedAnchor.getCommonStudyId());
                    } else {
                        for (String uid : toleratedSeriesUids) {
                            notes.add("Series归属=锚定检查（形态不等价容忍） uid=" + shortUid(uid));
                        }
                    }
                }
            }

            int checkedImages = 0;
            for (String seriesUid : seriesUids) {
                // 已按实际外键核验的全复用系列不再受计划键的历史重号影响；
                // 混合系列仍逐影像核对，不能掩盖新影像的真实失败。
                if (profile.isReuseExistingOracleRegistration() && !claimedSops.isEmpty()
                        && nonAttributingSeries.contains(seriesUid)) continue;
                SeriesLookup lookup = lookups.get(seriesUid);
                List<Series> seriesRows = lookup.rows;
                String literalSeriesUid = lookup.oracleSeriesUid;
                if (lookup.note != null) {
                    notes.add(lookup.note);
                }
                boolean seriesMissing = seriesRows.isEmpty();
                if (seriesRows.size() != 1) {
                    if (seriesMissing) {
                        absenceFailures.add("Series行数=" + seriesRows.size()
                                + " uid=" + shortUid(seriesUid));
                        // R1（2026-10-12 外审）：缺系列不 continue——期望行仍要
                        // 遍历，未认领行计入 unclaimedExpectationRows 且逐 SOP
                        // 报「Oracle缺影像行」（真失败响亮）；否则「全认领」
                        // 裁决被缺系列短路成零未认领，真数据丢失漏报
                    } else {
                        failures.add("Series行数=" + seriesRows.size()
                                + " uid=" + shortUid(seriesUid));
                        continue;
                    }
                }
                Integer seriesRowId = seriesMissing ? null
                        : seriesRows.get(0).getCommonSeriesId();

                // ===== PATH：image360（独立源）与 Oracle 一致 =====
                List<Image> oracleImages =
                        oracleRepository.findImagesBySeriesInstanceUid(literalSeriesUid);
                boolean mapped = proven != null && proven.containsKey(seriesUid);
                if (mapped && proven.get(seriesUid).isEmpty()) {
                    failures.add("Series无已发布影像身份 uid=" + shortUid(seriesUid));
                }
                for (Image360Record row : expectations.get(seriesUid)) {
                    if (claimedSops.contains(row.getSopInstanceUid())) {
                        // 认领行（v3.68 uk 认领证据批）：Oracle 侧挂他检查系列，
                        // 本检查归属/路径/FILE 口径必然假失败——已按在场性批验
                        // （方法头），跳过本检查口径核对
                        continue;
                    }
                    unclaimedExpectationRows++;
                    checkedImages++;
                    Image match = findBySop(oracleImages, row.getSopInstanceUid());
                    if (match == null) {
                        failures.add("Oracle缺影像行 sop=" + shortUid(row.getSopInstanceUid()));
                        continue;
                    }
                    if (seriesRowId != null && !seriesRowId.equals(match.getCommonSeriesId())) {
                        failures.add("影像序列归属不符 sop=" + shortUid(row.getSopInstanceUid()));
                    }
                    if (!eq(row.getDocumentPath(), match.getDocumentPath())
                            || !eq(row.getDocumentName(), match.getDocumentName())) {
                        failures.add("影像路径不一致 sop=" + shortUid(row.getSopInstanceUid()));
                    } else if (row.getStorageId() != null && match.getStorageId() != null
                            && !row.getStorageId().equals(match.getStorageId())) {
                        failures.add("影像存储ID不一致 sop=" + shortUid(row.getSopInstanceUid()));
                    }

                    // ===== FILE：最终文件存在/可读/非空 =====
                    // 回归（2026-08-26 本地全链路实测）：此处曾裸拼
                    // finalRoot+documentPath+documentName，布局 A（锚段在
                    // finalRoot 路径内）下前缀翻倍、验证永远报文件缺失。
                    // 必须与注册门禁同走 RegisteredFileLocator（互逆钉子）。
                    if (executed.includes(VerificationLevel.FILE) && finalRoot != null) {
                        Path absolute;
                        try {
                            absolute = fileLocator.locate(profile, row);
                        } catch (ContractViolationException e) {
                            failures.add("路径重建契约异常 sop="
                                    + shortUid(row.getSopInstanceUid()));
                            continue;
                        }
                        if (!fileLocator.isReadableFile(absolute)) {
                            failures.add("最终文件缺失或不可读 sop="
                                    + shortUid(row.getSopInstanceUid()));
                        } else {
                            try {
                                if (Files.size(absolute) <= 0) {
                                    failures.add("最终文件大小为0 sop="
                                            + shortUid(row.getSopInstanceUid()));
                                }
                            } catch (java.io.IOException e) {
                                failures.add("最终文件大小读取失败 sop="
                                        + shortUid(row.getSopInstanceUid()));
                            }
                        }
                    }
                }
            }

            // 全认领形态裁决（v3.68 uk 认领证据批，外审 R3）：可发布面全部
            // 认领（image360 发布认领 no-op 收口、或事务全量 claimed-elsewhere）
            // 时 Oracle 在本 Study 名下合法零行——Study/Series 空缺信号不判
            // 失败（结论由认领在场核验承载），周期复核不再「Study行数=0」
            // 假失败。非全认领（含无认领）空缺照旧判失败
            if (!claimedSops.isEmpty() && unclaimedExpectationRows == 0) {
                notes.add("uk认领全量形态（Study/Series 空缺放行，认领在场核验 "
                        + claimedSops.size() + " 影像）");
            } else {
                failures.addAll(absenceFailures);
            }

            VerificationResult result = failures.isEmpty()
                    ? VerificationResult.pass(declared, executed, reportId, notes,
                            seriesUids.size(), checkedImages)
                    : VerificationResult.fail(declared, executed, reportId, failures,
                            seriesUids.size(), checkedImages);
            record(job, hospital, result, traceId);
            return result;
        } catch (RuntimeException e) {
            // 查询异常按未通过处理（12 章：验证组件故障告警，不回退状态）
            List<String> queryFailure = new ArrayList<String>();
            queryFailure.add("验证查询异常: " + e.getClass().getSimpleName());
            VerificationResult result = VerificationResult.fail(declared, executed,
                    reportId, queryFailure, seriesUids.size(), 0);
            record(job, hospital, result, traceId);
            log.error("可见性验证查询异常: job={} {}", job.getId(), e.getMessage(), e);
            return result;
        }
    }

    /**
     * 锚定形态的检查行解析（只读，外审 U2；B7-2 扩全键遍历）：job 直查
     * Study 0 行时，逐个期望 Series 键经 resolveSeriesRows（与逐 Series
     * 验证同一身份解析：直查→变换→孪生成对→SOP 锚定）反查 Oracle 系列
     * 行，取其归属的 Study UID——与 job 文件真值形态等价（注册锚定前置
     * 同一判据），或 job UID 无点分走窄通道（纯数字设备真值信任行集归属，
     * 2026-09-24 dr 批，注册锚定同判据），才取该 UID 的唯一 Study 行为
     * 验证对象。遍历全部期望键而非只吃首项：孪生合并注册锚在真值空间时，
     * 字面键（台账字符串序可排在真值键前）也要能反查到锚定检查行——验证
     * 结论不得依赖 sync_series 排序。任一键反查不到/不等价＝继续下一键，
     * 全部不成立返回 null：不认领，维持 Study行数=0 原失败，不把文件真值
     * 与库内身份混为一谈。验证对象的 COMMONSTUDYID 仍经后续逐 Series
     * 归属核对全量交叉验证。v3.70（2026-10-12 modeB 批）补第三容忍通道：
     * 形态不等价且非窄通道时，影像全集证据（sopsFullyOnEntity，与注册锚定
     * 同一判据）成立＝该系列实体持有的就是本检查这批文件，容忍认领（备注
     * 「（形态不等价容忍）」留痕）；证据不全照旧不认领维持原失败。
     * v3.74（外审 R3）：全量认领系列不参与锚定反查——认领资产另按台账
     * 核验，反查会拿对手检查行当本检查验证对象（全量认领零自有结构形态
     * 被误报 Series归属不符）。无合格影像的历史系列也不参与反查，避免
     * 排在前面的旧空壳抢走实际影像的检查锚点。
     */
    private Study resolveAnchoredStudy(Map<String, SeriesLookup> lookups,
                                       Set<String> nonAttributingSeries, String jobStudyUid,
                                       List<String> seriesUids, OracleWriteTransform transform,
                                       String domainId, String examRootPrefix,
                                       Map<String, List<Image360Record>> proven) {
        for (String seriesUid : seriesUids) {
            if (nonAttributingSeries.contains(seriesUid)) {
                continue;
            }
            List<Series> seriesRows = lookups.get(seriesUid).rows;
            if (seriesRows.size() != 1) {
                continue;
            }
            String anchoredUid = seriesRows.get(0).getStudyInstanceUid();
            if (!OracleRegistrationTransaction.formEquivalentStudyUid(jobStudyUid, anchoredUid)
                    && !OracleRegistrationTransaction.narrowChannelApplicable(jobStudyUid)
                    && !sopsFullyOnEntity(seriesUid, seriesUids, transform, domainId,
                            examRootPrefix, proven, seriesRows.get(0).getCommonSeriesId())) {
                continue;
            }
            List<Study> anchoredStudies = oracleRepository.findStudiesByInstanceUid(anchoredUid);
            if (anchoredStudies.size() == 1) {
                return anchoredStudies.get(0);
            }
        }
        return null;
    }

    /**
     * 期望键的 Oracle 系列行身份解析（B7-2，2026-09-30 0015 复核：Study
     * 锚定与逐 Series 验证共用同一解析链，统一立即验证/周期复核/锚定的
     * 身份来源）：直查 → 变换键再查（变换档注册落库字面 UID；字面键自映射
     * 恒等自动跳过）→ 孪生成对真值键补查（本键是孪生字面、真值同在期望集
     * ——孪生合并注册把两桶影像挂到实际锚定的那侧实体，锚在真值空间时
     * 直查与变换再查都恒 0 行；与注册事务同一归属裁定）→ SOP 锚定补查
     * （keep-old dcm，2026-10 扩展批：双键皆空时按本检查 image360 成功行
     * SOP 集反查既有实体——老链邻号段合成键形态，与注册事务 SOP 级实体
     * 认领同一判据）。周期复核无计划对象，孪生配对与 SOP 期望集都从期望
     * 集＋变换函数＋image360 自推导——与注册侧计划构建同源判据。
     */
    private SeriesLookup resolveSeriesRows(String seriesUid, List<String> seriesUids,
                                           OracleWriteTransform transform, String domainId,
                                           String examRootPrefix, String jobStudyUid,
                                           Map<String, List<Image360Record>> proven) {
        List<Series> seriesRows = oracleRepository.findSeriesByInstanceUid(seriesUid);
        String oracleSeriesUid = seriesUid;
        String note = null;
        if (seriesRows.isEmpty() && transform != null) {
            // 变换档：真值 0 行时按变换值再查（注册落库字面 UID）
            String transformed = transform.applySeriesUid(seriesUid);
            if (!Objects.equals(transformed, seriesUid)) {
                seriesRows = oracleRepository.findSeriesByInstanceUid(transformed);
                oracleSeriesUid = transformed;
                if (!seriesRows.isEmpty()) {
                    note = "变换键Series命中 uid=" + shortUid(seriesUid);
                }
            }
        }
        if (seriesRows.isEmpty() && transform != null) {
            // 变换孪生合并档：期望键是孪生字面而注册锚定真值空间——按期望
            // 集内成对真值键补查（直查与变换再查〔字面自映射恒等〕都恒 0 行）
            for (String paired : seriesUids) {
                if (!paired.equals(seriesUid)
                        && seriesUid.equals(transform.applySeriesUid(paired))) {
                    seriesRows = oracleRepository.findSeriesByInstanceUid(paired);
                    if (!seriesRows.isEmpty()) {
                        oracleSeriesUid = paired;
                        note = "孪生真值Series命中 uid=" + shortUid(seriesUid);
                    }
                    break;
                }
            }
        }
        if (seriesRows.isEmpty() && (transform != null || (proven != null && proven.containsKey(seriesUid)))) {
            // keep-old dcm（2026-10 扩展批）第四级：{真值, 字面} 双键皆空——
            // 按本检查 image360 成功行 SOP 集反查既有系列实体（注册事务
            // SOP 级实体认领的只读镜像，认领形 job 验证不再误报 Series行数=0）
            seriesRows = resolveSeriesBySopAnchor(seriesUid, seriesUids, transform,
                    domainId, examRootPrefix, jobStudyUid, proven);
            if (!seriesRows.isEmpty()) {
                oracleSeriesUid = seriesRows.get(0).getSeriesInstanceUid();
                note = "SOP锚定Series命中 uid=" + shortUid(seriesUid);
            }
        }
        return new SeriesLookup(seriesRows, oracleSeriesUid, note);
    }

    /**
     * SOP 锚定系列解析（keep-old dcm，2026-10 扩展批，第四级实现）：{真值,
     * 字面} 双键皆空的期望键按本检查 image360 成功行 SOP 集反查
     * GENERALIMAGE——命中行全部同一 commonSeriesId 且该实体系列行唯一时
     * 认该实体为验证对象（老链邻号段合成键＝键错位主形态；注册事务 SOP 级
     * 实体认领同一判据，周期复核无计划对象，期望源从真值桶∪字面桶自推导）。
     * 任一不成立返回空集维持 Series行数=0 原失败：跨实体（SOP 分属多
     * Series）＝真分歧不选边；系列行缺失/多行、Study 形态不等价且非窄通道
     * 且影像全集证据不全（v3.70：每个期望 SOP 恰一行全挂该实体＝容忍；
     * 缺行=部分证据不认领）＝不认领——验证是只读哨兵不替注册事务响亮，
     * 宁可误报交人工。字面桶也是计划键（孪生成对）时不参与——那是孪生
     * 合并的领地。
     */
    private List<Series> resolveSeriesBySopAnchor(String seriesUid, List<String> seriesUids,
                                                  OracleWriteTransform transform,
                                                  String domainId, String examRootPrefix,
                                                  String jobStudyUid,
                                                  Map<String, List<Image360Record>> proven) {
        List<String> sops = expectationSops(seriesUid, seriesUids, transform,
                domainId, examRootPrefix, proven);
        if (sops.isEmpty()) {
            return Collections.emptyList();
        }
        Integer claimedSeriesId = null;
        Set<String> ownerSeriesUids = new LinkedHashSet<String>();
        Map<String, List<Image>> rowsBySop = new LinkedHashMap<String, List<Image>>();
        for (Image row : oracleRepository.findImagesBySopInstanceUids(sops)) {
            rowsBySop.computeIfAbsent(row.getSopInstanceUid(),
                    key -> new ArrayList<Image>()).add(row);
            if (claimedSeriesId == null) {
                claimedSeriesId = row.getCommonSeriesId();
            } else if (!claimedSeriesId.equals(row.getCommonSeriesId())) {
                return Collections.emptyList(); // SOP 跨实体：真分歧不选边
            }
            ownerSeriesUids.add(row.getSeriesInstanceUid());
        }
        if (claimedSeriesId == null) {
            return Collections.emptyList();
        }
        // v3.70 影像全集证据：每个期望 SOP 恰一行（全挂同一实体已由上环证）
        // ——全集在场=该实体持有的就是本检查这批文件；缺行/多行=证据不全
        boolean fullCoverage = rowsBySop.size() == sops.size();
        if (fullCoverage) {
            for (List<Image> rows : rowsBySop.values()) {
                if (rows.size() != 1) {
                    fullCoverage = false;
                    break;
                }
            }
        }
        List<Series> claimed = new ArrayList<Series>();
        for (Series candidate : oracleRepository.findSeriesByInstanceUids(
                new ArrayList<String>(ownerSeriesUids))) {
            if (claimedSeriesId.equals(candidate.getCommonSeriesId())) {
                claimed.add(candidate);
            }
        }
        if (claimed.size() != 1) {
            return Collections.emptyList();
        }
        if (!OracleRegistrationTransaction.formEquivalentStudyUid(
                jobStudyUid, claimed.get(0).getStudyInstanceUid())
                && !OracleRegistrationTransaction.narrowChannelApplicable(jobStudyUid)
                && !fullCoverage) {
            return Collections.emptyList();
        }
        return Collections.singletonList(claimed.get(0));
    }

    /**
     * 不提供检查归属证据的系列：没有准入影像（注册计划会排除），或全部
     * 准入影像均已认领（按对手资产规则核验）。准入行 SOP 缺失不等于空
     * 系列，也不能证明全量认领，仍参与原检查。此集合不豁免后续结构检查。
     */
    private Set<String> nonAttributingSeriesUids(Map<String, List<Image360Record>> expectations,
                                                 Set<String> claimedSops) {
        Set<String> excluded = new LinkedHashSet<String>();
        for (Map.Entry<String, List<Image360Record>> entry : expectations.entrySet()) {
            boolean hasUnclaimedImage = false;
            for (Image360Record row : entry.getValue()) {
                if (row.getSopInstanceUid() == null || !claimedSops.contains(row.getSopInstanceUid())) {
                    hasUnclaimedImage = true;
                    break;
                }
            }
            if (!hasUnclaimedImage) {
                excluded.add(entry.getKey());
            }
        }
        return excluded;
    }

    /**
     * 期望键的准入 SOP 集推导（keep-old dcm，2026-10 扩展批；v3.70 自
     * resolveSeriesBySopAnchor 原地抽取共用）：真值桶（本链发布行）∪
     * 字面桶（keep-old 保留行挂 L=transform(T)，字面键是计划键〔孪生成对〕
     * 或变换恒等时不重查）；mapped 行走身份解析结果；桶别准入=dcm 成功行
     * 走 isOracleExpectation、字面行走 isKeptLiteralExpectation（与计划
     * 工厂采集同一准入）。SOP 去重、跳过空值（jpg 附件结构性无 sop）。
     */
    private List<String> expectationSops(String seriesUid, List<String> seriesUids,
                                         OracleWriteTransform transform, String domainId,
                                         String examRootPrefix,
                                         Map<String, List<Image360Record>> proven) {
        List<String> sops = new ArrayList<String>();
        for (Image360Record row : expectationImages(seriesUid, seriesUids, transform,
                domainId, examRootPrefix, proven)) {
            if (row.getSopInstanceUid() != null && !sops.contains(row.getSopInstanceUid())) {
                sops.add(row.getSopInstanceUid());
            }
        }
        return sops;
    }

    /** 真值桶、保留字面桶和已证身份统一准入；保留 SOP 缺失的准入行供核验报错。 */
    private List<Image360Record> expectationImages(String seriesUid, List<String> seriesUids,
                                                   OracleWriteTransform transform, String domainId,
                                                   String examRootPrefix,
                                                   Map<String, List<Image360Record>> proven) {
        boolean mapped = proven != null && proven.containsKey(seriesUid);
        List<Image360Record> expectation = new ArrayList<Image360Record>(!mapped
                ? image360Repository.findByDomainAndSeries(domainId, seriesUid) : proven.get(seriesUid));
        String literal = transform == null || mapped ? null : transform.applySeriesUid(seriesUid);
        if (literal != null && !literal.equals(seriesUid) && !seriesUids.contains(literal)) {
            expectation.addAll(image360Repository.findByDomainAndSeries(domainId, literal));
        }
        List<Image360Record> admittedRows = new ArrayList<Image360Record>();
        for (Image360Record row : expectation) {
            boolean truthBucketRow = seriesUid.equals(row.getSeriesInstanceUid());
            boolean admitted = mapped || (truthBucketRow ? isOracleExpectation(row, examRootPrefix)
                    : isKeptLiteralExpectation(row, examRootPrefix));
            if (admitted) {
                admittedRows.add(row);
            }
        }
        return admittedRows;
    }

    /**
     * v3.70 影像全集证据（验证面，2026-10-12 modeB 批）：期望键的全部准入
     * SOP 在 Oracle 恰一行且全挂 entityId（commonSeriesId 一致）＝该实体
     * 持有的就是本检查这批文件（SOP 两侧不变换是前提）。sops 空=无从证明；
     * 缺行/多行/挂他实体=证据不全不认领。与注册事务
     * OracleRegistrationTransaction#seriesImagesFullyOnEntity 同一判据
     * （期望源两侧不同：注册=计划行集，验证=image360 成功行∪keep-old
     * 字面桶自推导——周期复核无计划对象）。
     */
    private boolean sopsFullyOnEntity(String seriesUid, List<String> seriesUids,
                                      OracleWriteTransform transform, String domainId,
                                      String examRootPrefix,
                                      Map<String, List<Image360Record>> proven, Integer entityId) {
        List<String> sops = expectationSops(seriesUid, seriesUids, transform,
                domainId, examRootPrefix, proven);
        if (sops.isEmpty()) {
            return false;
        }
        Map<String, List<Image>> rowsBySop = new LinkedHashMap<String, List<Image>>();
        for (Image row : oracleRepository.findImagesBySopInstanceUids(sops)) {
            rowsBySop.computeIfAbsent(row.getSopInstanceUid(),
                    key -> new ArrayList<Image>()).add(row);
        }
        if (rowsBySop.size() != sops.size()) {
            return false;
        }
        for (List<Image> rows : rowsBySop.values()) {
            if (rows.size() != 1 || !entityId.equals(rows.get(0).getCommonSeriesId())) {
                return false;
            }
        }
        return true;
    }

    /** keep-old 字面桶期望口径：成功行＋sop 非空（jpg 附件结构性无 sop）＋
     *  来源路径落本检查根前缀（防共享字面键跨检查混入）——与计划工厂
     *  字面桶采集同一准入；file_type 不入判别（无扩展名 DICOM 老行该列
     *  显形为数字尾段，按扩展名收紧会漏） */
    private static boolean isKeptLiteralExpectation(Image360Record row, String examRootPrefix) {
        return row.isSuccessRow()
                && row.getSopInstanceUid() != null
                && row.getSourceDocumentPath() != null
                && row.getSourceDocumentPath().startsWith(examRootPrefix);
    }

    /** 系列行解析结果：rows=Oracle 行集；oracleSeriesUid=命中的落库键（PATH
     *  影像行查询键）；note=命中方式备注（null=直查命中，不加备注）。容忍
     *  归属的判定不再挂在解析结果上（v3.73）：统一由归属裁决按全集证据与
     *  参照来源裁定，与命中层级无关 */
    private static final class SeriesLookup {
        final List<Series> rows;
        final String oracleSeriesUid;
        final String note;

        SeriesLookup(List<Series> rows, String oracleSeriesUid, String note) {
            this.rows = rows;
            this.oracleSeriesUid = oracleSeriesUid;
            this.note = note;
        }
    }

    /**
     * 定期复核入口（12 章，PR-V5）：REGISTERED 抽样只读重验，
     * 补做"注册 CAS 成功后、立即验证前崩溃"检查的漏网验证。
     * Series 期望=sync_series 台账行集（与注册计划同血缘，4.7）；
     * 行集为空按未通过处理（完成注册的 job 必有行集，空=数据异常，
     * 事实措辞区别于查询异常）；台账查询异常同样按未通过。
     * 失败/通过与立即验证共用 record() 三件套（备注/事件/告警/自愈）。
     */
    public VerificationResult verifyRegistered(SyncJob job, HospitalProfile profile,
                                               String traceId) {
        profile = profile.forSource(job.getSourceId());
        VerificationLevel declared = profile.getVerificationLevel();
        List<ParsedSeriesMetadata> seriesRows;
        try {
            seriesRows = seriesRepository.findByJob(job.getId());
        } catch (RuntimeException e) {
            List<String> failure = new ArrayList<String>();
            failure.add("复核台账查询异常: " + e.getClass().getSimpleName());
            VerificationResult result = VerificationResult.fail(declared, declared,
                    shortReportId(), failure, 0, 0);
            record(job, profile.getHospitalCode(), result, traceId);
            log.error("复核台账查询异常: job={} {}", job.getId(), e.getMessage(), e);
            return result;
        }
        if (seriesRows.isEmpty()) {
            List<String> failure = new ArrayList<String>();
            failure.add("复核Series行集为空（防御）");
            VerificationResult result = VerificationResult.fail(declared, declared,
                    shortReportId(), failure, 0, 0);
            record(job, profile.getHospitalCode(), result, traceId);
            return result;
        }
        List<String> seriesUids = new ArrayList<String>();
        for (ParsedSeriesMetadata series : seriesRows) {
            seriesUids.add(series.getSeriesInstanceUid());
        }
        return verifyExpectation(job, profile, seriesUids, declared, traceId);
    }

    /**
     * 本 job 的认领 SOP 集装载（v3.68 uk 认领证据批）：发布认领与事务
     * claimed-elsewhere 两类认领同表。台账读失败不拦验证主链——按无认领
     * 口径跑（认领行会按本检查口径报缺行失败，事件面可见人工跟进），
     * 与整段查询异常按未通过处理是两个面。
     */
    private Set<String> loadClaimedSops(Long jobId) {
        try {
            List<UkClaimRecord> claims = ukClaimLedger.findByJob(jobId);
            Set<String> sops = new HashSet<String>(claims.size() * 2);
            for (UkClaimRecord claim : claims) {
                if (claim.getSopInstanceUid() != null) {
                    sops.add(claim.getSopInstanceUid());
                }
            }
            return sops;
        } catch (RuntimeException e) {
            log.warn("认领台账读取失败，按无认领口径验证: job={} {}", jobId, e.getMessage());
            return Collections.emptySet();
        }
    }

    private void record(SyncJob job, String hospital, VerificationResult result, String traceId) {
        String outcome = result.isPassed() ? "passed" : "failed";
        metrics.increment("sync_availability_verify_total",
                "hospital=" + hospital, "level=" + result.getExecutedLevel(), "outcome=" + outcome);
        if (!result.isPassed()) {
            metrics.increment("sync_availability_failure_total",
                    "hospital=" + hospital, "level=" + result.getExecutedLevel());
            alertPublisher.availabilityVerificationFailed(job,
                    result.getExecutedLevel(), result.getReportId(), traceId,
                    result.getFailures());
            eventRepository.record(job.getId(), job.getHospitalCode(),
                    SyncEventTypes.AVAILABILITY_VERIFY_FAILED,
                    "level=" + result.getExecutedLevel() + " reportId=" + result.getReportId()
                            + " 事实数=" + result.getFailures().size());
            writeVerificationNote(job, result, traceId);
        } else {
            clearVerificationNote(job);
            if (log.isInfoEnabled()) {
                log.info("可见性验证通过: job={} level={} reportId={} series={} images={} failures=0 notes={}",
                        job.getId(), result.getExecutedLevel(), result.getReportId(),
                        result.getCheckedSeries(), result.getCheckedImages(), result.getNotes());
            }
        }
    }

    /**
     * 验证失败写验证备注（12 章）：仅 sync_job.verify_remark 一列、
     * REGISTERED 守卫（任务已人工流转则 0 行不覆盖）+ 自家前缀守卫
     * （列内已有非自家备注则 0 行礼让——快照可能陈旧，守卫必须在 SQL 侧，
     * 失败事实仍有事件/告警承载）。备注写入自身失败只告警，绝不影响
     * 已完成的注册结果与验证结论。
     */
    private void writeVerificationNote(SyncJob job, VerificationResult result, String traceId) {
        try {
            String note = messageFormatter.verificationNote(
                    result.getFailures().get(0), result.getFailures().size(),
                    result.getReportId(), traceId);
            MessageUpdateResult update = jobRepository.updateVerifyRemarkIfChanged(
                    job.getId(), SyncJobState.REGISTERED, job.getVerifyRemark(),
                    StatusMessageFormatter.VERIFICATION_NOTE_PREFIX, note);
            if (update == MessageUpdateResult.UPDATE_NOT_APPLIED) {
                log.warn("验证备注写入未生效，人工关注: job={} note={}", job.getId(), note);
            } else {
                job.setVerifyRemark(note);
            }
        } catch (RuntimeException e) {
            log.warn("验证备注写入失败（不影响注册与验证结果）: job={} {}",
                    job.getId(), e.getMessage());
        }
    }

    /** 复核通过自愈：仅当快照带自家前缀备注时才发一条 LIKE 守卫的清除 UPDATE */
    private void clearVerificationNote(SyncJob job) {
        String current = job.getVerifyRemark();
        if (current == null
                || !current.startsWith(StatusMessageFormatter.VERIFICATION_NOTE_PREFIX)) {
            return;
        }
        try {
            boolean cleared = jobRepository.clearVerifyRemarkIfPrefixed(
                    job.getId(), StatusMessageFormatter.VERIFICATION_NOTE_PREFIX);
            if (cleared) {
                job.setVerifyRemark(null);
                log.info("复核通过，验证备注已自愈清除: job={}", job.getId());
            }
        } catch (RuntimeException e) {
            log.warn("验证备注清除失败（不影响验证结果）: job={} {}", job.getId(), e.getMessage());
        }
    }

    /** image360 行会进 Oracle 的口径：成功行且 dcm（与注册计划工厂一致，大小写
     *  不敏感）；R1（2026-10-09 collision-4 外审判实修复）：期望源来自域级桶
     *  查询（无检查条件），同域他检查行（共享真值/字面键）混入会在 PATH 面
     *  持续误报「Oracle缺影像行」——行准入与计划工厂并桶/字面键过滤同一
     *  检查根前缀证明，他检查行不进本检查期望源 */
    private static boolean isOracleExpectation(Image360Record row, String examRootPrefix) {
        return row.isSuccessRow()
                && "dcm".equalsIgnoreCase(row.getFileType())
                && row.getSourceDocumentPath() != null
                && row.getSourceDocumentPath().startsWith(examRootPrefix);
    }

    private static Image findBySop(List<Image> images, String sopInstanceUid) {
        for (Image image : images) {
            if (eq(image.getSopInstanceUid(), sopInstanceUid)) {
                return image;
            }
        }
        return null;
    }

    private static String shortUid(String uid) {
        if (uid == null) {
            return "null";
        }
        return uid.length() <= 8 ? uid : "..." + uid.substring(uid.length() - 8);
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static String shortReportId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
