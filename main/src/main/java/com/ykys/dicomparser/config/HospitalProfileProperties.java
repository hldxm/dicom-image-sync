package com.ykys.dicomparser.config;

import com.ykys.dicomparser.contract.FrozenHospitalCatalog;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 医院策略 Profile 配置（代码设计 3.2 / 11.2）。
 * 绑定 sync.hospitals.<code>.*；未配置的字段回落到“现网兼容基线”
 * （代码内置默认，随 PR-4 冻结）：医院3/医院5/医院11三院
 * 重写 DICOM 成品（现网“转换服务器上的文件”名单），医院11 系三院数据库锚段
 * 为 "xxx11"。医院身份（10 院 + xxx5 四通道拆码，code↔domain）来自契约
 * 目录，配置出现未知医院即启动失败，不静默忽略。
 */
@Component
@ConfigurationProperties(prefix = "sync")
public class HospitalProfileProperties {

    /** 现网“转换服务器上的文件”名单（DicomParseTaskV3Async 1111-1115 行） */
    private static final Map<String, Boolean> LEGACY_REWRITE_DICOM;
    /** 现网 document_path 锚段特殊值（医院11 系三院共享 .../xxx11/ 根） */
    private static final Map<String, String> LEGACY_DATABASE_ANCHOR;

    static {
        Map<String, Boolean> rewrite = new LinkedHashMap<String, Boolean>();
        rewrite.put("xxx3", Boolean.TRUE);
        rewrite.put("xxx5", Boolean.TRUE);
        // 通道拆码继承医院本体重写行为：同院共享根/同院存量路径口径，
        // 拆码默认原样复制会造成同院两种成品规范化行为（含字符集补写丢失）
        rewrite.put("xxx5_ct", Boolean.TRUE);
        rewrite.put("xxx5_dr", Boolean.TRUE);
        rewrite.put("xxx5_mri", Boolean.TRUE);
        rewrite.put("xxx5_pet", Boolean.TRUE);
        rewrite.put("xxx6", Boolean.TRUE);
        rewrite.put("xxx7", Boolean.TRUE);
        rewrite.put("xxx8", Boolean.TRUE);
        LEGACY_REWRITE_DICOM = rewrite;

        Map<String, String> anchor = new LinkedHashMap<String, String>();
        anchor.put("xxx6", "xxx11");
        anchor.put("xxx7", "xxx11");
        anchor.put("xxx8", "xxx11");
        // 通道拆码与本体共享根，锚段归并 xxx5（否则回落通道码，共享根不含
        // 该字符串会被路径安全校验拒绝）
        anchor.put("xxx5_ct", "xxx5");
        anchor.put("xxx5_dr", "xxx5");
        anchor.put("xxx5_mri", "xxx5");
        anchor.put("xxx5_pet", "xxx5");
        LEGACY_DATABASE_ANCHOR = anchor;
    }

    /** 按医院 code 的覆盖配置（sync.hospitals.<code>.*） */
    private Map<String, Overrides> hospitals = new HashMap<String, Overrides>();

    /** image360.storage_id 全局默认（现网 sourceFileStorageId=141） */
    private Integer sourceFileStorageId = 141;

    public Map<String, Overrides> getHospitals() {
        return hospitals;
    }

    public void setHospitals(Map<String, Overrides> hospitals) {
        this.hospitals = hospitals;
    }

    public Integer getSourceFileStorageId() {
        return sourceFileStorageId;
    }

    public void setSourceFileStorageId(Integer sourceFileStorageId) {
        this.sourceFileStorageId = sourceFileStorageId;
    }

    /** 构建全部 10 家医院的 Profile（契约 code 集为准，配置只能覆盖已冻结医院） */
    public Map<String, HospitalProfile> buildProfiles() {
        Map<String, HospitalProfile> profiles = new LinkedHashMap<String, HospitalProfile>();
        for (Map.Entry<String, String> entry : FrozenHospitalCatalog.codeToDomain().entrySet()) {
            String code = entry.getKey();
            Overrides overrides = hospitals.get(code);
            profiles.put(code, build(code, entry.getValue(), overrides));
        }
        for (String code : hospitals.keySet()) {
            if (!FrozenHospitalCatalog.codeToDomain().containsKey(code)) {
                throw new IllegalStateException("sync.hospitals 配置了契约外的医院: " + code);
            }
        }
        // 写侧变换域一致性（2026-09-24）：同域多码（xxx5 各通道码）写同一 Oracle
        // 归属空间，变换档必须全同或全不配——异档并存=同域两套 UID/前缀
        // 空间互相查不到，注册幂等链断裂，启动即拦
        Map<String, HospitalProfile.TransformSettings> domainTransform =
                new HashMap<String, HospitalProfile.TransformSettings>();
        Map<String, String> domainExampleCode = new HashMap<String, String>();
        for (Map.Entry<String, HospitalProfile> entry : profiles.entrySet()) {
            HospitalProfile profile = entry.getValue();
            // 未配档的域首码会登记 null 值：判"域是否见过"必须 containsKey，
            // 不能拿 get()==null 充当——否则"仅末通道配档"能穿透域门禁
            // （外审 R3，2026-09-24），值比对走 Objects.equals 兼容 null
            if (!domainTransform.containsKey(profile.getDomainId())) {
                domainTransform.put(profile.getDomainId(), profile.getTransform());
                domainExampleCode.put(profile.getDomainId(), entry.getKey());
                continue;
            }
            HospitalProfile.TransformSettings existing =
                    domainTransform.get(profile.getDomainId());
            if (!Objects.equals(existing, profile.getTransform())) {
                throw new IllegalStateException("同域医院 transform 配置不一致（domain="
                        + profile.getDomainId() + "，须同域各码同配或全不配）: "
                        + domainExampleCode.get(profile.getDomainId()) + " 与 " + entry.getKey());
            }
        }
        return profiles;
    }

