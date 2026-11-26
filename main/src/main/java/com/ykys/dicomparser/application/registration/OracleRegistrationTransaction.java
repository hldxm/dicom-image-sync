package com.ykys.dicomparser.application.registration;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.RegistrationPlan;
import com.ykys.dicomparser.domain.model.RegistrationResult;
import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;
import com.ykys.dicomparser.port.OracleRegistrationRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Oracle 单事务注册（代码设计 7.4 / 7.5 / 8.1）：独立 Spring Bean，
 * 避免同类调用导致 @Transactional 失效。事务内幂等规则：
 * 锚定前置——计划 Series UID（行集形态）先行反查 GENERALSERIES，命中即
 * 锚定形态等价的既有 Study 复用（2026-09-22 行 UID 权威批：旧链行集是
 * DWD 归属空间，Study UID 第 3 段恒换字面量 936，文件真值查不到旧行会
 * 重复插检查再撞 Series 归属校验回滚循环）；
 * Study 0 条经现有序列插入、1 条归属一致复用、多条/冲突抛错回滚；
 * Series 已存在必须属于预期 COMMONSTUDYID；
 * SOP 查询不过滤 STATUS，0 条才插入，已存在必须归属预期 Series 且路径契约一致；
 * 任一 Insert 影响行数与预期不符、任何不确定多条或最终计数不完整 → 整体回滚；
 * MySQL 状态 3 绝不在本事务内更新（避免伪跨库事务）。
 * 提交后崩溃恢复（7.5）依赖本类的幂等复用：下轮重建同一计划全部查询命中。
 * 2026-09-23 注册提速批 L2 批量化（判据零变化，仅往返数收敛：500 图检查
 * ≈1533 次 → ≈12 次）：Series 批查一次建 Map 供锚定+ensureSeries 共用；
 * Image SOP 批查一次；计划内同 SOP/同 UID 重复行的核对改走内存对照（等价
 * 原逐行 SELECT 在同事务同连接可见自己未提交 INSERT 的核对语义）；影像插入
 * 收集后 GENERALIMAGE_SEQ 预取+INSERT ALL 批量（影响行数核对不变）；
 * Study 查/插与 Series 补插保持逐行（每检查各 ≤1 次/数行，无批量收益）。
 * 2026-09-24 写侧转化批：plan.transform（医院档 Oracle 写侧变换，对齐中台
 * 工具A归一口径）在本写边界应用——查侧双键（文件真值 ∪ 变换值，原始键
 * 优先：双写窗口检查认真值空间=与变换前行为一致，收敛交回补 SQL）、
 * 插侧改写 UID/患者字段（台账恒存真值）；null=该院不变换，全链逐字节
 * 一致（opt-in）。患者号守卫只在变换键命中且计划真值为纯数字（窄通道
 * 形态）时比对——点分真值命中的是工具A行空间，固定 UID 设备族患者字段
 * 漂移会误伤，不做值级比对。
 * 2026-09-24 外审修复（R1/R2）：ensureSeries 返回「计划真值 UID → 归属行
 * 实体」，影像行归属两字段同源取自归属行——复用真值旧行不再按留底字面值
 * 改写 UID（混合归属根因）；两个字面值撞车在 captureSeriesLiterals 即抛
 * （放行=静默合并、影像误挂后者且返回完整）。
 * 2026-09-30 变换孪生证据批（外审 C29-2 边界2）：孪生合并计划
 * （twinLiteralBySeriesUid 非空）在真值/字面两侧 Oracle 均有既有系列实体
 * 时显式冲突转人工——不预设选边掩盖另一侧已有数据；仅一侧有实体则照旧
 * 原始键优先/字面键承接（双写收敛语义对非孪生系列保持原样）。
 * 2026-10 keep-old dcm 扩展批：计划影像 SOP 批查上提到事务头部（认领环
 * 与 ensureImages 共用，全新检查零额外往返）；{真值, 字面} 双键桶皆空的
 * 计划系列按 SOP 集认领既有 GENERALSERIES 实体（老链实体挂邻号段合成键、
 * 双键不可达的键错位主形态）——认领结果注入 existingSeriesByUid，锚定/
 * ensure 门禁全部零改动复用；跨实体/同实体复用跨计划系列响亮转人工。
 * 2026-10-12 v3.70 modeB 影像证据认领批：Study 形态不等价补第三容忍通道
 * ——影像全集证据（计划影像 SOP 全集在 GENERALIMAGE 恰一行且全挂同一
 * 系列实体＝该实体持有的就是本检查这批文件，SOP 两侧不变换是前提），
 * 落点=锚定环（anchorExistingStudy 抛错前）＋认领门禁（claimSeriesEntities）；
 * 只认既有行不搬影像，部分证据=不认领照旧响亮（modeB 44：设备/医院侧
 * UID 不一致形态——ct-GE 邻近时间戳/纯数字双标识/日期形根）。
 */
@Slf4j
@Service
@DS("master")
public class OracleRegistrationTransaction {

    private final OracleRegistrationRepository repository;

    public OracleRegistrationTransaction(OracleRegistrationRepository repository) {
        this.repository = repository;
    }

    @Transactional(rollbackFor = Exception.class)
    public RegistrationResult register(RegistrationPlan plan) {
        if (plan.isReuseExistingRegistration()) return registerWithExistingEvidence(plan);
        return registerStrict(plan, Collections.emptyMap());
    }

    private RegistrationResult registerStrict(RegistrationPlan plan, Map<String, Series> provenOwners) {
        // 变换档先行留底真值→落库字面映射（ensureSeries 会改写行对象，影像行
        // 仍按计划真值 UID 归属）；两个字面值撞车在计划期即响亮（外审 R2）
        Map<String, String> seriesLiteralByPlanUid = captureSeriesLiterals(plan);
        // L2：Series 批查一次建 Map（锚定前置+ensureSeries 共用；判据顺序不变）
        Map<String, List<Series>> existingSeriesByUid =
                loadExistingSeriesByUid(withoutProvenSeries(plan, provenOwners), seriesLiteralByPlanUid);
        for (Map.Entry<String, Series> owner : provenOwners.entrySet()) {
            existingSeriesByUid.put(owner.getKey(), new ArrayList<>(Collections.singletonList(owner.getValue())));
        }
        // L2：SOP 批查一次建 Map——SOP 级实体认领环与 ensureImages 共用一份
        // 结果，全新检查（绝大多数流量）认领零额外往返
        Map<String, List<Image>> existingImagesBySop = loadExistingImagesBySop(plan);
        // keep-old dcm：{真值, 字面} 双键桶皆空的计划系列按 SOP 集认领既有
        // 实体（fallback-only，注入 existingSeriesByUid 后锚定/ensure 门禁
        // 零改动复用）
        claimSeriesEntities(plan, existingSeriesByUid, existingImagesBySop);
        Study study = anchorExistingStudy(plan, existingSeriesByUid, existingImagesBySop);
        if (study == null) {
            study = ensureStudy(plan);
        }
        // 计划真值 UID → 归属行实体（新插或复用既存行）——影像行归属与落库
        // UID 从同一实体取值，杜绝"ID 取自行 A、UID 指向行 B"的混合挂接
        // （外审 R1）
        Map<String, Series> seriesByPlanUid = ensureSeries(plan, study, existingSeriesByUid);
        // claimed-elsewhere 认领 SOP 收集（v3.68 uk 认领证据批）：编排补记
        // 认领台账，验证面按认领口径核对（不进本检查期望面）
        List<String> claimedSops = new ArrayList<String>();
        int imageCount = ensureImages(plan, seriesByPlanUid, existingImagesBySop, claimedSops);
        verifyInTransaction(plan, study, seriesByPlanUid);

        return RegistrationResult.complete(plan.getExpectedSeriesCount(),
                plan.getExpectedImageCount(), seriesByPlanUid.size(), imageCount, claimedSops);
    }

