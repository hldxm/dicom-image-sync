package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Series 候选索引（代码设计 6.3，v6）：归属判定完全基于本目录已解析内容。
 * 处理顺序上先解析全部 DICOM（每个解析成功的文件按文件内实际 Series UID
 * 登记进本索引），再归属无 UID 附件——候选只有一个 Series 时归属该 Series，
 * 多于一个按确定性归属（最小 Series UID，2026-09-20 xxx5 切换提速批：现网
 * 影像设备复用 Series UID/多序列检查是常态，"多候选即冲突"会把大多数检查
 * 推进整批回退死循环；旧链对附件行本就取目录归属行任一条，行形状一致）。
 * 同 UID 再次登记时 Series 级字段冲突按首见保留（WARN 观测，2026-09-20
 * 同批）：字段漂移是设备侧常态，首写为准与 sync_series uk 幂等/只补不改
 * 同构；端点码不一致与 UID 缺失仍属构建失败。
 * 非 Spring 组件：一次 processAll 尝试的私有构建物。
 */
public final class SeriesCandidateIndex {

    private static final Logger log = LoggerFactory.getLogger(SeriesCandidateIndex.class);

    private final Map<String, ParsedSeriesMetadata> byUid = new TreeMap<>();

    /**
     * 解析成功的 DICOM 登记归属行。同 UID 幂等（Series 级字段一致时折叠）；
     * 字段冲突按首见保留并 WARN（登记行不覆盖，观测面保留）；端点码不一致
     * 或 UID 缺失仍抛 DataConflictException，调用方按归属冲突保持观察。
     */
    public void register(ParsedSeriesMetadata series) {
        if (series == null || isBlank(series.getSeriesInstanceUid())) {
            throw new DataConflictException("归属登记缺少 Series UID");
        }
        ParsedSeriesMetadata existing = byUid.get(series.getSeriesInstanceUid());
        if (existing == null) {
            byUid.put(series.getSeriesInstanceUid(), series);
            return;
        }
        if (!eq(existing.getFtpCode(), series.getFtpCode())) {
            throw new DataConflictException("同一 Series UID 的端点码不一致，拒绝任取: "
                    + series.getSeriesInstanceUid());
        }
        String conflicting = firstConflictingField(existing, series);
        if (conflicting != null) {
            // 2026-09-20 xxx5 切换提速批：字段冲突不再使文件失败——设备复用
            // Series UID 时 ProtocolName 等漂移是常态，文件本身合法；首见保留
            // 与 sync_series 只补不改同构，漂移事实保留在 WARN 观测面
            log.warn("Series 登记字段冲突（首见保留告警）: 字段={} uid={}",
                    conflicting, series.getSeriesInstanceUid());
        }
    }

    /** 双方非空且不同才算冲突（缺失不构成矛盾）；返回冲突字段名或 null */
    private static String firstConflictingField(ParsedSeriesMetadata a, ParsedSeriesMetadata b) {
        if (conflicts(a.getModality(), b.getModality())) {
            return "Modality";
        }
        if (conflicts(a.getSeriesNumber(), b.getSeriesNumber())) {
            return "SeriesNumber";
        }
        if (conflicts(a.getSeriesTime(), b.getSeriesTime())) {
            return "SeriesTime";
        }
        if (conflicts(a.getSeriesDescription(), b.getSeriesDescription())) {
            return "SeriesDescription";
        }
        if (conflicts(a.getPatientPosition(), b.getPatientPosition())) {
            return "PatientPosition";
        }
        if (conflicts(a.getProtocolName(), b.getProtocolName())) {
            return "ProtocolName";
        }
        if (conflicts(a.getPerformingPhysiciansName(), b.getPerformingPhysiciansName())) {
            return "PerformingPhysiciansName";
        }
        if (conflicts(a.getOperatorsName(), b.getOperatorsName())) {
            return "OperatorsName";
        }
        if (conflicts(a.getBodyPartExamined(), b.getBodyPartExamined())) {
            return "BodyPartExamined";
        }
        if (conflicts(a.getLaterality(), b.getLaterality())) {
            return "Laterality";
        }
        if (conflicts(a.getSlicesSpacing(), b.getSlicesSpacing())) {
            return "SlicesSpacing";
        }
        if (conflicts(a.getInstitutionName(), b.getInstitutionName())) {
            return "InstitutionName";
        }
        if (a.getSeriesDate() != null && b.getSeriesDate() != null
                && a.getSeriesDate().getTime() != b.getSeriesDate().getTime()) {
            return "SeriesDate";
        }
        return null;
    }

    private static boolean conflicts(String existing, String incoming) {
        return existing != null && incoming != null && !existing.equals(incoming);
    }

    public Optional<ParsedSeriesMetadata> byUid(String seriesInstanceUid) {
        return Optional.ofNullable(byUid.get(seriesInstanceUid));
    }

    /**
     * 确定性归属（2026-09-20 xxx5 切换提速批）：唯一候选=该候选；多候选=最小
     * Series UID（TreeMap 首键，与文件迭代顺序无关，同批跨重试稳定）；零候选
     * =empty。附件行与失败边界行使用——旧链 DicomParseTaskV3Async 对目录内
     * 全部文件一律写目录归属行的 series/ftp 两列（多序列时任取其一），行形状
     * 对齐优先于"归属未定"的保守失败：多序列+附件是现网常态形态。
     */
    public Optional<ParsedSeriesMetadata> deterministicCandidate() {
        if (byUid.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(byUid.values().iterator().next());
    }

    public SortedSet<String> allUids() {
        return new TreeSet<String>(byUid.keySet());
    }

    public int size() {
        return byUid.size();
    }

    public Map<String, ParsedSeriesMetadata> asMap() {
        return Collections.unmodifiableMap(byUid);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
