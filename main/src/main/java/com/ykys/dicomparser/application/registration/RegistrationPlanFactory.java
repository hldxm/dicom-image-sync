package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.application.Image360PublishService;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.SyncArtifact;
import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.domain.policy.SeriesUidRule;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.PlanBuildResult;
import com.ykys.dicomparser.domain.model.RegistrationPlan;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.model.SyncJobState;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncSeriesRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 注册计划工厂（代码设计 7.2，v6）：只读台账与 image360（同属 360 数据源），
 * 在任何 Oracle INSERT 前完成全部分支判定。v6 无 DWD 预校验——行集血缘
 * 全部自有：Study 患者字段取 sync_job 检查级列、Series 字段取 sync_series、
 * 影像行取 image360。
 *
 * <p>v6 没有负码：-40/-11 随 DWD 退役消失；-31 前移解析门禁、-22 前移发布
 * 门禁（此处仅防御性保持 REGISTERING 告警）；"无可注册影像"在下载段按
 * EMPTY_SOURCE 终态处理，注册段只做防御行。一切不满足都是等待（短消息进
 * message）或交还调度（fencing），查询异常直接上抛由退避承担。
 * GENERALSERIES 只写实际解析到合格影像的 Series（旧包写 DWD 全部行——
 * 已确认缺陷不复制）。
 */
@Slf4j
@Component
public class RegistrationPlanFactory {

    /** 旧注册确认的既有 Series UID 规则：非空且长度 ≥ 15（DicomRegisterTask:158）；
     *  权威常量在 SeriesUidRule（与解析门禁同源，防两端口径漂移） */
    static final int MIN_SERIES_UID_LENGTH = SeriesUidRule.MIN_LENGTH;

    private final SyncSeriesRepository seriesRepository;
    private final Image360Repository image360Repository;
    private final RegisteredFileLocator fileLocator;
    private final SeriesTwinEvidenceVerifier twinEvidenceVerifier;
    private final PublishedImageResolver publishedImages;
    private final SyncArtifactRepository artifactRepository;
    private final ClaimedImagePlanResolver claimedImages;

    public RegistrationPlanFactory(SyncSeriesRepository seriesRepository,
                                   Image360Repository image360Repository,
                                   RegisteredFileLocator fileLocator,
                                   SeriesTwinEvidenceVerifier twinEvidenceVerifier,
                                   PublishedImageResolver publishedImages,
                                   SyncArtifactRepository artifactRepository,
                                   ClaimedImagePlanResolver claimedImages) {
        this.seriesRepository = seriesRepository;
        this.image360Repository = image360Repository;
        this.fileLocator = fileLocator;
        this.twinEvidenceVerifier = twinEvidenceVerifier;
        this.publishedImages = publishedImages;
        this.artifactRepository = artifactRepository;
        this.claimedImages = claimedImages;
    }