    /** 已登记部分按实际三表链认领，注册计划只留下缺失影像，不能因任一旧行冲突整笔跳过。 */
    private RegistrationResult registerWithExistingEvidence(RegistrationPlan plan) {
        Set<String> plannedSeries = new HashSet<>();
        for (Series series : plan.getSeries()) plannedSeries.add(series.getSeriesInstanceUid());
        Set<String> plannedSops = new HashSet<>();
        for (Image image : plan.getImages()) {
            if (!plannedSeries.contains(image.getSeriesInstanceUid()) || !plannedSops.add(image.getSopInstanceUid())) {
                throw new ContractViolationException("登记计划影像归属缺失或 SOP 重复");
            }
        }
        if (plan.getImages().isEmpty() || plan.getExpectedImageCount() != plan.getImages().size()
                || plan.getExpectedSeriesCount() != plan.getSeries().size()) {
            throw new ContractViolationException("登记计划行数不完整");
        }
        ExistingOracleRegistrationProof proof = new ExistingOracleRegistrationProof(repository);
        Map<String, Series> existing = proof.verify(plan, loadExistingImagesBySop(plan));
        Set<String> reusedSops = new LinkedHashSet<>(existing.keySet());
        List<Image> missing = new ArrayList<>();
        Set<String> missingSeries = new LinkedHashSet<>();
        for (Image image : plan.getImages()) {
            if (!existing.containsKey(image.getSopInstanceUid())) {
                Image copy = new Image();
                org.springframework.beans.BeanUtils.copyProperties(image, copy);
                missing.add(copy);
                missingSeries.add(image.getSeriesInstanceUid());
            }
        }
        if (!missing.isEmpty()) {
            // 只对同一检查内的部分登记系列，用已登记 SOP 的真实归属消歧。
            // 纯旧系列不再参与新影像的锚定，避免已登记的历史分裂阻断另一全新系列。
            Map<String, Series> provenOwners = new HashMap<>();
            for (Image image : plan.getImages()) {
                String uid = image.getSeriesInstanceUid();
                Series owner = existing.get(image.getSopInstanceUid());
                if (owner == null || !missingSeries.contains(uid)) continue;
                if (!formEquivalentStudyUid(owner.getStudyInstanceUid(), plan.getStudy().getStudyInstanceUid())) {
                    // 异检查旧影像只认领，不据此给新影像选择检查；新影像仍走自己的计划。
                    continue;
                }
                Series previous = provenOwners.putIfAbsent(uid, owner);
                if (previous != null && !Objects.equals(previous.getCommonSeriesId(), owner.getCommonSeriesId())) {
                    throw new ContractViolationException("待补影像的系列存在多个既有实体，不能确定新增归属");
                }
            }
            RegistrationPlan pending = subset(plan, missingSeries, missing);
            RegistrationResult pendingResult = registerStrict(pending, provenOwners);
            // 两次读取之间可能被另一检查登记；保留严格分支新发现的认领，供完成审计和复核使用。
            reusedSops.addAll(pendingResult.getClaimedSopInstanceUids());
            // 逐 SOP 确认新增与已存在部分都在场；插入失败、少行、父链缺失均抛错回滚。
            if (proof.verify(plan, loadExistingImagesBySop(plan)).size() != plannedSops.size()) {
                throw new ContractViolationException("登记完成核验仍有 Oracle 缺失影像");
            }
        }
        return RegistrationResult.complete(plan.getExpectedSeriesCount(), plan.getExpectedImageCount(),
                plan.getExpectedSeriesCount(), plan.getExpectedImageCount(), new ArrayList<>(reusedSops));
    }

    private static RegistrationPlan withoutProvenSeries(RegistrationPlan plan, Map<String, Series> proven) {
        if (proven.isEmpty()) return plan;
        Set<String> keys = new HashSet<>();
        for (Series series : plan.getSeries()) {
            if (!proven.containsKey(series.getSeriesInstanceUid())) keys.add(series.getSeriesInstanceUid());
        }
        return subset(plan, keys, plan.getImages());
    }

    private static RegistrationPlan subset(RegistrationPlan plan, Set<String> keys, List<Image> images) {
        List<Series> series = new ArrayList<>();
        for (Series row : plan.getSeries()) {
            if (!keys.contains(row.getSeriesInstanceUid())) continue;
            Series copy = new Series();
            org.springframework.beans.BeanUtils.copyProperties(row, copy);
            series.add(copy);
        }
        Study study = new Study();
        org.springframework.beans.BeanUtils.copyProperties(plan.getStudy(), study);
        Map<String, String> twins = new HashMap<>(plan.getTwinLiteralBySeriesUid());
        twins.keySet().retainAll(keys);
        Map<String, List<String>> merged = new HashMap<>(plan.getMergedSourceUidsByLiteralUid());
        merged.keySet().retainAll(keys);
        Set<String> verified = new HashSet<>(plan.getVerifiedSeriesUids());
        verified.retainAll(keys);
        return new RegistrationPlan(study, series, images, series.size(), images.size(), plan.getJobKey(),
                plan.getTransform(), twins, merged, verified);
    }

    /**
     * 变换档：计划 Series 真值 UID → 落库字面值（applySeriesUid 纯函数）。
     * ensureSeries 改写行对象后真值键即丢失，而影像行携带的是真值 UID——
     * 必须在任何改写前留底。未配变换返回空 Map（恒等：真值=字面）。
     * 两个字面值撞车（两个不同计划真值 UID 变换后同值）在此即抛：放行会
     * 静默合并——落库两行同字面 UID、影像行全数误挂最后注册的 Series、
     * 注册仍返回完整（外审 R2，2026-09-24）。
     */
    private static Map<String, String> captureSeriesLiterals(RegistrationPlan plan) {
        if (plan.getTransform() == null) {
            return Collections.emptyMap();
        }
        Map<String, String> literalByPlanUid =
                new HashMap<String, String>(plan.getSeries().size() * 2);
        Map<String, String> planUidByLiteral =
                new HashMap<String, String>(plan.getSeries().size() * 2);
        for (Series expected : plan.getSeries()) {
            String planUid = expected.getSeriesInstanceUid();
            String literal = plan.getTransform().applySeriesUid(planUid);
            literalByPlanUid.put(planUid, literal);
            String prior = planUidByLiteral.putIfAbsent(literal, planUid);
            if (prior != null && !prior.equals(planUid)) {
                throw new ContractViolationException(
                        "变换后 Series UID 碰撞（两个计划真值同落库字面值），回滚: "
                        + shortUid(prior) + " 与 " + shortUid(planUid)
                        + " 字面=" + shortUid(literal));
            }
        }
        return literalByPlanUid;
    }