    private HospitalProfile build(String code, String domainId, Overrides overrides) {
        String anchor = overrides != null && overrides.getDatabasePathAnchor() != null
                ? overrides.getDatabasePathAnchor()
                : LEGACY_DATABASE_ANCHOR.get(code);
        HospitalProfile.HospitalProfileBuilder builder = HospitalProfile.builder()
                .hospitalCode(code)
                .domainId(domainId)
                .emptySourceWaitWindow(overrides != null && overrides.getEmptySourceWaitWindow() != null
                        ? overrides.getEmptySourceWaitWindow() : Duration.ofHours(24))
                .sourceUnstableAlertWindow(overrides != null && overrides.getSourceUnstableAlertWindow() != null
                        ? overrides.getSourceUnstableAlertWindow() : Duration.ofHours(24))
                .ftpOutageWindow(overrides != null && overrides.getFtpOutageWindow() != null
                        ? overrides.getFtpOutageWindow() : Duration.ofHours(24))
                .sourceQuiescenceWindow(overrides != null
                        && overrides.getSourceQuiescenceWindow() != null
                        // 缺省回落 1 分钟（默认值冻结；显式传 null 会覆盖 @Builder.Default）。
                        // 此覆盖面供测试环境缩短窗口，生产不配置即维持 1613561 定稿行为
                        ? overrides.getSourceQuiescenceWindow() : Duration.ofMinutes(1))
                .quietWindow(overrides != null && overrides.getQuietWindow() != null
                        // 显式 0s/负 = 关闭窗口（QuietWindowPolicy 判 EXPIRED）；
                        // 未配置回落 1 分钟（2026-08-31 收敛）
                        ? overrides.getQuietWindow() : Duration.ofMinutes(1))
                .oracleHospitalId(resolveOracleHospitalId(code, overrides))
                .oracleHospitalIdConfigured(overrides != null && overrides.getOracleHospitalId() != null)
                .reuseExistingOracleRegistration(overrides != null && overrides.isReuseExistingOracleRegistration())
                .allowSharedStudyDirectories(overrides != null && overrides.isAllowSharedStudyDirectories())
                .allowDirectoryStudyUidDrift(overrides != null && overrides.isAllowDirectoryStudyUidDrift())
                .batchLimit(overrides != null && overrides.getBatchLimit() != null
                        ? overrides.getBatchLimit() : 50)
                .maxConcurrentExams(overrides != null && overrides.getMaxConcurrentExams() != null
                        ? overrides.getMaxConcurrentExams() : 2)
                .fileDownloadParallelism(overrides != null
                        && overrides.getFileDownloadParallelism() != null
                        ? overrides.getFileDownloadParallelism() : 1)
                .trustedModifiedTime(overrides != null
                        && Boolean.TRUE.equals(overrides.getTrustedModifiedTime()))
                .trustedRemoteDigest(overrides != null
                        && Boolean.TRUE.equals(overrides.getTrustedRemoteDigest()))
                .finalRoot(overrides != null ? overrides.getFinalRoot() : null)
                .defaultDicomCharset(overrides != null ? overrides.getDefaultDicomCharset() : null)
                .databasePathAnchor(anchor)
                .attachmentExtensions(overrides != null && overrides.getAttachmentExtensions() != null
                        ? overrides.getAttachmentExtensions() : hospitalDefaultAttachments())
                .ignoredExtensions(overrides != null && overrides.getIgnoredExtensions() != null
                        ? overrides.getIgnoredExtensions() : java.util.Collections.<String>emptyList())
                .verificationLevel(parseVerificationLevel(code, overrides))
                .discovery(parseDiscovery(code, overrides))
                .additionalSources(parseAdditionalSources(code, overrides))
                .starvation(parseStarvation(code, overrides))
                .throttle(parseThrottle(code, overrides))
                .transform(parseTransform(code, overrides));
        Boolean rewrite = overrides != null && overrides.getRewriteDicomOutput() != null
                ? overrides.getRewriteDicomOutput()
                : LEGACY_REWRITE_DICOM.containsKey(code);
        builder.rewriteDicomOutput(rewrite);
        builder.storageId(overrides != null && overrides.getStorageId() != null
                ? overrides.getStorageId() : sourceFileStorageId);
        HospitalProfile profile = builder.build();
        if (profile.getStarvation() != null
                && profile.getStarvation().getDiscoveredFloor() > 0
                && profile.getDiscovery() == null) {
            // 无人发现则 first_seen_at 恒不增长，发现地板巡检必然永久告警——启动即拦
            throw new IllegalStateException("sync.hospitals." + code
                    + ".starvation.discovered-floor 配置了发现地板但该院未开发现层（discovery 未配置）");
        }
        if (profile.getThrottle() != null && profile.getDiscovery() == null) {
            // 限速桶按端点 host:port 落键，端点来自 discovery.ftp-code——无发现层则无从落桶
            throw new IllegalStateException("sync.hospitals." + code
                    + ".download.throttle 配置了限速但该院未开发现层（discovery 未配置，限速桶无从解析端点）");
        }
        return profile;
    }