    public PlanBuildResult build(SyncJob job, HospitalProfile configuredProfile) {
        HospitalProfile profile = configuredProfile.forSource(job.getSourceId());
        // ===== fencing 断言（7.2 首行）：REGISTERING + 令牌在身才构建计划 =====
        if (job.stateEnum() != SyncJobState.REGISTERING
                || job.getClaimToken() == null || job.getClaimToken().trim().isEmpty()) {
            return PlanBuildResult.waiting("任务不在注册段领取态，交还调度");
        }
        String studyUid = job.getStudyInstanceUid();
        if (studyUid == null || studyUid.trim().isEmpty()) {
            // 行集在而身份缺＝不可自愈形态（2026-09-21 复核加固）：注册链只
            // 读台账不重解析、下载侧不领 REGISTERING，无任何组件会再补绑
            // ——waiting 只会无限重领空转（C04 形态），终局交人工裁决；
            // 行集也缺才是常规瞬态（发布事务先行），维持等待
            if (!seriesRepository.findByJob(job.getId()).isEmpty()) {
                log.warn("台账缺 Study UID 而行集已落（防御终局）: job={}", job.getId());
                return PlanBuildResult.terminal(
                        "台账未绑定Study UID而行集已发布（防御终局），待人工核查");
            }
            log.warn("台账未绑定 Study UID（防御，PARSED 提交点应已绑定）: job={}", job.getId());
            return PlanBuildResult.waiting("台账未绑定Study UID待核查");
        }
        if (!profile.isOracleHospitalIdConfigured()) {
            log.error("医院未配置 oracle-hospital-id，注册角色不得处理: {}", profile.getHospitalCode());
            return PlanBuildResult.waiting("医院Oracle院内码未配置已告警");
        }

        // ===== Series 级血缘（sync_series，发布事务持久化的解析头）=====
        List<ParsedSeriesMetadata> seriesMeta = seriesRepository.findByJob(job.getId());
        if (seriesMeta.isEmpty()) {
            log.warn("台账无 Series 元数据（防御，发布事务应已落 sync_series）: job={}", job.getId());
            return PlanBuildResult.waiting("台账无Series元数据待核查");
        }
        for (ParsedSeriesMetadata series : seriesMeta) {
            String uid = series.getSeriesInstanceUid();
            if (uid == null || uid.length() < MIN_SERIES_UID_LENGTH) {
                // -31 前移解析门禁后仅防御：解析门禁修长度校验后理论不可达；
                // 被打穿说明已发布的行集确定性非法，终局人工裁决而非无限等待
                // （PR-V6c，测试集 C04：waiting 曾致每 ~3s 重领 69 次）
                log.warn("sync_series UID 违反既有规则（防御终局）: job={} uid={}",
                        job.getId(), shortUid(uid));
                return PlanBuildResult.terminal(
                        "series_instance_uid 长度非法（防御终局），已发布行集待人工核查: "
                                + shortUid(uid));
            }
        }

        // ===== 逐 Series 查 image360 合格行（dcm + transport1 + parse1）；
        //       只保留有合格影像的 Series（v6 行集口径，4.7）=====
        OracleWriteTransform transform = OracleWriteTransform.from(profile);
        // 检查根前缀（端点根口径，与发布面 extra-success 归因同一换算）：
        // 域级桶查询无检查条件，变换字面键（真值经段替换的汇聚点）与并桶
        // 源桶的行准入都以此证明「行属本检查」——排除同域他检查混入行
        // （2026-10-09 外审判实修复 R1）
        String examRootPrefix = transform == null ? null : "/" + StudyDirectoryPolicy.prependDiscoveryRoot(
                profile.getDiscovery() == null ? null
                        : profile.getDiscovery().getDiscoveryRoot(),
                job.getRemoteStudyRoot()) + "/";
        Map<String, List<Image360Record>> qualifiedBySeries =
                new LinkedHashMap<String, List<Image360Record>>();
        List<Image360Record> allQualified = new ArrayList<Image360Record>();
        Set<String> planSeriesUids = new HashSet<String>();
        Set<String> mappedSeriesUids = new HashSet<String>();
        for (ParsedSeriesMetadata series : seriesMeta) {
            String uid = series.getSeriesInstanceUid();
            planSeriesUids.add(uid);
            // 已建立身份的院退役最后一个附加来源后仍走身份解析（2026-10-08 外审 R3）
            if (publishedImages.appliesTo(profile)) {
                List<Image360Record> qualified = publishedImages.resolve(job, profile, uid);
                if (qualified != null) {
                    mappedSeriesUids.add(uid);
                    if (!qualified.isEmpty()) {
                        qualifiedBySeries.put(uid, qualified);
                        allQualified.addAll(qualified);
                    }
                    continue;
                }
            }
            // 自映射字面键（transform 恒等＝字面空间键）：同域他检查的真值经
            // 变换与它撞同一字面，域级桶会拉进他检查行——行准入加检查根
            // 前缀，排除行 WARN 留痕归其属主检查（R1；他检查行不属本计划，
            // 反向相遇由事务侧归属门禁照旧硬拦）
            boolean literalKeyBucket = transform != null
                    && uid.equals(transform.applySeriesUid(uid));
            List<Image360Record> qualified = new ArrayList<Image360Record>();
            for (Image360Record row : image360Repository.findByDomainAndSeries(
                    profile.getDomainId(), uid)) {
                if (row.getSeriesInstanceUid() != null
                        && !uid.equals(row.getSeriesInstanceUid())) {
                    // 防御：作用域查询理论上不会出现，出现即归属不一致（7.2）
                    log.warn("image360 行 Series 归属不一致，保持REGISTERING告警: job={} row={} expect={}",
                            job.getId(), shortUid(row.getSeriesInstanceUid()), shortUid(uid));
                    return PlanBuildResult.waiting("影像归属数据异常待核查已告警");
                }
                if (row.isSuccessRow() && "dcm".equalsIgnoreCase(row.getFileType())) {
                    if (literalKeyBucket && !belongsToExamRoot(row, examRootPrefix)) {
                        log.warn("image360 字面键桶排除他检查行（同字面跨检查共享）: job={} key={} path={}",
                                job.getId(), shortUid(uid), row.getSourceDocumentPath());
                        continue;
                    }
                    qualified.add(row);
                }
            }
            if (!qualified.isEmpty()) {
                qualifiedBySeries.put(uid, qualified);
                allQualified.addAll(qualified);
            }
        }

        // ===== 字面桶采集（keep-old dcm，2026-10 keep-old 扩展批）：keep-old
        //       保住的旧链成功行挂字面键 L=transform(T)，上面的真值桶查询对
        //       它们是空集——只修发布面会在这里落 waiting 无限重领（陷阱一）。
        //       补查字面桶并入真值桶 T；采集先于 SOP 守卫/文件门禁/空防御，
        //       并入行与真值行过同一套门禁 =====
        if (transform != null) {
            for (ParsedSeriesMetadata series : seriesMeta) {
                String uid = series.getSeriesInstanceUid();
                if (mappedSeriesUids.contains(uid)) continue;
                String literal = transform.applySeriesUid(uid);
                // 字面键自身也是计划键（孪生成对形态）＝孪生合并的领地，
                // 采集不叠加；变换恒等（原生键）无字面桶可采
                if (literal == null || literal.equals(uid) || planSeriesUids.contains(literal)) {
                    continue;
                }
                harvestLiteralBucket(job, profile, uid, literal, examRootPrefix,
                        qualifiedBySeries, allQualified);
            }
        }

        if (profile.isReuseExistingOracleRegistration()) {
            claimedImages.includeClaims(job, profile, seriesMeta, qualifiedBySeries);
            allQualified.clear();
            for (List<Image360Record> rows : qualifiedBySeries.values()) allQualified.addAll(rows);
        }

        // ===== -22 前移后的防御行：SOP 空（发布门禁 6.8 已拦截，正常不可达）=====
        for (Image360Record row : allQualified) {
            if (row.getSopInstanceUid() == null || row.getSopInstanceUid().trim().isEmpty()) {
                log.warn("image360 合格行 SOP 空（防御）: job={}", job.getId());
                return PlanBuildResult.waiting("影像sopInstanceUid为空（防御）待核查");
            }
        }
        // ===== 文件存在/可读门禁（7.2：不因注册指向缺失文件）=====
        for (Image360Record row : allQualified) {
            Path file = fileLocator.locate(profile, row);
            if (file == null) {
                log.warn("image360 行路径身份不完整（documentPath/documentName/finalRoot 缺失）: job={}",
                        job.getId());
                return PlanBuildResult.waiting("影像文件待核查");
            }
            if (!fileLocator.isReadableFile(file)) {
                log.warn("注册前文件不可读（路径重建后不存在或不可读）: job={} sop={}",
                        job.getId(), shortUid(row.getSopInstanceUid()));
                return PlanBuildResult.waiting("影像文件待核查");
            }
        }

        // ===== 全部 Series 无合格影像（防御：PARSED 提交点保证不该发生）=====
        if (allQualified.isEmpty()) {
            // uk 认领 no-op 完成判定（v3.67 uk 批）：影像全被认领（挂邻号
            // 检查名下）时本检查根下 image360 零行——认领指纹（工件
            // FAILED+UK_CLAIMED）在场且无 PENDING 悬行即 no-op 完成，
            // 否则维持原 waiting 防御不误收
            if (isUkClaimedNoOp(job)) {
                if (profile.isReuseExistingOracleRegistration()) {
                    return PlanBuildResult.terminal("认领工件存在但登记计划为空，必须核对认领台账");
                }
                log.warn("无可注册影像（uk 认领，no-op 完成）: job={}", job.getId());
                return PlanBuildResult.readyNoOp("uk 认领完成（影像已在其它检查名下注册）");
            }
            log.warn("无可注册影像（防御，PARSED 提交点已保证）: job={} series={}",
                    job.getId(), seriesMeta.size());
            return PlanBuildResult.waiting("无可注册影像（防御）已告警");
        }

        // ===== 变换孪生 Series 合并（2026-09-29 collision-102 救济批；
        //       2026-09-30 外审修复批=证据门禁＋字面桶并入真值桶）：同一物理
        //       系列两形态键（真值 T＋旧链接管重建的字面 L=transform(T)）在
        //       计划里成对时，captureSeriesLiterals 判碰撞整批回滚——L 桶全体
        //       文件头解析等于 T（别名证据，随每次构建重验）才把字面桶并入
        //       真值桶，孪生键随计划传递（事务侧双实体显式冲突/验证面孪生键
        //       解析，注册与验证同一归属裁定） =====
        Map<String, String> twinLiteralBySeriesUid = new LinkedHashMap<String, String>();
        mergeTransformTwinSeries(job, profile, transform, qualifiedBySeries, twinLiteralBySeriesUid);
        // ===== 同检查变换字面碰撞并桶（2026-10-09 collision-4 拍板，旧链
        //       对齐）：孪生合并（证据门禁，先跑）接走「同一物理系列两键」后，
        //       剩余同落一字面的 ≥2 键不再交事务响亮碰撞整批回滚——并桶写
        //       字面键、两侧影像全挂该行、WARN 指纹留痕，检查照常 REGISTERED
        //       （明细见方法注） =====
        Map<String, List<String>> mergedSourceUidsByLiteralUid =
                new LinkedHashMap<String, List<String>>();
        seriesMeta = mergeSameExamLiteralCollisions(job, transform, seriesMeta,
                qualifiedBySeries, examRootPrefix, mergedSourceUidsByLiteralUid,
                mappedSeriesUids);
        return PlanBuildResult.ready(
                assemblePlan(job, profile, seriesMeta, qualifiedBySeries, transform,
                        twinLiteralBySeriesUid, mergedSourceUidsByLiteralUid, mappedSeriesUids));
    }