    /**
     * 计划 Series UID（去重）一次 IN 反查，按 uid 分组。锚定环与 ensureSeries
     * 共用同一份快照——两环之间本事务只写 GENERALSTUDY/GENERALSERIES 新行，
     * 后者写入即时登记回 Map（见 ensureSeries），语义等价原逐行 SELECT 的
     * 同事务可见性。
     * 变换档（2026-09-24 写侧转化批）：查键=真值 ∪ 字面值去重（真值已在 933
     * 空间的接管行集=恒等键，天然去重）；行集按字面 UID 归桶后回填计划真值
     * 键——原始桶非空优先（双写窗口检查两空间都有行时认真值空间=与变换前
     * 行为一致，偏差记录进设计文档、收敛交回补 SQL）。并桶键（2026-10-09
     * collision-4 外审判实修复 R2）另把源真值键并入查键集并按「恰 1 承接/
     * ≥2 显式冲突」裁桶归属。Map 键=计划 Series UID，锚定环与 ensureSeries
     * 按计划键取行，取用方零改动。
     */
    private Map<String, List<Series>> loadExistingSeriesByUid(
            RegistrationPlan plan, Map<String, String> seriesLiteralByPlanUid) {
        Set<String> keys = new LinkedHashSet<String>();
        for (Series expected : plan.getSeries()) {
            keys.add(expected.getSeriesInstanceUid());
        }
        keys.addAll(seriesLiteralByPlanUid.values());
        // 并桶源键并入查键集（2026-10-09 collision-4 外审判实修复 R2）：工厂
        // 并桶把计划键收敛为字面后，源真值空间的既有实体经计划键不可达——
        // 不并入则 ensureSeries 补插第二行、既有真值行成孤儿且验证持续假失败
        for (List<String> sources : plan.getMergedSourceUidsByLiteralUid().values()) {
            keys.addAll(sources);
        }
        Map<String, List<Series>> byUid = new HashMap<String, List<Series>>();
        for (Series row : repository.findSeriesByInstanceUids(new ArrayList<>(keys))) {
            byUid.computeIfAbsent(row.getSeriesInstanceUid(), k -> new ArrayList<>()).add(row);
        }
        if (seriesLiteralByPlanUid.isEmpty()) {
            return byUid;
        }
        Map<String, List<Series>> byPlanUid =
                new HashMap<String, List<Series>>(plan.getSeries().size() * 2);
        for (Series expected : plan.getSeries()) {
            String planUid = expected.getSeriesInstanceUid();
            if (byPlanUid.containsKey(planUid)) {
                continue;
            }
            List<Series> rawBucket = byUid.get(planUid);
            List<Series> literalBucket = byUid.get(seriesLiteralByPlanUid.get(planUid));
            // 孪生合并双实体冲突（2026-09-30 变换孪生证据批，外审 C29-2 边界2）：
            // 证据核验合并的孪生系列在真值/字面两侧 Oracle 各有既有实体——
            // 两侧都是已注册资产，任何选边都会把另一侧影像留成孤儿/错挂，
            // 显式冲突转人工裁决（孪生键限定面：非孪生系列的双写窗口收敛
            // 语义=原始键优先，保持原样不受本守卫影响）
            if (plan.getTwinLiteralBySeriesUid().containsKey(planUid)
                    && rawBucket != null && !rawBucket.isEmpty()
                    && literalBucket != null && !literalBucket.isEmpty()) {
                throw new ContractViolationException(
                        "变换孪生合并双实体冲突（真值/字面两侧均有既有系列行），转人工裁决: "
                                + shortUid(planUid) + "/"
                                + shortUid(seriesLiteralByPlanUid.get(planUid)));
            }
            // 并桶键桶归属（R2）：桶键=字面 L，候选=字面侧 ∪ 全体源真值侧的
            // 既有实体（源键已并入查键集）。≥2 非空＝两侧都是已注册资产，
            // 任何承接都会掩盖另一侧（与孪生双实体同一裁定）显式冲突转人工；
            // 恰 1＝承接复用（ensureSeries 复用既有行实体、影像挂该实体，
            // 不造第二个系列行）；全空＝键保持缺席走补插（既有语义）
            List<String> mergedSources = plan.getMergedSourceUidsByLiteralUid().get(planUid);
            if (mergedSources != null) {
                List<Series> adopted = rawBucket != null && !rawBucket.isEmpty()
                        ? rawBucket : null;
                for (String source : mergedSources) {
                    if (source.equals(planUid)) {
                        continue; // 字面键自身成键形态已计入 rawBucket
                    }
                    List<Series> bucket = byUid.get(source);
                    if (bucket == null || bucket.isEmpty()) {
                        continue;
                    }
                    if (adopted != null) {
                        throw new ContractViolationException(
                                "变换字面并桶多实体冲突（字面/源真值两侧均有既有系列行），转人工裁决: "
                                        + shortUid(planUid) + "/" + shortUid(source));
                    }
                    adopted = bucket;
                }
                if (adopted != null) {
                    byPlanUid.put(planUid, adopted);
                }
                continue;
            }
            if (rawBucket != null && !rawBucket.isEmpty()) {
                byPlanUid.put(planUid, rawBucket);
                continue;
            }
            if (literalBucket != null && !literalBucket.isEmpty()) {
                byPlanUid.put(planUid, literalBucket);
            }
            // 两桶皆空：键保持缺席——ensureSeries 补插后 computeIfAbsent 建可变
            // 清单登记回真值键，与未配变换路径同一语义（计划内同 UID 重复行
            // 同款响亮），绝不预塞不可变空清单（add 即 UnsupportedOperation）
        }
        return byPlanUid;
    }

    /**
     * L2：计划影像 SOP 批查一次建 Map（不过滤 STATUS；去重后 IN，仓储实现
     * 负责分批）——SOP 级实体认领环与 ensureImages 共用一份结果（自
     * ensureImages 原地内联段上提，语义零变化）。
     */
    private Map<String, List<Image>> loadExistingImagesBySop(RegistrationPlan plan) {
        List<String> sops = new ArrayList<String>(plan.getImages().size());
        Map<String, List<Image>> existingBySop =
                new HashMap<String, List<Image>>(plan.getImages().size() * 2);
        for (Image expected : plan.getImages()) {
            if (existingBySop.putIfAbsent(expected.getSopInstanceUid(),
                    new ArrayList<Image>()) == null) {
                sops.add(expected.getSopInstanceUid());
            }
        }
        for (Image row : repository.findImagesBySopInstanceUids(sops)) {
            existingBySop.get(row.getSopInstanceUid()).add(row);
        }
        return existingBySop;
    }