    private List<HospitalProfile.DiscoverySettings> parseAdditionalSources(String code, Overrides overrides) {
        if (overrides == null || overrides.getAdditionalSources() == null
                || overrides.getAdditionalSources().isEmpty()) return java.util.Collections.emptyList();
        if (overrides.getDiscovery() == null) throw new IllegalStateException("additional-sources requires discovery: " + code);
        java.util.Set<String> ids = new java.util.HashSet<>();
        java.util.Set<String> ftps = new java.util.HashSet<>();
        ftps.add(overrides.getDiscovery().getFtpCode().trim());
        List<HospitalProfile.DiscoverySettings> result = new java.util.ArrayList<>();
        for (Overrides.Discovery source : overrides.getAdditionalSources()) {
            String id = source == null ? null : source.getSourceId();
            if (id == null || !id.matches("[a-z0-9][a-z0-9_-]{0,31}") || !ids.add(id))
                throw new IllegalStateException("additional-sources requires unique stable source-id (1..32 lowercase ASCII): " + code);
            HospitalProfile.DiscoverySettings settings = parseDiscoverySettings(code, source).toBuilder().sourceId(id).build();
            if (!ftps.add(settings.getFtpCode())) throw new IllegalStateException("Duplicate FTP code in hospital sources: " + code);
            result.add(settings);
        }
        return java.util.Collections.unmodifiableList(result);
    }

    private List<String> hospitalDefaultAttachments() {
        return java.util.Collections.singletonList("jpg");
    }

    /**
     * 解析发现层配置（v6 4.4）：未配置 discovery 块返回 null（该院不开扫描）；
     * 配置了但 ftp-code 空、scan-mode 非法、深度/并发非正数 → 启动失败，不静默降级。
     */
    private HospitalProfile.DiscoverySettings parseDiscovery(String code, Overrides overrides) {
        if (overrides == null || overrides.getDiscovery() == null) {
            return null;
        }
        if (overrides.getDiscovery().getSourceId() != null && !overrides.getDiscovery().getSourceId().isEmpty())
            throw new IllegalStateException("Primary discovery source-id must remain empty: " + code);
        return parseDiscoverySettings(code, overrides.getDiscovery());
    }

    private HospitalProfile.DiscoverySettings parseDiscoverySettings(String code, Overrides.Discovery discovery) {
        if (discovery.getFtpCode() == null || discovery.getFtpCode().trim().isEmpty()) {
            throw new IllegalStateException("sync.hospitals." + code
                    + ".discovery.ftp-code 未配置（开发现层必须冻结医院→端点映射）");
        }
        HospitalProfile.DiscoverySettings.DiscoverySettingsBuilder builder =
                HospitalProfile.DiscoverySettings.builder()
                        .ftpCode(discovery.getFtpCode().trim())
                        .discoveryRoot(discovery.getDiscoveryRoot() == null
                                || discovery.getDiscoveryRoot().trim().isEmpty()
                                ? null : discovery.getDiscoveryRoot().trim());
        if (discovery.getScanMode() != null && !discovery.getScanMode().trim().isEmpty()) {
            builder.scanMode(com.ykys.dicomparser.domain.model.ScanMode
                    .parse(discovery.getScanMode().trim()));
        }
        if (discovery.getStudyDirDepth() != null) {
            if (discovery.getStudyDirDepth() <= 0) {
                throw new IllegalStateException("sync.hospitals." + code
                        + ".discovery.study-dir-depth 必须为正数: " + discovery.getStudyDirDepth());
            }
            builder.studyDirDepth(discovery.getStudyDirDepth());
        }
        if (discovery.getChunkDepth() != null) {
            if (discovery.getChunkDepth() <= 0) {
                throw new IllegalStateException("sync.hospitals." + code
                        + ".discovery.chunk-depth 必须为正数: " + discovery.getChunkDepth());
            }
            builder.chunkDepth(discovery.getChunkDepth());
        }
        if (discovery.getFreshWindowDays() != null) {
            if (discovery.getFreshWindowDays() < 0) {
                throw new IllegalStateException("sync.hospitals." + code
                        + ".discovery.fresh-window-days 不能为负: " + discovery.getFreshWindowDays());
            }
            builder.freshWindowDays(discovery.getFreshWindowDays());
        }
        if (discovery.getScanConcurrency() != null) {
            if (discovery.getScanConcurrency() <= 0) {
                throw new IllegalStateException("sync.hospitals." + code
                        + ".discovery.scan-concurrency 必须为正数: " + discovery.getScanConcurrency());
            }
            builder.scanConcurrency(discovery.getScanConcurrency());
        }
        if (discovery.getTrustedMtime() != null) {
            builder.trustedMtime(discovery.getTrustedMtime());
        }
        if (discovery.getTopDirInclude() != null && !discovery.getTopDirInclude().isEmpty()) {
            builder.topDirInclude(normalizeTopDirInclude(code, discovery.getTopDirInclude()));
        }
        HospitalProfile.DiscoverySettings settings = builder.build();
        if (settings.getChunkDepth() > settings.getStudyDirDepth()) {
            // 硬不变量：检查目录不得跨块（跨块的检查在块间 diff/水位口径下必漏）
            throw new IllegalStateException("sync.hospitals." + code
                    + ".discovery.chunk-depth (" + settings.getChunkDepth()
                    + ") 不得大于 study-dir-depth (" + settings.getStudyDirDepth() + ")");
        }
        return settings;
    }