    /**
     * 组装 Oracle 行集（4.7 血缘：sync_job 检查级列 + sync_series + image360，
     * 旧契约复刻默认值）。commonStudyId/commonSeriesId 由 Oracle 事务在
     * ensure 阶段回填。追加链与首次注册共用本方法——行集只含当前台账实际
     * 解析到的影像，Oracle 端 ensure 幂等只增不改。
     */
    private RegistrationPlan assemblePlan(SyncJob job, HospitalProfile profile,
                                          List<ParsedSeriesMetadata> seriesMeta,
                                          Map<String, List<Image360Record>> qualifiedBySeries,
                                          OracleWriteTransform transform,
                                          Map<String, String> twinLiteralBySeriesUid,
                                          Map<String, List<String>> mergedSourceUidsByLiteralUid,
                                          Set<String> mappedSeriesUids) {
        Study studyRow = new Study();
        studyRow.setHospitalId(profile.getOracleHospitalId());
        studyRow.setPatientId(job.getPatientId());
        studyRow.setPatientName(job.getPatientName() == null
                // 旧 146-150 行：患者名缺失以时间戳占位（契约复刻，非新发明）
                ? String.valueOf(System.currentTimeMillis()) : job.getPatientName());
        studyRow.setPatientBirthDate(job.getPatientBirthDate());
        studyRow.setPatientSex(job.getPatientSex());
        studyRow.setPatientAge(job.getPatientAge());
        studyRow.setStudyInstanceUid(job.getStudyInstanceUid());
        studyRow.setStudyDate(job.getStudyDate());
        studyRow.setStudyTime(normalizeDicomTime(job.getStudyTime()));
        studyRow.setAccessionNumber(job.getAccessionNumber());
        studyRow.setReferringPhysiciansName(job.getReferringPhysiciansName());
        studyRow.setStudyDescription(job.getStudyDescription());
        studyRow.setStudyId(job.getStudyId());
        studyRow.setComments("");
        // lastStatusChangeTime：v6 无 DWD 来源，保持 NULL（4.7 血缘表）

        List<Series> seriesRows = new ArrayList<Series>();
        List<Image> imageRows = new ArrayList<Image>();
        for (ParsedSeriesMetadata series : seriesMeta) {
            if (!qualifiedBySeries.containsKey(series.getSeriesInstanceUid())) {
                continue; // 无合格影像的 Series 不落 GENERALSERIES（v6 口径）
            }
            Series row = new Series();
            row.setStudyInstanceUid(job.getStudyInstanceUid());
            row.setSeriesInstanceUid(series.getSeriesInstanceUid());
            row.setModality(series.getModality());
            row.setSeriesNumber(series.getSeriesNumber());
            row.setSeriesDate(series.getSeriesDate());
            row.setSeriesTime(series.getSeriesTime());
            row.setPerformingPhysiciansName(series.getPerformingPhysiciansName());
            row.setSeriesDescription(series.getSeriesDescription());
            row.setPatientPosition(series.getPatientPosition());
            row.setProtocolName(series.getProtocolName());
            row.setOperatorsName(series.getOperatorsName());
            row.setBodyPartExamined(series.getBodyPartExamined());
            row.setLaterality(series.getLaterality());
            row.setCallingAeTitle("CALLINGAETITLE");
            row.setStorageId(null);      // 旧 177 行：插入时置空
            row.setThumbPath(null);      // v6 无 DWD 来源
            row.setThumbFilename(null);
            row.setComments(null);
            row.setSlicesPacing(series.getSlicesSpacing());
            row.setInstitutionName(series.getInstitutionName());
            seriesRows.add(row);

            for (Image360Record record : qualifiedBySeries.get(series.getSeriesInstanceUid())) {
                Image imageRow = toImageRow(record);
                // 桶键权威：常规路径行 UID 与桶键恒等（build 防御已保证）、
                // 无操作；变换孪生合并下字面桶行重挂真值键、碰撞并桶下
                // 真值桶行重挂字面键——ensureImages 按计划键挂系列
                // （seriesByPlanUid），归属两字段同源取自归属行
                imageRow.setSeriesInstanceUid(series.getSeriesInstanceUid());
                imageRows.add(imageRow);
            }
        }
        StudyJobKey key = new StudyJobKey(job.getHospitalCode(), job.getRemoteStudyRoot(),
                job.getId());
        return new RegistrationPlan(studyRow, seriesRows, imageRows,
                seriesRows.size(), imageRows.size(), key, transform, twinLiteralBySeriesUid,
                mergedSourceUidsByLiteralUid, mappedSeriesUids, profile.isReuseExistingOracleRegistration());
    }