    private void claimSeriesEntities(RegistrationPlan plan,
                                     Map<String, List<Series>> existingSeriesByUid,
                                     Map<String, List<Image>> existingImagesBySop) {
        if (plan.getTransform() == null && plan.getVerifiedSeriesUids().isEmpty()) {
            return;
        }
        // 同实体复用守卫对照面：键解析侧（真值/字面/孪生承接）既有桶的
        // commonSeriesId 先登记
        Map<Integer, String> planUidBySeriesId = new HashMap<Integer, String>();
        for (Map.Entry<String, List<Series>> entry : existingSeriesByUid.entrySet()) {
            for (Series row : entry.getValue()) {
                planUidBySeriesId.putIfAbsent(row.getCommonSeriesId(), entry.getKey());
            }
        }
        List<ClaimCandidate> candidates = new ArrayList<ClaimCandidate>();
        for (Series expected : plan.getSeries()) {
            String planUid = expected.getSeriesInstanceUid();
            if (plan.getTransform() == null && !plan.getVerifiedSeriesUids().contains(planUid)) continue;
            List<Series> bucket = existingSeriesByUid.get(planUid);
            if (bucket != null && !bucket.isEmpty()) {
                continue;
            }
            List<Image> matched = new ArrayList<Image>();
            for (Image image : plan.getImages()) {
                if (planUid.equals(image.getSeriesInstanceUid())) {
                    List<Image> rows = existingImagesBySop.get(image.getSopInstanceUid());
                    if (rows != null) {
                        matched.addAll(rows);
                    }
                }
            }
            Integer claimedSeriesId = null;
            Set<String> ownerSeriesUids = new LinkedHashSet<String>();
            for (Image row : matched) {
                if (claimedSeriesId == null) {
                    claimedSeriesId = row.getCommonSeriesId();
                } else if (!claimedSeriesId.equals(row.getCommonSeriesId())) {
                    throw new ContractViolationException(
                            "GENERALIMAGE 认领跨实体（同系列 SOP 分属多个 Series），转人工: planUid="
                                    + shortUid(planUid) + " sop=" + shortUid(row.getSopInstanceUid())
                                    + " 实体=" + claimedSeriesId + "/" + row.getCommonSeriesId());
                }
                ownerSeriesUids.add(row.getSeriesInstanceUid());
            }
            if (claimedSeriesId == null) {
                continue; // SOP 集在库内无行=真新系列，走插入路径
            }
            String priorOwner = planUidBySeriesId.putIfAbsent(claimedSeriesId, planUid);
            if (priorOwner != null && !priorOwner.equals(planUid)) {
                throw new ContractViolationException(
                        "认领实体复用跨计划系列（两计划键同落一 Series 实体），转人工: 实体="
                                + claimedSeriesId + " " + shortUid(priorOwner)
                                + "/" + shortUid(planUid));
            }
            List<Series> claimed = new ArrayList<Series>();
            for (Series candidate : repository.findSeriesByInstanceUids(
                    new ArrayList<String>(ownerSeriesUids))) {
                if (claimedSeriesId.equals(candidate.getCommonSeriesId())) {
                    claimed.add(candidate);
                }
            }
            if (claimed.isEmpty()) {
                throw new ContractViolationException(
                        "认领影像行存在而系列行缺失，转人工: planUid="
                                + shortUid(planUid) + " 实体=" + claimedSeriesId);
            }
            if (claimed.size() > 1) {
                throw new ContractViolationException(
                        "认领系列行不唯一（同实体多行），转人工: planUid="
                                + shortUid(planUid) + " 实体=" + claimedSeriesId
                                + " 行数=" + claimed.size());
            }
            // 认领门禁（v3.67 uk 批领地补强＋v3.70 影像全集证据）：认领行挂的
            // Study 与计划 Study 形态不等价且窄通道不适用（点分真值）时，
            // v3.70 补第三通道——该系列计划影像 SOP 全集恰一行一行挂同一认领
            // 实体（seriesImagesFullyOnEntity）＝影像全集认领，容忍放行；
            // 证据不全＝不注入、ensureSeries 走全新插入（认领是 fallback-only
            // 增量，落回插入零损失；影像侧由 ensureImages 的
            // claimed-elsewhere 口径接手）
            String planStudyUid = plan.getStudy().getStudyInstanceUid();
            boolean formEquivalentClaim = formEquivalentStudyUid(
                    claimed.get(0).getStudyInstanceUid(), planStudyUid);
            boolean claimNarrowChannel = narrowChannelApplicable(planStudyUid);
            boolean admittedByEquivalence = formEquivalentClaim || claimNarrowChannel;
            if (!admittedByEquivalence) {
                if (!seriesImagesFullyOnEntity(plan, planUid, claimedSeriesId, existingImagesBySop)) {
                    log.warn("认领系列行 Study 形态不等价，不认领落回插入: planUid={} 实体study={} 计划study={}",
                            shortUid(planUid), shortUid(claimed.get(0).getStudyInstanceUid()),
                            shortUid(planStudyUid));
                    continue;
                }
                // v3.72 路径契约前置（v3.73 拆分）：全集证据成立但保留资产
                // 路径与本检查期望分叉（注入后 ensureImages 必撞「路径契约
                // 不一致」整批 QUAR）时，不升级，保持 claimed-elsewhere 回退
                // （保留资产＋记认领，父版本行为）——逐候选判定，与计划序无关
                if (!claimedImagePathsCompatible(plan, planUid, existingImagesBySop)) {
                    log.warn("series 实体影像全集认领不升级锚定（路径契约不一致），落回 claimed-elsewhere: planUid={} 实体study={} 计划study={}",
                            shortUid(planUid), shortUid(claimed.get(0).getStudyInstanceUid()),
                            shortUid(planStudyUid));
                    continue;
                }
            }
            candidates.add(new ClaimCandidate(planUid, claimed.get(0), admittedByEquivalence));
        }
        injectClaimCandidates(plan, candidates, existingSeriesByUid);
    }

    /** 认领候选（v3.73 两遍式）：候选系列行＋逐候选已判定的准入通道
     *  （形态等价/窄通道＝无条件注入档；第三通道全集证据＝统筹裁决档） */
    private static final class ClaimCandidate {
        final String planUid;
        final Series row;
        final boolean admittedByEquivalence;

        ClaimCandidate(String planUid, Series row, boolean admittedByEquivalence) {
            this.planUid = planUid;
            this.row = row;
            this.admittedByEquivalence = admittedByEquivalence;
        }
    }

    /** 同检查锚等值：Study 归属两字段（数字 id＋UID 形态）一致才视为同一检查 */
    private static boolean sameExamAnchor(Series first, Series second) {
        return Objects.equals(first.getCommonStudyId(), second.getCommonStudyId())
                && Objects.equals(first.getStudyInstanceUid(), second.getStudyInstanceUid());
    }

    /**
     * v3.73 认领统筹裁决与注入（外审 R1：候选发现与升级提交拆开，结论不
     * 依赖计划序）。参照锚＝键解析桶（真值/字面/孪生承接）∪ 形态等价/窄
     * 通道候选——后者按既有语义无条件注入，与键桶或彼此的冲突交锚定环
     * 「跨多个检查」响亮（父版本行为）。异检查候选（第三通道全集证据）在
     * 注入前统一裁决：有参照锚且同检查＝升级注入；异检查＝落回
     * claimed-elsewhere（保留资产＋记认领，父版本行为）；本检查在库内无
     * 任何参照锚时全体异检查候选须同一检查——分裂＝资产散在多个不等价
     * 检查名下，新系列/新影像归属无从裁断（靠先到者选边即顺序依赖），
     * 响亮转人工且零注入（父版本锚定环「跨多个检查」同款拒绝语义）。
     */
    private static void injectClaimCandidates(RegistrationPlan plan, List<ClaimCandidate> candidates,
            Map<String, List<Series>> existingSeriesByUid) {
        if (candidates.isEmpty()) {
            return;
        }
        Series reference = null;
        boolean referenceConflict = false;
        for (Map.Entry<String, List<Series>> entry : existingSeriesByUid.entrySet()) {
            if (entry.getValue().isEmpty()) {
                continue;
            }
            Series row = entry.getValue().get(0);
            if (reference == null) {
                reference = row;
            } else if (!sameExamAnchor(reference, row)) {
                referenceConflict = true;
            }
        }
        for (ClaimCandidate candidate : candidates) {
            if (!candidate.admittedByEquivalence) {
                continue;
            }
            if (reference == null) {
                reference = candidate.row;
            } else if (!sameExamAnchor(reference, candidate.row)) {
                referenceConflict = true;
            }
        }
        if (reference == null) {
            Series foreignSeen = null;
            for (ClaimCandidate candidate : candidates) {
                if (candidate.admittedByEquivalence) {
                    continue;
                }
                if (foreignSeen == null) {
                    foreignSeen = candidate.row;
                    continue;
                }
                if (!sameExamAnchor(foreignSeen, candidate.row)) {
                    throw new ContractViolationException(
                            "GENERALSERIES 认领候选跨多个检查（无本检查锚点，不确定归属），转人工: planUid="
                                    + shortUid(candidate.planUid) + " 实体study="
                                    + shortUid(candidate.row.getStudyInstanceUid()) + " 先候选study="
                                    + shortUid(foreignSeen.getStudyInstanceUid()));
                }
            }
        }
        String planStudyUid = plan.getStudy().getStudyInstanceUid();
        for (ClaimCandidate candidate : candidates) {
            boolean upgrade = candidate.admittedByEquivalence || reference == null
                    || (!referenceConflict && sameExamAnchor(reference, candidate.row));
            if (!upgrade) {
                log.warn("series 实体影像全集认领不升级锚定（计划锚点不一致），落回 claimed-elsewhere: planUid={} 实体study={} 计划study={}",
                        shortUid(candidate.planUid), shortUid(candidate.row.getStudyInstanceUid()),
                        shortUid(planStudyUid));
                continue;
            }
            if (!candidate.admittedByEquivalence) {
                log.warn("series 实体影像全集认领（形态不等价容忍）: planUid={} 实体study={} 计划study={}",
                        shortUid(candidate.planUid), shortUid(candidate.row.getStudyInstanceUid()),
                        shortUid(planStudyUid));
            }
            existingSeriesByUid.put(candidate.planUid,
                    new ArrayList<Series>(Collections.singletonList(candidate.row)));
            log.warn("GENERALSERIES 认领字面锚定（SOP 级实体认领，keep-old）: planUid={} 实体seriesUid={} commonSeriesId={}",
                    shortUid(candidate.planUid), shortUid(candidate.row.getSeriesInstanceUid()),
                    candidate.row.getCommonSeriesId());
        }
    }

