package com.ykys.dicomparser.domain.model;

import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;
import lombok.Value;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

/**
 * 一次检查的 Oracle 注册计划（代码设计 7.2 / 7.4，v6）：预校验通过后、
 * 任何 INSERT 前构造完毕的完整行集。行集血缘全部自有——Study 患者字段
 * 取台账 sync_job 检查级列（解析段提取，4.7），Series 字段取 sync_series，
 * 影像行取 image360。
 *
 * <p>行集口径（v6 与旧包的两处已知差异，进影子对账清单）：
 * study——GENERALSTUDY_SEQ 插入形态，旧契约复刻（患者名缺失时间戳占位、
 *         StudyTime 空写 00:00:00、comments=""）；
 * series——只写实际解析到合格影像的 Series（旧包写 DWD 全部行含无影像行，
 *         已确认缺陷不复制）；追加链复用同一 ensure，只增不改；
 * images——全部合格影像行。
 *
 * <p>transform（2026-09-24 写侧转化批）：计划行集恒存文件真值，工厂只
 * 把医院档的 Oracle 写侧变换盖到计划上，由注册事务在写边界应用——计划
 * 构建口径不变（窄通道判据不受影响）。null = 该院不变换（缺省形态）。
 *
 * <p>twinLiteralBySeriesUid（2026-09-30 变换孪生证据批）：键=计划 Series
 * 真值 T、值=证据核验通过并入真值桶的字面孪生 L=transform(T)。事务侧据
 * 此对孪生系列做「真值/字面两侧 Oracle 均有既有实体＝显式冲突转人工」
 * 判定（不预设选边），验证面据此做孪生键解析——注册与验证同一归属裁定。
 * 空 Map=无孪生合并（缺省形态，全链零行为差）。
 *
 * <p>mergedSourceUidsByLiteralUid（2026-10-09 collision-4 并桶批）：键=同
 * 检查字面并桶的桶键 L、值=并入该桶的全体计划源键（≥2，含字面键自身
 * 成键形态）。并桶把计划键收敛为字面后，源真值空间的 Oracle 既有实体
 * 经计划键不可达——事务侧据此把源键并入既有实体查询集（真值旧行承接
 * 复用，不造第二个系列行）；字面/源真值两侧均有既有实体＝显式冲突
 * 转人工（与孪生双实体同一裁定）。空 Map=无并桶（缺省形态）。
 */
@Value
public class RegistrationPlan {

    Study study;

    /** 有合格影像的 Series 行（按 sync_series 的 UID 序） */
    List<Series> series;

    /** 可注册影像行（已按所属 Series 分组排序） */
    List<Image> images;

    /** 应有 Series 数（= series.size()，保留显式字段用于结果对账） */
    int expectedSeriesCount;

    /** 应有影像数（= images.size()） */
    int expectedImageCount;

    /** 按逐 SOP 的 Oracle 三表证据复用已有登记；缺失影像仍须实际插入。 */
    boolean reuseExistingRegistration;

    /** 台账检查键（日志与对账定位） */
    StudyJobKey jobKey;

    /** Oracle 写侧变换（医院档盖章）；null = 不变换 */
    OracleWriteTransform transform;

    /** 变换孪生字面键（真值 T → 字面 L=transform(T)，证据核验并入）；空=无孪生合并 */
    Map<String, String> twinLiteralBySeriesUid;

    /** 同检查字面并桶源键（字面 L → 并入该桶的计划源键集）；空=无并桶 */
    Map<String, List<String>> mergedSourceUidsByLiteralUid;

    /** Image rows were resolved through published, content-verified multi-source identities. */
    Set<String> verifiedSeriesUids;

    /** 变换批构造（工厂）；transform=null 走既有形态（全链逐字节一致） */
    public RegistrationPlan(Study study, List<Series> series, List<Image> images,
                            int expectedSeriesCount, int expectedImageCount,
                            StudyJobKey jobKey) {
        this(study, series, images, expectedSeriesCount, expectedImageCount, jobKey, null);
    }

    public RegistrationPlan(Study study, List<Series> series, List<Image> images,
                            int expectedSeriesCount, int expectedImageCount,
                            StudyJobKey jobKey, OracleWriteTransform transform) {
        this(study, series, images, expectedSeriesCount, expectedImageCount,
                jobKey, transform, Collections.<String, String>emptyMap());
    }

    /** 变换孪生证据批构造（工厂）：twinLiteralBySeriesUid 见类注 */
    public RegistrationPlan(Study study, List<Series> series, List<Image> images,
                            int expectedSeriesCount, int expectedImageCount,
                            StudyJobKey jobKey, OracleWriteTransform transform,
                            Map<String, String> twinLiteralBySeriesUid) {
        this(study, series, images, expectedSeriesCount, expectedImageCount, jobKey,
                transform, twinLiteralBySeriesUid, Collections.emptySet());
    }

    public RegistrationPlan(Study study, List<Series> series, List<Image> images,
                            int expectedSeriesCount, int expectedImageCount,
                            StudyJobKey jobKey, OracleWriteTransform transform,
                            Map<String, String> twinLiteralBySeriesUid, Set<String> verifiedSeriesUids) {
        this(study, series, images, expectedSeriesCount, expectedImageCount, jobKey,
                transform, twinLiteralBySeriesUid,
                Collections.<String, List<String>>emptyMap(), verifiedSeriesUids);
    }

    /** 同检查字面并桶批构造（工厂）：mergedSourceUidsByLiteralUid 见类注 */
    public RegistrationPlan(Study study, List<Series> series, List<Image> images,
                            int expectedSeriesCount, int expectedImageCount,
                            StudyJobKey jobKey, OracleWriteTransform transform,
                            Map<String, String> twinLiteralBySeriesUid,
                            Map<String, List<String>> mergedSourceUidsByLiteralUid,
                            Set<String> verifiedSeriesUids) {
        this(study, series, images, expectedSeriesCount, expectedImageCount, jobKey, transform,
                twinLiteralBySeriesUid, mergedSourceUidsByLiteralUid, verifiedSeriesUids, false);
    }

    public RegistrationPlan(Study study, List<Series> series, List<Image> images,
                            int expectedSeriesCount, int expectedImageCount,
                            StudyJobKey jobKey, OracleWriteTransform transform,
                            Map<String, String> twinLiteralBySeriesUid,
                            Map<String, List<String>> mergedSourceUidsByLiteralUid,
                            Set<String> verifiedSeriesUids, boolean reuseExistingRegistration) {
        this.study = study;
        this.series = series;
        this.images = images;
        this.expectedSeriesCount = expectedSeriesCount;
        this.expectedImageCount = expectedImageCount;
        this.reuseExistingRegistration = reuseExistingRegistration;
        this.jobKey = jobKey;
        this.transform = transform;
        this.twinLiteralBySeriesUid = twinLiteralBySeriesUid;
        this.mergedSourceUidsByLiteralUid = mergedSourceUidsByLiteralUid;
        this.verifiedSeriesUids = Collections.unmodifiableSet(new HashSet<>(verifiedSeriesUids));
    }
}