    /**
     * 变换孪生 Series 合并（2026-09-29 collision-102 救济批；2026-09-30
     * 外审修复批改证据门禁＋方向翻转，C29-1/C29-2）：xxx5 混装接管把旧链
     * image360 行集的字面 Series（写侧变换形，如 1.2.933.*／1.3.933.*／
     * 1.740423.933.*——老链规则=段 3 无视根前缀换 933）重建进 sync_series，
     * 本链重下载发布又写入文件真值 Series——同一物理系列在计划里成对出现
     * （真值 T 与字面 L=transform(T)），注册事务 captureSeriesLiterals 对
     * transform(T)=transform(L)=L 判碰撞整批回滚（102 笔 QUAR 存量＋增量）。
     *
     * <p>合并判据（外审四边界；2026-09-30 0015 复核 B7-1 扩双桶）：变换关系
     * 只是候选关系——<b>T、L 两桶全部文件头</b>解析 SeriesInstanceUID 逐行
     * 等于 T 才是同系列别名证据（SeriesTwinEvidenceVerifier：文件头=设备
     * 真值，老链变换只在 DB 写侧；证据天然限定医院/job/文件集合，随每次
     * 计划构建重验，追加文件自动覆盖，存量 QUAR 复活重走计划即自带证据、
     * 零回填）。真值桶同入核验面——「T 桶行=本链发布解析产物」只是经验
     * 前提非代码保证（行集无来源标记，接管按行 UID 权威重建、旧链归属键
     * 可落真值形且文件头可为第三系列），T 桶头值≠T＝证据不足不并。
     * 证据不全（解析失败、真值不符＝L 本就是设备原生系列或混入他系列，
     * 或 T 桶混入异值文件）＝孪生通道退出，保持两键并存交同检查字面
     * 并桶收口（collision-4，并桶写字面键；外审边界1/3 的响亮诉求由
     * 并桶 WARN 指纹承接）。原生 L 键变换恒等（transform(L)=L）
     * 不入歧义计数——由证据门禁的头值比对直接拦下（头=L≠T＝不并），消除
     * 首版对 {T, 原生L} 静默合并的 C29-1 面。
     *
     * <p>方向：字面桶并入真值桶（计划键=文件真值 T）——事务侧按实际 Oracle
     * 既有实体裁决归属（loadExistingSeriesByUid 真值/字面双键查侧原始键
     * 优先：仅字面空间=复用旧链字面实体不造第二个 360 系列；仅真值空间=
     * 复用真值实体，C29-2 的 8001 原始归属不再丢失；两侧各有实体=显式冲突
     * 转人工，不预设选边掩盖另一侧数据——外审边界2）。孪生键记入
     * twinLiteralBySeriesUid（T→L）随计划传递，事务/验证同判。
     *
     * <p>歧义守卫：≥2 个真值同落一个字面＝孪生通道整体退出（不预设选边），
     * 交同检查字面并桶统一收口（R2 防静默合并误挂的诉求由并桶 WARN 指纹
     * 承接）。无变换院／无孪生
     * 键／纯数字键（变换输出恒带点非 purenum，purenum 键永不可能是某真值
     * 的变换字面）恒无操作。纯数字键与字面键的纯孪生（无真值键）形态不属
     * 本合并面，维持事务侧既有判定。
     */
    private void mergeTransformTwinSeries(SyncJob job, HospitalProfile profile,
                                          OracleWriteTransform transform,
                                          Map<String, List<Image360Record>> qualifiedBySeries,
                                          Map<String, String> twinLiteralBySeriesUid) {
        if (transform == null || qualifiedBySeries.isEmpty()) {
            return;
        }
        // 字面 → 真值反查：transform(真值)=字面 且字面也是计划键＝孪生候选对
        Map<String, List<String>> truthsByLiteral =
                new LinkedHashMap<String, List<String>>();
        for (String truth : qualifiedBySeries.keySet()) {
            String literal = transform.applySeriesUid(truth);
            if (literal == null || literal.equals(truth)
                    || !qualifiedBySeries.containsKey(literal)) {
                continue;
            }
            List<String> truths = truthsByLiteral.get(literal);
            if (truths == null) {
                truths = new ArrayList<String>();
                truthsByLiteral.put(literal, truths);
            }
            truths.add(truth);
        }
        for (Map.Entry<String, List<String>> entry : truthsByLiteral.entrySet()) {
            String literal = entry.getKey();
            if (entry.getValue().size() > 1) {
                log.warn("变换孪生合并歧义（多个真值同落一字面，孪生通道退出，交同检查并桶）: "
                        + "job={} literal={} truths={}",
                        job.getId(), shortUid(literal), entry.getValue().size());
                continue;
            }
            String truth = entry.getValue().get(0);
            // 证据门禁（外审边界1/3；B7-1 扩双桶）：T、L 两桶全体文件头
            // ==真值 T 才合并；未过＝保持两键并存，交同检查字面并桶收口
            if (!twinEvidenceVerifier.twinBucketsMatchTruth(
                    profile, job.getId(), literal, truth,
                    qualifiedBySeries.get(literal), qualifiedBySeries.get(truth))) {
                continue;
            }
            List<Image360Record> merged = qualifiedBySeries.get(truth);
            merged.addAll(qualifiedBySeries.remove(literal));
            // 并桶后按路径+文件名定序：合并前两桶序源不同（sync_series 键序），
            // 排序保证计划影像序与桶内行集无关地确定（重试/追加重放同形）
            merged.sort(Comparator.comparing(
                    (Image360Record row) -> row.getDocumentPath() == null
                            ? "" : row.getDocumentPath())
                    .thenComparing(row -> row.getDocumentName() == null
                            ? "" : row.getDocumentName()));
            twinLiteralBySeriesUid.put(truth, literal);
            log.warn("变换孪生 Series 合并（证据核验通过，字面桶并入真值桶）: "
                    + "job={} truth={} literal={} images={}",
                    job.getId(), shortUid(truth), shortUid(literal), merged.size());
        }
    }