    /**
     * 锚定前置（2026-09-22 行 UID 权威批）：旧链存量检查的 GENERALSERIES
     * 行用 DWD/工具A 归属 ID 空间（Series UID 第 3 段恒换字面量 933、Study
     * UID 第 3 段换 936），与文件设备 UID 是两套编号——注册计划的 Study UID
     * 取自文件解析真值，直接 ensureStudy 查不到 936 形旧行会重复插检查、
     * ensureSeries 再撞归属校验回滚循环。先行按计划 Series UID（行集形态，
     * 经 sync_series 自然流入）反查（SERIESINSTANCEUID 索引列）：命中即库
     * 内已有同一检查的旧行，锚定其 Study 复用，缺的 Series/影像补插在锚下；
     * 全命中=零写入 fast path（存量主体形态，Oracle 早已注册全）。锚定后
     * ensureSeries 内的逐行反查幂等复用不受影响（同一索引列，代价为多一轮
     * 只读查询）。不推导原则：933/936 永不出现在代码里，全部读自库内既有值。
     * 锚定规则：命中行须全部同一 STUDYINSTANCEUID+COMMONSTUDYID，且该 Study
     * UID 与计划 Study UID 形态等价（相等，或点分且段数≥4 且除第 3 段外全
     * 等——只比对两个既有值，不生成任何 UID），或计划 Study UID 无点分走
     * 窄通道（纯数字设备真值信任行集归属，2026-09-24 dr 批）；2026-10-12
     * v3.70 modeB 批补第三通道——形态不等价且窄通道不适用时，命中系列实体
     * 持有本检查计划影像 SOP 全集（影像全集证据，见 anchoredSeriesImagesFullyClaimed）
     * ＝源头 Study UID 不一致形态（设备/医院侧），容忍锚定（只认既有行不搬
     * 影像）；锚定检查行缺失/多条、跨多个检查、形态不等价且影像证据不全
     * （真不同检查）→ 抛错回滚，与既有归属冲突同语义。
     * 无任何命中 → 返回 null 走常规插入路径（新检查）。
     */
    private Study anchorExistingStudy(RegistrationPlan plan,
                                      Map<String, List<Series>> existingSeriesByUid,
                                      Map<String, List<Image>> existingImagesBySop) {
        Series anchorRow = null;
        for (Series expected : plan.getSeries()) {
            List<Series> existing = existingSeriesByUid.getOrDefault(
                    expected.getSeriesInstanceUid(), Collections.emptyList());
            if (existing.isEmpty()) {
                continue;
            }
            if (existing.size() > 1) {
                throw new ContractViolationException("GENERALSERIES 同UID多行（不确定归属），回滚: "
                        + shortUid(expected.getSeriesInstanceUid()) + " 行数=" + existing.size());
            }
            Series found = existing.get(0);
            if (anchorRow == null) {
                anchorRow = found;
                continue;
            }
            if (!Objects.equals(found.getStudyInstanceUid(), anchorRow.getStudyInstanceUid())
                    || !Objects.equals(found.getCommonStudyId(), anchorRow.getCommonStudyId())) {
                throw new ContractViolationException("GENERALSERIES 既有行跨多个检查（不确定归属），回滚: "
                        + shortUid(expected.getSeriesInstanceUid())
                        + " 库内studyId=" + found.getCommonStudyId()
                        + "/" + anchorRow.getCommonStudyId());
            }
        }
        if (anchorRow == null) {
            return null;
        }
        String anchorStudyUid = anchorRow.getStudyInstanceUid();
        boolean formEquivalent = formEquivalentStudyUid(
                anchorStudyUid, plan.getStudy().getStudyInstanceUid());
        boolean narrowChannel = narrowChannelApplicable(plan.getStudy().getStudyInstanceUid());
        boolean imageClaimTolerated = false;
        if (!formEquivalent && !narrowChannel) {
            // v3.70 第三通道：影像全集证据（SOP 两侧不变换 ⇒ 全集在场=实体身份
            // 证明）。部分证据=不认领照旧响亮，绝不放大信任
            imageClaimTolerated = anchoredSeriesImagesFullyClaimed(
                    plan, existingSeriesByUid, existingImagesBySop);
            if (!imageClaimTolerated) {
                throw new ContractViolationException("GENERALSERIES 已存在但不属于预期检查（Study UID 形态不等价）: "
                        + shortUid(anchorRow.getSeriesInstanceUid())
                        + " 库内study=" + shortUid(anchorStudyUid)
                        + " 计划study=" + shortUid(plan.getStudy().getStudyInstanceUid()));
            }
            log.warn("series 实体影像全集认领（形态不等价容忍）: seriesUid={} 库内study={} 计划study={}",
                    shortUid(anchorRow.getSeriesInstanceUid()), shortUid(anchorStudyUid),
                    shortUid(plan.getStudy().getStudyInstanceUid()));
        }
        List<Study> anchorStudies = repository.findStudiesByInstanceUid(anchorStudyUid);
        if (anchorStudies.isEmpty()) {
            throw new ContractViolationException("GENERALSERIES 既有行锚定的检查行缺失，回滚: "
                    + shortUid(anchorRow.getSeriesInstanceUid())
                    + " 库内study=" + shortUid(anchorStudyUid));
        }
        if (anchorStudies.size() > 1) {
            throw new ContractViolationException("GENERALSTUDY 同UID多行（不确定归属），回滚: "
                    + shortUid(anchorStudyUid) + " 行数=" + anchorStudies.size());
        }
        Study anchor = anchorStudies.get(0);
        if (!hospitalIdMatches(anchor.getHospitalId(), plan.getStudy().getHospitalId())) {
            throw new ContractViolationException("GENERALSTUDY 已存在但归属冲突（HOSPITALID）: "
                    + shortUid(anchorStudyUid)
                    + " 库内=" + anchor.getHospitalId() + " 计划=" + plan.getStudy().getHospitalId());
        }
        if (formEquivalent) {
            log.info("GENERALSTUDY 锚定复用（存量形态等价）: commonStudyId={} 库内study={} 计划study={}",
                    anchor.getCommonStudyId(), shortUid(anchorStudyUid),
                    shortUid(plan.getStudy().getStudyInstanceUid()));
        } else if (narrowChannel) {
            log.info("GENERALSTUDY 锚定复用（窄通道：纯数字计划真值信任行集归属）: commonStudyId={} 库内study={} 计划study={}",
                    anchor.getCommonStudyId(), shortUid(anchorStudyUid),
                    shortUid(plan.getStudy().getStudyInstanceUid()));
        } else {
            log.info("GENERALSTUDY 锚定复用（形态不等价容忍：影像全集认领）: commonStudyId={} 库内study={} 计划study={}",
                    anchor.getCommonStudyId(), shortUid(anchorStudyUid),
                    shortUid(plan.getStudy().getStudyInstanceUid()));
        }
        return anchor;
    }