    /**
     * 一级目录白名单归一化：逐项 trim、TreeSet 去重字典序、不可变返回。
     * 空项/含 "/" 项 → 启动失败——白名单是发现根下一级目录名而非路径，
     * 配错静默半生效（部分目录名永不匹配）比启动拒绝更难察觉。
     */
    private static List<String> normalizeTopDirInclude(String code, List<String> raw) {
        java.util.TreeSet<String> normalized = new java.util.TreeSet<String>();
        for (String entry : raw) {
            String trimmed = entry == null ? "" : entry.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalStateException("sync.hospitals." + code
                        + ".discovery.top-dir-include 含空目录名（移除该键 = 全部下钻）");
            }
            if (trimmed.contains("/")) {
                throw new IllegalStateException("sync.hospitals." + code
                        + ".discovery.top-dir-include 只允许发现根下一级目录名（不含 /）: "
                        + trimmed);
            }
            normalized.add(trimmed);
        }
        return java.util.Collections.unmodifiableList(
                new java.util.ArrayList<String>(normalized));
    }

    /**
     * 解析吞吐地板（2026-09 断供看门狗）：未配置 starvation 块返回 null
     * （该院不巡检，等待期新院缺省形态）；配置了但地板为负 → 启动失败
     * （0 = 显式关闭该项巡检，属合法值）。
     */
    private HospitalProfile.StarvationSettings parseStarvation(String code, Overrides overrides) {
        if (overrides == null || overrides.getStarvation() == null) {
            return null;
        }
        Overrides.Starvation starvation = overrides.getStarvation();
        if (starvation.getDiscoveredFloor() != null && starvation.getDiscoveredFloor() < 0) {
            throw new IllegalStateException("sync.hospitals." + code
                    + ".starvation.discovered-floor 不能为负（0 = 关闭该项巡检）: "
                    + starvation.getDiscoveredFloor());
        }
        if (starvation.getRegisteredFloor() != null && starvation.getRegisteredFloor() < 0) {
            throw new IllegalStateException("sync.hospitals." + code
                    + ".starvation.registered-floor 不能为负（0 = 关闭该项巡检）: "
                    + starvation.getRegisteredFloor());
        }
        return HospitalProfile.StarvationSettings.builder()
                .discoveredFloor(starvation.getDiscoveredFloor() == null
                        ? 0 : starvation.getDiscoveredFloor())
                .registeredFloor(starvation.getRegisteredFloor() == null
                        ? 0 : starvation.getRegisteredFloor())
                .build();
    }

    /**
     * 解析下载限速（2026-09 白天/夜间分档）：未配置 download.throttle 块
     * 返回 null（该院不限速，缺省形态，opt-in）；配置了但速率非法/夜间窗
     * 格式错 → 启动失败，不静默降级。速率单位 MB/s（1024 进位，与带宽
     * 普查口径一致）；只配一档 = 全天同速（另一档回落已配档）。
     */
    private HospitalProfile.ThrottleSettings parseThrottle(String code, Overrides overrides) {
        if (overrides == null || overrides.getDownload() == null
                || overrides.getDownload().getThrottle() == null) {
            return null;
        }
        Overrides.Throttle throttle = overrides.getDownload().getThrottle();
        if (throttle.getDay() == null && throttle.getNight() == null) {
            throw new IllegalStateException("sync.hospitals." + code
                    + ".download.throttle 至少配置一个速率（day/night，MB/s）");
        }
        Double day = throttle.getDay() != null ? throttle.getDay() : throttle.getNight();
        Double night = throttle.getNight() != null ? throttle.getNight() : throttle.getDay();
        String windowRaw = throttle.getNightWindow() == null
                || throttle.getNightWindow().trim().isEmpty()
                ? "20:00-07:00" : throttle.getNightWindow().trim();
        com.ykys.dicomparser.domain.model.NightWindow window;
        try {
            window = com.ykys.dicomparser.domain.model.NightWindow.parse(windowRaw);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("sync.hospitals." + code
                    + ".download.throttle.night-window 非法（HH:mm-HH:mm 跨午夜，如 20:00-07:00）: "
                    + throttle.getNightWindow(), e);
        }
        return HospitalProfile.ThrottleSettings.builder()
                .dayBytesPerSecond(toBytesPerSecond(code, "day", day))
                .nightBytesPerSecond(toBytesPerSecond(code, "night", night))
                .nightWindow(window)
                .build();
    }

    /** MB/s → 字节/秒；非正数/NaN/Infinity 启动失败（配错即拦，不静默跑 0 速率） */
    private static long toBytesPerSecond(String code, String tier, Double mbPerSecond) {
        if (mbPerSecond == null || mbPerSecond.isNaN() || mbPerSecond.isInfinite()
                || mbPerSecond <= 0) {
            throw new IllegalStateException("sync.hospitals." + code
                    + ".download.throttle." + tier + " 必须为正数（MB/s）: " + mbPerSecond);
        }
        return Math.round(mbPerSecond * 1024 * 1024);
    }

    /**
     * 解析 Oracle 写侧变换（2026-09-24 写侧转化批）：未配置 transform 块
     * 返回 null（该院不变换，缺省形态，opt-in）；配置了则四键（患者号前缀/
     * 检查号前缀/Study 第 3 段/Series 第 3 段）必须齐全非空——半配=患者号
     * 换了前缀而 UID 没换空间，同院两套口径混写比不变换更难察觉，启动失败。
     * seg3 值是 UID 第 3 段字面量，不得含 '.'。
     */
    private HospitalProfile.TransformSettings parseTransform(String code, Overrides overrides) {
        if (overrides == null || overrides.getTransform() == null) {
            return null;
        }
        Overrides.Transform transform = overrides.getTransform();
        String patientIdPrefix =
                requiredTransformKey(code, "patient-id-prefix", transform.getPatientIdPrefix());
        String accessionPrefix =
                requiredTransformKey(code, "accession-prefix", transform.getAccessionPrefix());
        String studySeg3 =
                requiredTransformKey(code, "study-uid-segment3", transform.getStudyUidSegment3());
        String seriesSeg3 =
                requiredTransformKey(code, "series-uid-segment3", transform.getSeriesUidSegment3());
        if (studySeg3.indexOf('.') >= 0 || seriesSeg3.indexOf('.') >= 0) {
            throw new IllegalStateException("sync.hospitals." + code
                    + ".transform.study-uid-segment3/series-uid-segment3 是 UID 第 3 段字面量，不得包含 '.'");
        }
        return HospitalProfile.TransformSettings.builder()
                .patientIdPrefix(patientIdPrefix)
                .accessionPrefix(accessionPrefix)
                .studyUidSegment3(studySeg3)
                .seriesUidSegment3(seriesSeg3)
                .patientAgeNormalize(transform.getPatientAgeNormalize() == null
                        || transform.getPatientAgeNormalize())
                .build();
    }

    /** transform 四键必填：trim 后空 = 启动失败（半配混写比不变换更难察觉） */
    private static String requiredTransformKey(String code, String key, String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalStateException("sync.hospitals." + code
                    + ".transform." + key + " 未配置（transform 块四键必须齐全）");
        }
        return raw.trim();
    }

    /** 解析可见性验证等级；未配置回落 FILE（12 章一期基线），非法值启动失败 */
    private com.ykys.dicomparser.domain.model.VerificationLevel parseVerificationLevel(
            String code, Overrides overrides) {
        if (overrides == null || overrides.getVerificationLevel() == null
                || overrides.getVerificationLevel().trim().isEmpty()) {
            return com.ykys.dicomparser.domain.model.VerificationLevel.FILE;
        }
        String raw = overrides.getVerificationLevel().trim();
        for (com.ykys.dicomparser.domain.model.VerificationLevel level
                : com.ykys.dicomparser.domain.model.VerificationLevel.values()) {
            if (level.name().equalsIgnoreCase(raw)) {
                return level;
            }
        }
        throw new IllegalStateException("sync.hospitals." + code
                + ".verification-level 非法: " + raw
                + "（允许 DATABASE | PATH | FILE | VIEWER）");
    }

    private static Integer resolveOracleHospitalId(String code, Overrides overrides) {
        if (overrides == null || overrides.getOracleHospitalId() == null) {
            return null;
        }
        String raw = overrides.getOracleHospitalId().trim();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(raw);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("sync.hospitals." + code
                    + ".oracle-hospital-id 非法: " + raw + "（数值或留空=写 NULL）");
        }
    }

    /**
     * 单医院覆盖项。finalRoot 等价于现网 transportPath.<code> 同一落点（零迁移），
     * 由部署配置显式提供；databasePathAnchor 缺省回落现网锚段表。
     */
    public static class Overrides {

        /** 稳定空源等待窗口 */
        private Duration emptySourceWaitWindow;

        /** 源端持续变化升级窗口 */
        private Duration sourceUnstableAlertWindow;

        /** FTP 持续故障确认窗口 */
        private Duration ftpOutageWindow;

        /** 源端静默观察窗口（6.2）；缺省 1 分钟（默认冻结，测试环境可缩短） */
        private Duration sourceQuiescenceWindow;

        /** 注册静默窗口（7.2）；未配置回落 1 分钟，显式 0s/负 = 关闭窗口立即注册 */
        private Duration quietWindow;

        private boolean reuseExistingOracleRegistration;
        private boolean allowSharedStudyDirectories;
        private boolean allowDirectoryStudyUidDrift;

        public boolean isReuseExistingOracleRegistration() { return reuseExistingOracleRegistration; }
        public void setReuseExistingOracleRegistration(boolean value) { reuseExistingOracleRegistration = value; }
        public boolean isAllowSharedStudyDirectories() { return allowSharedStudyDirectories; }
        public void setAllowSharedStudyDirectories(boolean value) { allowSharedStudyDirectories = value; }
        public boolean isAllowDirectoryStudyUidDrift() { return allowDirectoryStudyUidDrift; }
        public void setAllowDirectoryStudyUidDrift(boolean value) { allowDirectoryStudyUidDrift = value; }

        private String oracleHospitalId;

        /** 单轮单院最大领取检查数（6.1） */
        private Integer batchLimit;

        /** 每院并发检查数上限（6.7） */
        private Integer maxConcurrentExams;

        /**
         * 单检查内文件传输并行数（2026-09-28 提速）；未配置回落 1
         * （单会话顺序传输，零行为变化），0/负数运行期按 1 处理。
         */
        private Integer fileDownloadParallelism;

        /** FTP mtime 是否可信（6.2 静默/稳定判据） */
        private Boolean trustedModifiedTime;

        /** 远端摘要是否可信（6.2 快照比较判据） */
        private Boolean trustedRemoteDigest;

        /** 本地最终根目录（现网 transportPath 同一落点） */
        private String finalRoot;

        /** 是否重写标准/数字后缀 DICOM 成品；缺省回落现网转换名单 */
        private Boolean rewriteDicomOutput;

        /** 缺失 (0008,0005) 时的本地默认字符集 */
        private String defaultDicomCharset;

        /** document_path 锚段；缺省回落现网锚段表 */
        private String databasePathAnchor;

        /** 图片附件扩展名（默认 jpg） */
        private List<String> attachmentExtensions;

        /** 明确忽略的扩展名 */
        private List<String> ignoredExtensions;

        /** image360.storage_id；缺省回落全局 sourceFileStorageId */
        private Integer storageId;

        /** 可见性验证等级（12 章）：DATABASE | PATH | FILE | VIEWER；缺省 FILE */
        private String verificationLevel;

        /** FTP 直扫发现配置（v6 4.4，PR-V2）；null = 该院未开发现层 */
        private Discovery discovery;
        private List<Discovery> additionalSources;
        public List<Discovery> getAdditionalSources() { return additionalSources; }
        public void setAdditionalSources(List<Discovery> sources) { this.additionalSources = sources; }

        /** 吞吐地板（2026-09 断供看门狗）；null = 该院不巡检（等待期新院缺省） */
        private Starvation starvation;

        /** 下载限速（2026-09 白天/夜间分档）；null = 该院不限速（缺省，零行为变化） */
        private Download download;

        /**
         * Oracle 写侧变换（2026-09-24 写侧转化批）；null = 该院不变换
         * （缺省，零行为变化）。sync.hospitals.<code>.transform.*：四键
         * （患者号/检查号前缀、Study/Series 第 3 段）配置齐全才生效，
         * 半配启动拒绝（parseTransform）。
         */
        private Transform transform;

        /** sync.hospitals.<code>.download.throttle.*：速率 MB/s，桶键 = 端点 host:port */
        public static class Throttle {

            /** 白天速率上限（MB/s；非夜间窗时段） */
            private Double day;

            /** 夜间速率上限（MB/s；夜间窗时段）；缺省同 day（只配一档=全天同速） */
            private Double night;

            /** 夜间窗（HH:mm-HH:mm 跨午夜）；缺省 20:00-07:00 */
            private String nightWindow;

            public Double getDay() {
                return day;
            }

            public void setDay(Double day) {
                this.day = day;
            }

            public Double getNight() {
                return night;
            }

            public void setNight(Double night) {
                this.night = night;
            }

            public String getNightWindow() {
                return nightWindow;
            }

            public void setNightWindow(String nightWindow) {
                this.nightWindow = nightWindow;
            }
        }

        /** sync.hospitals.<code>.download.* */
        public static class Download {

            /** 下载限速令牌桶配置；null = 该院不限速 */
            private Throttle throttle;

            public Throttle getThrottle() {
                return throttle;
            }

            public void setThrottle(Throttle throttle) {
                this.throttle = throttle;
            }
        }

        /** sync.hospitals.<code>.starvation.*：地板为 24h 滚动窗口计数，0/未配 = 关闭该项 */
        public static class Starvation {

            /** 过去 24h 新入账检查目录数地板（first_seen_at 口径） */
            private Integer discoveredFloor;

            /** 过去 24h 注册完成检查数地板（registered_at 口径） */
            private Integer registeredFloor;

            public Integer getDiscoveredFloor() {
                return discoveredFloor;
            }

            public void setDiscoveredFloor(Integer discoveredFloor) {
                this.discoveredFloor = discoveredFloor;
            }

            public Integer getRegisteredFloor() {
                return registeredFloor;
            }

            public void setRegisteredFloor(Integer registeredFloor) {
                this.registeredFloor = registeredFloor;
            }
        }

        /** sync.hospitals.<code>.discovery.*：ftp-code 必填，其余回落缺省 */
        public static class Discovery {
            private String sourceId;
            public String getSourceId() { return sourceId; }
            public void setSourceId(String id) { sourceId = id; }


            /** ftp-config.ftps 端点编码（医院→端点映射冻结在配置，不再依赖 DWD FTPCODE） */
            private String ftpCode;

            /** 发现根（相对端点根的路径）；空 = 端点根整体 */
            private String discoveryRoot;

            /** INCREMENTAL | FULL；缺省 INCREMENTAL */
            private String scanMode;

            /** 检查目录深度（§21 #24 逐院冻结）；缺省 1 */
            private Integer studyDirDepth;

            /** 块目录层数（v6.1 分块）；缺省 1，硬约束 ≤ study-dir-depth */
            private Integer chunkDepth;

            /** 日历块新鲜窗覆盖（天）；缺省用全局 */
            private Integer freshWindowDays;

            /** 该院扫描并发上限；缺省 1 */
            private Integer scanConcurrency;

            /** 目录 mtime 插队车道开关（v6.1.1）；缺省 false 零行为变化 */
            private Boolean trustedMtime;

            /** 发现根下一级目录白名单（模态口径）；缺省空 = 全部下钻 */
            private List<String> topDirInclude;

            public String getFtpCode() {
                return ftpCode;
            }

            public void setFtpCode(String ftpCode) {
                this.ftpCode = ftpCode;
            }

            public String getDiscoveryRoot() {
                return discoveryRoot;
            }

            public void setDiscoveryRoot(String discoveryRoot) {
                this.discoveryRoot = discoveryRoot;
            }

            public String getScanMode() {
                return scanMode;
            }

            public void setScanMode(String scanMode) {
                this.scanMode = scanMode;
            }

            public Integer getStudyDirDepth() {
                return studyDirDepth;
            }

            public void setStudyDirDepth(Integer studyDirDepth) {
                this.studyDirDepth = studyDirDepth;
            }

            public Integer getChunkDepth() {
                return chunkDepth;
            }

            public void setChunkDepth(Integer chunkDepth) {
                this.chunkDepth = chunkDepth;
            }

            public Integer getFreshWindowDays() {
                return freshWindowDays;
            }

            public void setFreshWindowDays(Integer freshWindowDays) {
                this.freshWindowDays = freshWindowDays;
            }

            public Integer getScanConcurrency() {
                return scanConcurrency;
            }

            public void setScanConcurrency(Integer scanConcurrency) {
                this.scanConcurrency = scanConcurrency;
            }

            public Boolean getTrustedMtime() {
                return trustedMtime;
            }

            public void setTrustedMtime(Boolean trustedMtime) {
                this.trustedMtime = trustedMtime;
            }

            public List<String> getTopDirInclude() {
                return topDirInclude;
            }

            public void setTopDirInclude(List<String> topDirInclude) {
                this.topDirInclude = topDirInclude;
            }
        }

        /** sync.hospitals.<code>.transform.*：四键配置齐全才生效（半配启动拒绝） */
        public static class Transform {

            /** PATIENTID 前缀字母（xxx5 系=医院5 C） */
            private String patientIdPrefix;

            /** ACCESSIONNUMBER 前缀字母（<16 位加前缀、=16 位首字符换前缀） */
            private String accessionPrefix;

            /** StudyInstanceUID 第 3 段字面量（xxx5=936） */
            private String studyUidSegment3;

            /** SeriesInstanceUID 第 3 段字面量（xxx5=933） */
            private String seriesUidSegment3;

            /** PATIENTAGE 尾字母换算整数岁；缺省 true */
            private Boolean patientAgeNormalize;

            public String getPatientIdPrefix() {
                return patientIdPrefix;
            }

            public void setPatientIdPrefix(String patientIdPrefix) {
                this.patientIdPrefix = patientIdPrefix;
            }

            public String getAccessionPrefix() {
                return accessionPrefix;
            }

            public void setAccessionPrefix(String accessionPrefix) {
                this.accessionPrefix = accessionPrefix;
            }

            public String getStudyUidSegment3() {
                return studyUidSegment3;
            }

            public void setStudyUidSegment3(String studyUidSegment3) {
                this.studyUidSegment3 = studyUidSegment3;
            }

            public String getSeriesUidSegment3() {
                return seriesUidSegment3;
            }

            public void setSeriesUidSegment3(String seriesUidSegment3) {
                this.seriesUidSegment3 = seriesUidSegment3;
            }

            public Boolean getPatientAgeNormalize() {
                return patientAgeNormalize;
            }

            public void setPatientAgeNormalize(Boolean patientAgeNormalize) {
                this.patientAgeNormalize = patientAgeNormalize;
            }
        }

        public Duration getEmptySourceWaitWindow() {
            return emptySourceWaitWindow;
        }

        public void setEmptySourceWaitWindow(Duration emptySourceWaitWindow) {
            this.emptySourceWaitWindow = emptySourceWaitWindow;
        }

        public Duration getSourceUnstableAlertWindow() {
            return sourceUnstableAlertWindow;
        }

        public void setSourceUnstableAlertWindow(Duration sourceUnstableAlertWindow) {
            this.sourceUnstableAlertWindow = sourceUnstableAlertWindow;
        }

        public Duration getFtpOutageWindow() {
            return ftpOutageWindow;
        }

        public void setFtpOutageWindow(Duration ftpOutageWindow) {
            this.ftpOutageWindow = ftpOutageWindow;
        }

        public Duration getSourceQuiescenceWindow() {
            return sourceQuiescenceWindow;
        }

        public void setSourceQuiescenceWindow(Duration sourceQuiescenceWindow) {
            this.sourceQuiescenceWindow = sourceQuiescenceWindow;
        }

        public Duration getQuietWindow() {
            return quietWindow;
        }

        public void setQuietWindow(Duration quietWindow) {
            this.quietWindow = quietWindow;
        }

        public String getOracleHospitalId() {
            return oracleHospitalId;
        }

        public void setOracleHospitalId(String oracleHospitalId) {
            this.oracleHospitalId = oracleHospitalId;
        }

        public Integer getBatchLimit() {
            return batchLimit;
        }

        public void setBatchLimit(Integer batchLimit) {
            this.batchLimit = batchLimit;
        }

        public Integer getMaxConcurrentExams() {
            return maxConcurrentExams;
        }

        public void setMaxConcurrentExams(Integer maxConcurrentExams) {
            this.maxConcurrentExams = maxConcurrentExams;
        }

        public Integer getFileDownloadParallelism() {
            return fileDownloadParallelism;
        }

        public void setFileDownloadParallelism(Integer fileDownloadParallelism) {
            this.fileDownloadParallelism = fileDownloadParallelism;
        }

        public Boolean getTrustedModifiedTime() {
            return trustedModifiedTime;
        }

        public void setTrustedModifiedTime(Boolean trustedModifiedTime) {
            this.trustedModifiedTime = trustedModifiedTime;
        }

        public Boolean getTrustedRemoteDigest() {
            return trustedRemoteDigest;
        }

        public void setTrustedRemoteDigest(Boolean trustedRemoteDigest) {
            this.trustedRemoteDigest = trustedRemoteDigest;
        }

        public String getFinalRoot() {
            return finalRoot;
        }

        public void setFinalRoot(String finalRoot) {
            this.finalRoot = finalRoot;
        }

        public Boolean getRewriteDicomOutput() {
            return rewriteDicomOutput;
        }

        public void setRewriteDicomOutput(Boolean rewriteDicomOutput) {
            this.rewriteDicomOutput = rewriteDicomOutput;
        }

        public String getDefaultDicomCharset() {
            return defaultDicomCharset;
        }

        public void setDefaultDicomCharset(String defaultDicomCharset) {
            this.defaultDicomCharset = defaultDicomCharset;
        }

        public String getDatabasePathAnchor() {
            return databasePathAnchor;
        }

        public void setDatabasePathAnchor(String databasePathAnchor) {
            this.databasePathAnchor = databasePathAnchor;
        }

        public List<String> getAttachmentExtensions() {
            return attachmentExtensions;
        }

        public void setAttachmentExtensions(List<String> attachmentExtensions) {
            this.attachmentExtensions = attachmentExtensions;
        }

        public List<String> getIgnoredExtensions() {
            return ignoredExtensions;
        }

        public void setIgnoredExtensions(List<String> ignoredExtensions) {
            this.ignoredExtensions = ignoredExtensions;
        }

        public Integer getStorageId() {
            return storageId;
        }

        public void setStorageId(Integer storageId) {
            this.storageId = storageId;
        }

        public String getVerificationLevel() {
            return verificationLevel;
        }

        public void setVerificationLevel(String verificationLevel) {
            this.verificationLevel = verificationLevel;
        }

        public Discovery getDiscovery() {
            return discovery;
        }

        public void setDiscovery(Discovery discovery) {
            this.discovery = discovery;
        }

        public Starvation getStarvation() {
            return starvation;
        }

        public void setStarvation(Starvation starvation) {
            this.starvation = starvation;
        }

        public Download getDownload() {
            return download;
        }

        public void setDownload(Download download) {
            this.download = download;
        }

        public Transform getTransform() {
            return transform;
        }

        public void setTransform(Transform transform) {
            this.transform = transform;
        }
    }
}