    /**
     * 同检查变换字面碰撞并桶（2026-10-09 collision-4 拍板，旧链对齐）：孪生
     * 合并（证据门禁，先跑）接走「同一物理系列两形态键」后，剩余 ≥2 个计划
     * 键变换后同落一字面（段替换非单射——两真值仅段 3 不同，同设备同检查
     * 多系列的常态形态）不再交事务响亮碰撞整批回滚连坐同检查其他系列，
     * 改主动并桶：桶键=变换字面 L（transform(L)=L 恒等，与旧链落库形状
     * 一致），全体源桶影像连结按路径+文件名定序挂该行（同路径同文件行只
     * 留一份——keep-old 双采集形态两个真值桶各自采集同一条 L 桶行）；
     * 打 WARN 指纹（job id＋源真值键＋并桶张数）留痕，检查照常 REGISTERED。
     * 旧链对同形态即如此落库：影像不丢、拆行/混行只在同检查内——碰撞构造
     * 上必同检查（碰撞检测在单 job 计划内、job=检查，10-09 探针 299/299
     * 互证），并桶不可能跨检查串图；跨检查字面相遇（实体已存在/锚定复用）
     * 由事务侧归属门禁照旧硬拦，不在本并桶面。
     * 并桶键的 Series 行：字面键自身是计划键（原生 L 形）用其台账元数据，
     * 否则从并桶后首行所属源真值合成（定序下确定性，UID 改写为字面键、
     * 其余解析字段原样保留）——assemblePlan 只按台账行发 Series 行，不补
     * 元数据该桶影像会被静默丢弃。twinLiteralBySeriesUid 不动（孪生双实体
     * 守卫的领地）；并桶后全体计划键字面互异（同字面者已在同组并成一键），
     * captureSeriesLiterals 兜底对工厂计划恒不误发，直接构造的碰撞计划
     * 照旧响亮。无变换院恒无操作。
     * 逐行检查归属证明（2026-10-09 外审判实修复 R1）：源桶来自域级查询
     * （findByDomainAndSeries 无检查条件），固定 UID 设备/共享字面键下他
     * 检查行会混进源桶——并桶行准入=来源路径落本检查根前缀（与字面桶采集
     * 同一口径），排除行 WARN 留痕归其属主检查（两侧对称成立：各自检查只
     * 挂自家行，后注册方撞既有实体由事务侧归属门禁响亮）。排除后本检查
     * 在该字面下已无自有影像＝该组并桶跳过、源桶保持原键原样（此时计划
     * 仍持 ≥2 个同字面键），交事务 captureSeriesLiterals 兜底响亮回退。
     * 持久身份豁免（2026-10-10 外审判实 R1）：多源身份复用行（mapped 桶）
     * 的来源路径是归档来源根（非当前 job 检查根），其归属由身份解析六面
     * 证明——装载与字面桶采集对 mapped 桶均不走路径筛，并桶同构豁免
     * （mappedSeriesUids 含源桶键时该桶行免前缀证明），否则跨来源影像被
     * 误当他检查行排除：部分复用＝漏挂报完成、全复用＝并桶中止整检查 QUAR。
     * 并桶源键随计划传递（R2，mergedSourceUidsByLiteralUid）：并桶把计划
     * 键收敛为字面后，源真值空间的 Oracle 既有实体经计划键不可达——事务
     * 侧据此并入查键集并裁桶归属（真值旧行承接复用/多实体显式冲突）。
     */
    private List<ParsedSeriesMetadata> mergeSameExamLiteralCollisions(
            SyncJob job, OracleWriteTransform transform,
            List<ParsedSeriesMetadata> seriesMeta,
            Map<String, List<Image360Record>> qualifiedBySeries,
            String examRootPrefix,
            Map<String, List<String>> mergedSourceUidsByLiteralUid,
            Set<String> mappedSeriesUids) {
        if (transform == null || qualifiedBySeries.isEmpty()) {
            return seriesMeta;
        }
        // 变换字面 → 桶键分组（原生恒等键 transform(L)=L 自成一组）
        Map<String, List<String>> keysByLiteral = new LinkedHashMap<String, List<String>>();
        for (String key : qualifiedBySeries.keySet()) {
            String literal = transform.applySeriesUid(key);
            if (literal == null) {
                continue; // 防御：非空键恒得非空字面，理论不可达
            }
            List<String> group = keysByLiteral.get(literal);
            if (group == null) {
                group = new ArrayList<String>();
                keysByLiteral.put(literal, group);
            }
            group.add(key);
        }
        Map<String, ParsedSeriesMetadata> metaByUid =
                new LinkedHashMap<String, ParsedSeriesMetadata>();
        for (ParsedSeriesMetadata series : seriesMeta) {
            metaByUid.putIfAbsent(series.getSeriesInstanceUid(), series);
        }
        List<ParsedSeriesMetadata> synthesized = new ArrayList<ParsedSeriesMetadata>();
        for (Map.Entry<String, List<String>> entry : keysByLiteral.entrySet()) {
            List<String> sources = entry.getValue();
            if (sources.size() < 2) {
                continue;
            }
            String literal = entry.getKey();
            List<Image360Record> merged = new ArrayList<Image360Record>();
            Map<String, String> sourceByFileKey = new LinkedHashMap<String, String>();
            StringBuilder truthKeys = new StringBuilder();
            int excludedForeign = 0;
            for (String source : sources) {
                if (truthKeys.length() > 0) {
                    truthKeys.append('/');
                }
                truthKeys.append(shortUid(source));
                for (Image360Record row : qualifiedBySeries.get(source)) {
                    // R1：逐行检查根前缀证明——他检查行排除（归其属主检查）；
                    // mapped 桶行豁免（归属由持久身份六面证明，sdp 落归档来源根）
                    if (!mappedSeriesUids.contains(source)
                            && !belongsToExamRoot(row, examRootPrefix)) {
                        excludedForeign++;
                        log.warn("并桶源桶排除他检查行（域级桶混入）: job={} source={} path={}",
                                job.getId(), shortUid(source), row.getSourceDocumentPath());
                        continue;
                    }
                    if (sourceByFileKey.putIfAbsent(fileKeyOf(row), source) == null) {
                        merged.add(row);
                    }
                }
            }
            if (merged.isEmpty()) {
                // 本检查在该字面下无自有影像：该组并桶跳过，源桶保持原键
                // 原样——计划仍持 ≥2 个同字面键，交事务碰撞兜底响亮（不静
                // 默吞检查、不把他检查行挂进本计划）
                log.warn("变换字面碰撞并桶中止（本检查无该字面下自有影像，保持原键交事务碰撞判定）: "
                        + "job={} literal={} 真值键={} 排除他检查行={}条",
                        job.getId(), shortUid(literal), truthKeys, excludedForeign);
                continue;
            }
            for (String source : sources) {
                qualifiedBySeries.remove(source);
            }
            // 并桶后按路径+文件名定序：重试/追加重放同形（与孪生合并同口径）
            merged.sort(Comparator.comparing(
                    (Image360Record row) -> row.getDocumentPath() == null
                            ? "" : row.getDocumentPath())
                    .thenComparing(row -> row.getDocumentName() == null
                            ? "" : row.getDocumentName()));
            qualifiedBySeries.put(literal, merged);
            mergedSourceUidsByLiteralUid.put(literal, new ArrayList<String>(sources));
            if (!metaByUid.containsKey(literal)) {
                // 字面键不是计划键（keep-old 双采集等形态）：从并桶后首行所属
                // 源真值合成元数据（源键均为台账键，结构性在场）
                synthesized.add(metaByUid.get(sourceByFileKey.get(fileKeyOf(merged.get(0))))
                        .withSeriesInstanceUid(literal));
            }
            log.warn("变换字面碰撞并桶（同检查多真值同落一字面，旧链对齐）: "
                    + "job={} literal={} 真值键={} 并桶影像={}条{}",
                    job.getId(), shortUid(literal), truthKeys, merged.size(),
                    excludedForeign > 0 ? " 排除他检查行=" + excludedForeign + "条" : "");
        }
        if (synthesized.isEmpty()) {
            return seriesMeta;
        }
        List<ParsedSeriesMetadata> effective = new ArrayList<ParsedSeriesMetadata>(seriesMeta);
        effective.addAll(synthesized);
        return effective;
    }