    /**
     * v3.70 影像全集证据（锚定环，2026-10-12 modeB 批）：有既有行的计划系列
     * 逐个核验——该系列计划影像 SOP 全部在 GENERALIMAGE 既有快照恰一行且
     * 全挂锚定行实体（commonSeriesId 一致）。SOP 两侧不变换（变换只动 Study
     * 936/Series 933 段 3），全集在场＝锚定实体持有的就是本检查这批文件，
     * Study UID 形态不等价降级为源头 UID 不一致形态。无既有行的系列不参与
     * （锚定身份由命中系列承载）；任一系列证据不全＝整体不认领（部分证据
     * 不放大信任，落回原响亮语义）。
     */
    private static boolean anchoredSeriesImagesFullyClaimed(RegistrationPlan plan,
            Map<String, List<Series>> existingSeriesByUid, Map<String, List<Image>> existingImagesBySop) {
        for (Series expected : plan.getSeries()) {
            List<Series> existing = existingSeriesByUid.getOrDefault(
                    expected.getSeriesInstanceUid(), Collections.emptyList());
            if (existing.isEmpty()) {
                continue;
            }
            if (!seriesImagesFullyOnEntity(plan, expected.getSeriesInstanceUid(),
                    existing.get(0).getCommonSeriesId(), existingImagesBySop)) {
                return false;
            }
        }
        return true;
    }

    /**
     * v3.70 影像全集证据（单系列）：seriesUid 的全部计划影像 SOP 在既有快照
     * 恰一行且 commonSeriesId==entityId——多行=真分歧不认领、缺行=证据不全
     * 不认领、挂他实体=键命中但资产不在本实体不认领。该系列无计划影像
     * （防御面）＝无从证明，返回 false。
     */
    private static boolean seriesImagesFullyOnEntity(RegistrationPlan plan, String seriesUid,
            Integer entityId, Map<String, List<Image>> existingImagesBySop) {
        boolean anyExpected = false;
        for (Image image : plan.getImages()) {
            if (!seriesUid.equals(image.getSeriesInstanceUid())) {
                continue;
            }
            anyExpected = true;
            List<Image> rows = existingImagesBySop.get(image.getSopInstanceUid());
            if (rows == null || rows.size() != 1
                    || !entityId.equals(rows.get(0).getCommonSeriesId())) {
                return false;
            }
        }
        return anyExpected;
    }

    /**
     * v3.72 第三通道升级前置（路径契约兼容，v3.73 起为逐候选门禁）：该系列
     * 全部计划影像在既有
     * 快照的恰一行，documentPath/documentName 须与本检查期望一致（与
     * ensureImages 幂等路径校验同款字段）——升级为锚定后既有行按本检查
     * 幂等口径核对，Oracle 保留资产与本地副本路径分叉必被路径守卫拦下
     * 转 QUAR；此时保留资产＋记认领（claimed-elsewhere 不要求同路径）
     * 优于强制认领。
     */
    private static boolean claimedImagePathsCompatible(RegistrationPlan plan, String seriesUid,
            Map<String, List<Image>> existingImagesBySop) {
        for (Image image : plan.getImages()) {
            if (!seriesUid.equals(image.getSeriesInstanceUid())) {
                continue;
            }
            List<Image> rows = existingImagesBySop.get(image.getSopInstanceUid());
            if (rows == null || rows.size() != 1) {
                return false;
            }
            if (!Objects.equals(rows.get(0).getDocumentPath(), image.getDocumentPath())
                    || !Objects.equals(rows.get(0).getDocumentName(), image.getDocumentName())) {
                return false;
            }
        }
        return true;
    }

    /** Study UID 形态等价：两值相等；或均为点分 UID 且段数≥4 且除第 3 段
     *  外逐段相等（旧链 DWD 空间 Study UID 第 3 段恒换字面量 936——同一
     *  检查的行空间/设备空间两套编号，2026-09-22）。只比对既有值，不推导
     *  任何 UID；纯数字短 UID（无点分）按字面等价，数字与点分互不登对。
     *  可见性验证的锚定检查行解析共用同一判据（单一来源勿复制漂移） */
    public static boolean formEquivalentStudyUid(String a, String b) {
        if (Objects.equals(a, b)) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        String[] pa = a.split("\\.", -1);
        String[] pb = b.split("\\.", -1);
        if (pa.length != pb.length || pa.length < 4) {
            return false;
        }
        for (int i = 0; i < pa.length; i++) {
            if (i == 2) {
                continue;
            }
            if (!pa[i].equals(pb[i])) {
                return false;
            }
        }
        return true;
    }

    /** 窄通道适用（2026-09-24 dr 纯数字批）：计划 Study UID 无点分——DR 设备
     *  纯数字短真值与旧链点分 936 形互无段可对，形态等价无从建立。此时
     *  Study UID 串不再作归属证据，归属改由锚定环既证事实承担：计划 Series
     *  行集全体命中同一检查且行集唯一、检查行唯一、HOSPITALID 一致（含
     *  数字↔数字不等的锚行——行集命中谁，检查就是谁）。点分真值不进此
     *  通道（形态等价判据照旧，真跨检查照拦）。可见性验证的锚定检查行
     *  解析共用同一判据（单一来源勿复制漂移）。 */
    public static boolean narrowChannelApplicable(String planStudyUid) {
        return planStudyUid != null && planStudyUid.indexOf('.') < 0;
    }

    /**
     * Study：0 条插入（序列回填 id）、1 条归属一致复用、多条或冲突抛错。
     * 变换档：查侧双键（文件真值 ∪ 变换值一次 IN）原始桶优先——复用裁决与
     * 变换前一致；插侧改写 UID/患者字段（台账恒存真值，Oracle 落变换值）。
     * 患者号守卫：变换键命中（真值空间无行）+计划真值纯数字（窄通道形态）
     * 才比对变换后期望值——此时命中的行若是真不同检查（变换值撞库），
     * 患者号不等即响亮回滚；真值键命中不比对（变换前我们自写的行患者号
     * 无前缀），点分真值不比对（固定 UID 设备族患者字段漂移会误伤）。
     */
    private Study ensureStudy(RegistrationPlan plan) {
        Study expected = plan.getStudy();
        OracleWriteTransform transform = plan.getTransform();
        List<Study> existing;
        boolean foundByTransformedKey = false;
        if (transform == null) {
            existing = repository.findStudiesByInstanceUid(expected.getStudyInstanceUid());
        } else {
            String transformed = transform.applyStudyUid(expected.getStudyInstanceUid());
            Set<String> keys = new LinkedHashSet<String>();
            keys.add(expected.getStudyInstanceUid());
            if (transformed != null) {
                keys.add(transformed);
            }
            List<Study> rawBucket = new ArrayList<Study>();
            List<Study> transformedBucket = new ArrayList<Study>();
            for (Study row : repository.findStudiesByInstanceUids(new ArrayList<>(keys))) {
                if (Objects.equals(row.getStudyInstanceUid(), expected.getStudyInstanceUid())) {
                    rawBucket.add(row);
                } else if (Objects.equals(row.getStudyInstanceUid(), transformed)) {
                    transformedBucket.add(row);
                }
            }
            if (rawBucket.isEmpty()) {
                existing = transformedBucket;
                foundByTransformedKey = !transformedBucket.isEmpty();
            } else {
                existing = rawBucket;
            }
        }
        if (existing.isEmpty()) {
            if (transform != null) {
                expected.setStudyInstanceUid(transform.applyStudyUid(expected.getStudyInstanceUid()));
                expected.setPatientId(transform.applyPatientId(expected.getPatientId()));
                expected.setAccessionNumber(transform.applyAccessionNumber(expected.getAccessionNumber()));
                expected.setPatientAge(transform.applyPatientAge(expected.getPatientAge()));
            }
            int affected = repository.insertStudy(expected);
            if (affected != 1 || expected.getCommonStudyId() == null) {
                throw new ContractViolationException("GENERALSTUDY 插入异常: 影响行数="
                        + affected + " 序列回填=" + expected.getCommonStudyId());
            }
            log.info("GENERALSTUDY 新插入{}: studyId={} commonStudyId={}",
                    transform != null ? "（写侧变换）" : "",
                    shortUid(expected.getStudyInstanceUid()), expected.getCommonStudyId());
            return expected;
        }
        if (existing.size() > 1) {
            throw new ContractViolationException("GENERALSTUDY 同UID多行（不确定归属），回滚: "
                    + shortUid(expected.getStudyInstanceUid()) + " 行数=" + existing.size());
        }
        Study found = existing.get(0);
        if (!hospitalIdMatches(found.getHospitalId(), expected.getHospitalId())) {
            throw new ContractViolationException("GENERALSTUDY 已存在但归属冲突（HOSPITALID）: "
                    + shortUid(expected.getStudyInstanceUid())
                    + " 库内=" + found.getHospitalId() + " 计划=" + expected.getHospitalId());
        }
        if (foundByTransformedKey
                && narrowChannelApplicable(expected.getStudyInstanceUid())
                && expected.getPatientId() != null && found.getPatientId() != null
                && !found.getPatientId().equals(transform.applyPatientId(expected.getPatientId()))) {
            throw new ContractViolationException("GENERALSTUDY 变换键命中但患者号不等（疑真不同检查），回滚: "
                    + shortUid(expected.getStudyInstanceUid())
                    + " 库内患者号=" + shortUid(found.getPatientId())
                    + " 期望(变换后)=" + shortUid(transform.applyPatientId(expected.getPatientId())));
        }
        return found;
    }

    private static boolean hospitalIdMatches(Integer dbValue, Integer planValue) {
        if (Objects.equals(dbValue, planValue)) {
            return true;
        }
        return isEmptyHospitalId(dbValue) && isEmptyHospitalId(planValue);
    }

    private static boolean isEmptyHospitalId(Integer v) {
        return v == null || v.intValue() == 0;
    }

    /**
     * Series：逐行判 Map（L2 批查快照）0 条补插；已存在必须属于预期
     * COMMONSTUDYID；多条回滚。补插行即时登记回 Map——计划内同 UID 重复行
     * （防御面）核对走内存对照，等价原逐行 SELECT 同事务可见自己未提交
     * INSERT 的语义。
     * 返回「计划真值 UID → 归属行实体」（新插行与复用既存行统一登记，
     * 计划内同 UID 重复行首见者优先）：影像行的 COMMONSERIESID 与
     * SERIESINSTANCEUID 必须同源取自同一归属行——变换档复用真值旧行时
     * 影像 UID 原样保持真值（旧行从无字面形态），新插变换行则取已改写的
     * 落库字面值；此前影像 UID 一律按留底字面映射改写，复用旧行时同一
     * 影像 ID 取自旧行、UID 却指向从未注册的字面 Series（混合归属，
     * 外审 R1，2026-09-24）。
     */
    private Map<String, Series> ensureSeries(RegistrationPlan plan, Study study,
                                             Map<String, List<Series>> existingSeriesByUid) {
        OracleWriteTransform transform = plan.getTransform();
        Map<String, Series> ensured =
                new LinkedHashMap<String, Series>(plan.getSeries().size() * 2);
        for (Series expected : plan.getSeries()) {
            String planUid = expected.getSeriesInstanceUid();
            List<Series> existing = existingSeriesByUid.getOrDefault(
                    planUid, Collections.emptyList());
            if (existing.isEmpty()) {
                // 补插行必须继承库内检查身份两字段（外审 U1）：锚定复用旧 Study
                // 时只挂 COMMONSTUDYID 会留下 STUDYINSTANCEUID=计划真值的混身
                // 份行——下轮锚定环判"既有行跨多个检查"回滚，合法检查被打成
                // QUARANTINED。常规插入路径 study 与计划同 UID，零行为差
                expected.setCommonStudyId(study.getCommonStudyId());
                expected.setStudyInstanceUid(study.getStudyInstanceUid());
                if (transform != null) {
                    expected.setSeriesInstanceUid(transform.applySeriesUid(planUid));
                }
                int affected = repository.insertSeries(expected);
                if (affected != 1 || expected.getCommonSeriesId() == null) {
                    throw new ContractViolationException("GENERALSERIES 插入异常: 影响行数="
                            + affected + " 序列回填=" + expected.getCommonSeriesId());
                }
                existingSeriesByUid.computeIfAbsent(
                        planUid, k -> new ArrayList<>()).add(expected);
                ensured.putIfAbsent(planUid, expected);
                continue;
            }
            if (existing.size() > 1) {
                throw new ContractViolationException("GENERALSERIES 同UID多行（不确定归属），回滚: "
                        + shortUid(expected.getSeriesInstanceUid()) + " 行数=" + existing.size());
            }
            Series found = existing.get(0);
            if (!Objects.equals(found.getCommonStudyId(), study.getCommonStudyId())) {
                throw new ContractViolationException("GENERALSERIES 已存在但不属于预期检查: "
                        + shortUid(expected.getSeriesInstanceUid())
                        + " 库内commonStudyId=" + found.getCommonStudyId()
                        + " 预期=" + study.getCommonStudyId());
            }
            ensured.putIfAbsent(planUid, found);
        }
        return ensured;
    }