    /**
     * uk 认领 no-op 完成判定（v3.67 uk 批）：全认领 job 的影像行挂邻号
     * 检查名下（发布事务 Fix 已认领跳过），本检查根下 image360 零行、
     * 计划行集恒空——靠工件指纹收口：台账确有工件行 ∧ ≥1 行
     * FAILED+UK_CLAIMED（发布事务 markUkClaimedArtifacts 的认领指纹）
     * ∧ countPending==0（精确对齐追加循环语义：正常发布工件保持 PENDING
     * 不计、jpg 混入不误判死循环——谓词不能用「全部 state≠PENDING」）。
     * sync_series 时序陷阱由此闭合：历史发布事务在 upsert 循环即抛整批
     * 回滚、sync_series 从未落行；复活后发布走通 → persistExamLineage
     * 补落 sync_series → 注册 build 到此判 no-op。
     */
    private boolean isUkClaimedNoOp(SyncJob job) {
        List<SyncArtifact> artifacts = artifactRepository.findByJobIds(
                Collections.singleton(job.getId())).get(job.getId());
        if (artifacts == null || artifacts.isEmpty()) {
            return false;
        }
        boolean hasUkClaimed = false;
        for (SyncArtifact artifact : artifacts) {
            if ("FAILED".equals(artifact.getState())
                    && Image360PublishService.UK_CLAIMED_ERROR_CLASS.equals(artifact.getErrorClass())) {
                hasUkClaimed = true;
                break;
            }
        }
        return hasUkClaimed
                && artifactRepository.countPending(job.getId(), job.getRemoteStudyRoot()) == 0;
    }