    /**
     * Image（L2 批量化，判据零变化）：SOP 批查结果由事务头部
     * loadExistingImagesBySop 统一装载传入（认领环共用）；已存在必须归属
     * 预期 Series 且 documentPath/documentName 契约一致、多条回滚；待插收集
     * （LinkedHashMap 按 SOP 去重——计划内同 SOP 重复行与首笔核对归属+路径，
     * 等价原逐行 SELECT 同事务可见自己未提交 INSERT 的核对语义：一致计确认
     * 不重插、不一致抛同款契约错）后序列预取+INSERT ALL 批量插入，预取行数
     * 与影响行数逐项核对。
     * 归属同源（外审 R1）：影像行按计划真值 UID 取归属行实体，插入行
     * COMMONSERIESID 与 SERIESINSTANCEUID 一并取自该实体——新插变换行=
     * 已改写的落库字面值（GENERALIMAGE 引用 GENERALSERIES 字面 UID，按真值
     * 插入会成孤儿行），复用真值旧行=旧行 UID 原样；未配变换两值与计划真值
     * 恒等，零行为差。
     * @return 事务内确认存在的影像数（含幂等命中与计划内重复行）。
     * claimedElsewhere 收集参数（v3.68）：影像已挂他检查系列按认领跳过的
     * SOP 逐行记录（验证面按认领口径核对这些行，不进本检查期望面）。
     */
    private int ensureImages(RegistrationPlan plan, Map<String, Series> seriesByPlanUid,
                             Map<String, List<Image>> existingImagesBySop,
                             List<String> claimedElsewhereSops) {
        int confirmed = 0;
        Map<String, Image> toInsert = new LinkedHashMap<String, Image>();
        for (Image expected : plan.getImages()) {
            Series owner = seriesByPlanUid.get(expected.getSeriesInstanceUid());
            if (owner == null) {
                throw new ContractViolationException("影像行所属 Series 不在计划内: "
                        + shortUid(expected.getSopInstanceUid()));
            }
            Integer expectedSeriesId = owner.getCommonSeriesId();
            // 计划内同 SOP 重复行：与首笔计划插入核对（原语义=撞自己未提交 INSERT）
            Image planned = toInsert.get(expected.getSopInstanceUid());
            if (planned != null) {
                if (!Objects.equals(planned.getCommonSeriesId(), expectedSeriesId)) {
                    throw new ContractViolationException("GENERALIMAGE 已存在但不属于预期 Series: "
                            + shortUid(expected.getSopInstanceUid())
                            + " 库内commonSeriesId=" + planned.getCommonSeriesId()
                            + " 预期=" + expectedSeriesId);
                }
                if (!Objects.equals(planned.getDocumentPath(), expected.getDocumentPath())
                        || !Objects.equals(planned.getDocumentName(), expected.getDocumentName())) {
                    throw new ContractViolationException("GENERALIMAGE 已存在但路径契约不一致: "
                            + shortUid(expected.getSopInstanceUid())
                            + " 库内=" + planned.getDocumentPath() + "/" + planned.getDocumentName()
                            + " 计划=" + expected.getDocumentPath() + "/" + expected.getDocumentName());
                }
                confirmed++; // 计划内重复行与首笔一致：计确认不重插
                continue;
            }
            List<Image> existing = existingImagesBySop.getOrDefault(
                    expected.getSopInstanceUid(), Collections.emptyList());
            if (!existing.isEmpty()) {
                if (existing.size() > 1) {
                    throw new ContractViolationException("GENERALIMAGE 同SOP多行（不确定归属），回滚: "
                            + shortUid(expected.getSopInstanceUid()) + " 行数=" + existing.size());
                }
                Image found = existing.get(0);
                if (!Objects.equals(found.getCommonSeriesId(), expectedSeriesId)) {
                    // claimed-elsewhere（v3.67 uk 批，A1 口径）：影像行挂
                    // 他系列。解析 found 所属系列实体的 Study——与本计划
                    // 形态等价（∨窄通道）＝同检查异系列分歧，维持响亮；
                    // 皆否＝影像已在他检查名下注册（image360 uk 认领的
                    // Oracle 侧同构面），WARN 留痕计确认跳过，不误插不回滚
                    if (claimedElsewhereSeries(found, plan)) {
                        log.warn("claimed-elsewhere（影像已在他检查名下注册，跳过）: sop={} 库内seriesId={} 预期={}",
                                shortUid(expected.getSopInstanceUid()),
                                found.getCommonSeriesId(), expectedSeriesId);
                        claimedElsewhereSops.add(expected.getSopInstanceUid());
                        confirmed++;
                        continue;
                    }
                    throw new ContractViolationException("GENERALIMAGE 已存在但不属于预期 Series: "
                            + shortUid(expected.getSopInstanceUid())
                            + " 库内commonSeriesId=" + found.getCommonSeriesId()
                            + " 预期=" + expectedSeriesId);
                }
                if (!Objects.equals(found.getDocumentPath(), expected.getDocumentPath())
                        || !Objects.equals(found.getDocumentName(), expected.getDocumentName())) {
                    throw new ContractViolationException("GENERALIMAGE 已存在但路径契约不一致: "
                            + shortUid(expected.getSopInstanceUid())
                            + " 库内=" + found.getDocumentPath() + "/" + found.getDocumentName()
                            + " 计划=" + expected.getDocumentPath() + "/" + expected.getDocumentName());
                }
                confirmed++; // 幂等命中（7.5 崩溃恢复：不重复 INSERT）
                continue;
            }
            expected.setCommonSeriesId(expectedSeriesId);
            expected.setSeriesInstanceUid(owner.getSeriesInstanceUid());
            toInsert.put(expected.getSopInstanceUid(), expected);
        }
        if (toInsert.isEmpty()) {
            return confirmed;
        }
        // 序列预取（替代逐行 selectKey）+ 批量插入（INSERT ALL 单语句）
        List<Integer> ids = repository.nextImageIds(toInsert.size());
        if (ids == null || ids.size() != toInsert.size()) {
            throw new ContractViolationException("GENERALIMAGE 序列预取异常: 期望="
                    + toInsert.size() + " 实得=" + (ids == null ? 0 : ids.size()));
        }
        int index = 0;
        List<Image> insertList = new ArrayList<Image>(toInsert.values());
        for (Image image : insertList) {
            image.setCommonImageId(ids.get(index++));
        }
        int affected = repository.insertImages(insertList);
        if (affected != toInsert.size()) {
            throw new ContractViolationException("GENERALIMAGE 批量插入异常: 影响行数="
                    + affected + " 期望=" + toInsert.size());
        }
        return confirmed + toInsert.size();
    }

    /**
     * found 影像行所属系列挂他检查判定（v3.67 uk 批 6b）：按 found 行的
     * seriesInstanceUid 反查系列实体、commonSeriesId 消歧（0/多行不认＝
     * 保守维持响亮），其 Study 与计划 Study 形态不等价且窄通道不适用＝
     * 真他检查（影像已在他检查名下注册）；同检查（形态等价∨窄通道）＝
     * 异系列分歧不属本面，照旧响亮。
     */
    private boolean claimedElsewhereSeries(Image found, RegistrationPlan plan) {
        Series ownerRow = null;
        for (Series candidate : repository.findSeriesByInstanceUids(
                Collections.singletonList(found.getSeriesInstanceUid()))) {
            if (Objects.equals(candidate.getCommonSeriesId(), found.getCommonSeriesId())) {
                if (ownerRow != null) {
                    return false; // 同 UID 多实体消歧失败，保守不认
                }
                ownerRow = candidate;
            }
        }
        if (ownerRow == null) {
            return false;
        }
        return !formEquivalentStudyUid(ownerRow.getStudyInstanceUid(),
                plan.getStudy().getStudyInstanceUid())
                && !narrowChannelApplicable(plan.getStudy().getStudyInstanceUid());
    }

    /**
     * 事务内完整性验证（7.4 末条）：最终计数不完整即回滚。
     * 计划级断言（归属表覆盖全部计划真值键——按去重键集口径，与 ensureSeries
     * 首见者登记语义一致）+ 逐归属行仍在预期 Study 名下
     * （COMMONSTUDYID 与 STUDYINSTANCEUID 双字段一致——防并发窗口内被改挂，
     * 也拦混身份行落库，外审 U1）。
     */
    private void verifyInTransaction(RegistrationPlan plan, Study study,
                                     Map<String, Series> seriesByPlanUid) {
        Set<String> planUids = new LinkedHashSet<String>();
        for (Series expected : plan.getSeries()) {
            planUids.add(expected.getSeriesInstanceUid());
        }
        if (seriesByPlanUid.size() != planUids.size()) {
            throw new ContractViolationException("Series 计数不完整: "
                    + seriesByPlanUid.size() + "/" + planUids.size());
        }
        for (Series series : seriesByPlanUid.values()) {
            if (!Objects.equals(series.getCommonStudyId(), study.getCommonStudyId())
                    || !Objects.equals(series.getStudyInstanceUid(),
                            study.getStudyInstanceUid())) {
                throw new ContractViolationException("Series 挂接检查不一致: "
                        + shortUid(series.getSeriesInstanceUid()));
            }
        }
    }

    /** 日志脱敏：UID 只留末 8 字符（#20 口径） */
    private static String shortUid(String uid) {
        if (uid == null) {
            return "(null)";
        }
        return uid.length() <= 8 ? "***" : "..." + uid.substring(uid.length() - 8);
    }
}