    private static boolean belongsToExamRoot(Image360Record row, String examRootPrefix) {
        return examRootPrefix == null
                || (row.getSourceDocumentPath() != null
                        && row.getSourceDocumentPath().startsWith(examRootPrefix));
    }

    /** 并桶去重键：同一物理文件（image360 全局唯一键 documentPath+documentName） */
    private static String fileKeyOf(Image360Record row) {
        return (row.getDocumentPath() == null ? "" : row.getDocumentPath())
                + '\u0000' + (row.getDocumentName() == null ? "" : row.getDocumentName());
    }

    /**
     * 字面桶采集并入真值桶（keep-old dcm，2026-10 keep-old 扩展批，缺陷
     * 修复批 v3.62）：keep-old 保住的旧链 dcm 成功行挂字面键
     * L=transform(T)（旧链写侧变换形），计划真值桶查询（domain+T）对它们
     * 是空集——不采集则 allQualified 空落 waiting「无可注册影像（防御）」
     * 无限重领（陷阱一）。行准入三条件：成功行（1/1，资产在库）∧ sop
     * 非空（⟺解析过 DICOM；jpg 附件结构性无 sop 天然排除，比 file_type
     * 判别更强——无扩展名 DICOM 老行 file_type 显形为数字尾段，按扩展名
     * 收紧会漏）∧ sourceDocumentPath 落本检查根前缀（发现根+检查根、端点
     * 根口径，与发布面 extra-success 归因同一换算——防共享字面键/固定
     * UID 族跨检查混入）。并入后 SOP 去重（真值桶已有的 sop 不重复采集，
     * 两拦笔 kept-N＋新-1 形态天然并桶）＋整桶按路径+文件名定序（重试/
     * 追加重放同形）；assemblePlan 的桶键权威重挂把影像行挂回计划键 T。
     * 与孪生合并互斥：字面键是计划键（成对形态）时不采集（调用方已守卫），
     * twinLiteralBySeriesUid 不动——那是孪生合并双实体守卫的领地，往里
     * 记 T→L 会误武装双实体守卫。
     */
    private void harvestLiteralBucket(SyncJob job, HospitalProfile profile,
                                      String truthUid, String literalUid,
                                      String examRootPrefix,
                                      Map<String, List<Image360Record>> qualifiedBySeries,
                                      List<Image360Record> allQualified) {
        List<Image360Record> truthBucket = qualifiedBySeries.get(truthUid);
        Set<String> knownSops = new HashSet<String>();
        if (truthBucket != null) {
            for (Image360Record row : truthBucket) {
                if (row.getSopInstanceUid() != null) {
                    knownSops.add(row.getSopInstanceUid());
                }
            }
        }
        List<Image360Record> harvested = new ArrayList<Image360Record>();
        for (Image360Record row : image360Repository.findByDomainAndSeries(
                profile.getDomainId(), literalUid)) {
            String sourcePath = row.getSourceDocumentPath();
            if (!row.isSuccessRow()
                    || row.getSopInstanceUid() == null
                    || sourcePath == null
                    || !sourcePath.startsWith(examRootPrefix)) {
                continue;
            }
            // 字面桶行 series≠真值键是预期形态（keep-old 的存在意义），不走
            // build 的归属防御分支（该分支只对真值桶作用域查询负责）
            if (!knownSops.add(row.getSopInstanceUid())) {
                continue; // 真值桶已有同 sop（部分保留形态），去重
            }
            harvested.add(row);
        }
        if (harvested.isEmpty()) {
            return;
        }
        List<Image360Record> bucket = truthBucket != null
                ? truthBucket : new ArrayList<Image360Record>();
        bucket.addAll(harvested);
        bucket.sort(Comparator.comparing(
                (Image360Record row) -> row.getDocumentPath() == null
                        ? "" : row.getDocumentPath())
                .thenComparing(row -> row.getDocumentName() == null
                        ? "" : row.getDocumentName()));
        if (truthBucket == null) {
            qualifiedBySeries.put(truthUid, bucket);
        }
        allQualified.addAll(harvested);
        log.warn("image360 字面桶采集并入真值桶（keep-old dcm）: job={} truth={} literal={} 并入={}条",
                job.getId(), shortUid(truthUid), shortUid(literalUid), harvested.size());
    }

    static String normalizeDicomTime(String rawTime) {
        if (rawTime == null || rawTime.isEmpty()) {
            return "00:00:00";
        }
        int dot = rawTime.indexOf('.');
        String digits = dot > 0 ? rawTime.substring(0, dot) : rawTime;
        if (digits.length() == 6 && digits.chars().allMatch(Character::isDigit)) {
            return digits.substring(0, 2) + ":" + digits.substring(2, 4)
                    + ":" + digits.substring(4, 6);
        }
        return rawTime;
    }

    /**
     * image360 行 → GENERALIMAGE 行（旧 209-214 行 BeanUtils 复制面）。
     * 新链路 image360 不承载 acquisitionDatetime/comments/lastStatusChangeDate/
     * fileMd5（8.4 29 列冻结契约），对应 Oracle 列保持 NULL——新链路自己写入的
     * 行两侧口径一致。
     */
    private Image toImageRow(Image360Record record) {
        Image row = new Image();
        row.setSeriesInstanceUid(record.getSeriesInstanceUid());
        row.setInstanceNumber(record.getInstanceNumber());
        row.setSopInstanceUid(record.getSopInstanceUid());
        row.setPatientOrientation(record.getPatientOrientation());
        row.setImageType(record.getImageType());
        row.setInstanceCreationDate(record.getInstanceCreationDate());
        row.setInstanceCreationTime(record.getInstanceCreationTime());
        row.setAcquisitionNumber(record.getAcquisitionNumber());
        row.setAcquisitionDate(record.getAcquisitionDate());
        row.setAcquisitionTime(record.getAcquisitionTime());
        row.setImageComments(record.getImageComments());
        row.setStorageId(record.getStorageId());
        row.setDocumentPath(record.getDocumentPath());
        row.setDocumentName(record.getDocumentName());
        row.setImagePosition(record.getImagePosition());
        row.setReceiveTime(record.getReceiveTime());
        row.setModality(record.getModality());
        row.setSopClassUid(record.getSopClassUid());
        row.setImageHeight(record.getImageHeight());
        row.setImageWidth(record.getImageWidth());
        row.setBitsAllocated(record.getBitsAllocated());
        row.setBitsStored(record.getBitsStored());
        row.setImageOrientation(record.getImageOrientation());
        return row;
    }

    /** 日志脱敏：UID 只留末 8 字符（#20 口径：日志不落完整标识） */
    private String shortUid(String uid) {
        if (uid == null) {
            return "(null)";
        }
        return uid.length() <= 8 ? "***" : "..." + uid.substring(uid.length() - 8);
    }
}
