package com.ykys.dicomparser.application.cutover;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.serializer.SerializerFeature;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncCutoverProperties;
import com.ykys.dicomparser.contract.FrozenHospitalCatalog;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.ScanCursor;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.port.OracleRegistrationRepository;
import com.ykys.dicomparser.port.ScanCursorRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncJobRepository.JobAnchor;
import com.ykys.dicomparser.port.SyncJobRepository.StateCountSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 切换水印一次性只读工具（代码设计 10.4 / 18.8，v6 台账口径重建于 PR-V5）：
 * sync.cutover.watermark.enabled=true 时以 CommandLineRunner 运行——按只读
 * 查询生成各院带 SHA-256 校验和的发布附件（JSON + .sha256），生成后进程退出。
 * 绝不写业务表；回滚读取同一附件重新核对。
 *
 * <p>v6 截面全部取自有台账 sync_job：maxJobId/maxRegisteredAt 锚点、
 * 14 态全量计数、REGISTERING 在途核对 Oracle 已提交行（D04 崩溃恢复候选）。
 * 旧日期窗口上界随 lag-days 退役删除——FTP 直扫是全量行集，截面即生成时刻。
 *
 * <p>新旧集合重叠校验：旧注册集合与本程序注册角色覆盖医院重叠即拒绝生成
 * （水印不得掩盖双写者）。旧集合是旧进程侧事实，必须由切换流程显式提供。
 */
@Component
@ConditionalOnProperty(value = "sync.cutover.watermark.enabled", havingValue = "true")
public class CutoverWatermarkWriter implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(CutoverWatermarkWriter.class);

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** 在途核对抽样上限：REGISTERING 逐行查 Oracle，控制只读负载 */
    private static final int RECONCILIATION_SAMPLE_LIMIT = 100;

    /** 在途核对回看窗口：早于此的 REGISTERING 视为老旧积压，人工处理不混入 */
    private static final int RECONCILIATION_LOOKBACK_DAYS = 7;

    private final SyncCutoverProperties cutoverProperties;
    private final HospitalProfileProperties profileProperties;
    private final RoleOwnershipProperties roleOwnership;
    private final SyncJobRepository jobRepository;
    private final OracleRegistrationRepository oracleRepository;
    private final ScanCursorRepository scanCursorRepository;
    private final ConfigurableEnvironment environment;

    public CutoverWatermarkWriter(SyncCutoverProperties cutoverProperties,
                                  HospitalProfileProperties profileProperties,
                                  RoleOwnershipProperties roleOwnership,
                                  SyncJobRepository jobRepository,
                                  OracleRegistrationRepository oracleRepository,
                                  ScanCursorRepository scanCursorRepository,
                                  ConfigurableEnvironment environment) {
        this.cutoverProperties = cutoverProperties;
        this.profileProperties = profileProperties;
        this.roleOwnership = roleOwnership;
        this.jobRepository = jobRepository;
        this.oracleRepository = oracleRepository;
        this.scanCursorRepository = scanCursorRepository;
        this.environment = environment;
    }

    @Override
    public void run(String... args) {
        try {
            int written = writeAll();
            log.info("切换水印生成完毕: 医院数={} 输出目录={}", written,
                    cutoverProperties.getWatermark().getOutputDir());
            System.exit(0);
        } catch (RuntimeException e) {
            log.error("切换水印生成失败（不产生部分可信附件）", e);
            System.exit(1);
        }
    }

    int writeAll() {
        validateNoRegistrationOverlap();
        Map<String, HospitalProfile> profiles = profileProperties.buildProfiles();
        List<String> hospitals = targetHospitals(profiles);
        String configurationSha256 = configurationSha256();
        Set<String> newDownload = coverageOrAll(roleOwnership.getDownload(), profiles);
        Set<String> newRegistration = coverageOrAll(roleOwnership.getRegistration(), profiles);

        Path outputDir = Paths.get(cutoverProperties.getWatermark().getOutputDir());
        int written = 0;
        for (String code : hospitals) {
            HospitalProfile profile = profiles.get(code);
            CutoverWatermark watermark = buildWatermark(profile, configurationSha256,
                    newDownload, newRegistration);
            written += writeArtifact(outputDir, watermark);
        }
        return written;
    }

    /** 旧注册集合 ∩ 新注册覆盖 非空 = 双写者风险，拒绝生成整个水印（医院级归并：通道拆码与本体是同一医院） */
    void validateNoRegistrationOverlap() {
        Set<String> legacy = lowerCased(cutoverProperties.getWatermark()
                .getLegacyRegistrationHospitals());
        if (legacy.isEmpty()) {
            return;
        }
        Set<String> newCoverage = lowerCased(roleOwnership.getRegistration().getHospitals());
        if (newCoverage.isEmpty()) {
            // 空清单 = 覆盖全部契约医院（Role 语义）
            newCoverage = lowerCased(FrozenHospitalCatalog.codeToDomain().keySet());
        }
        Set<String> overlap = canonicalHospitalCodes(legacy);
        overlap.retainAll(canonicalHospitalCodes(newCoverage));
        if (!overlap.isEmpty()) {
            throw new IllegalStateException("旧注册医院与新注册覆盖重叠，拒绝生成水印: "
                    + overlap + "（先完成旧注册排空/排除，见代码设计 10.4）");
        }
    }

    /** 医院码归并医院本体（xxx5 通道拆码 → xxx5）：同院通道拆码是同一注册写者 */
    private static Set<String> canonicalHospitalCodes(Set<String> codes) {
        Set<String> out = new LinkedHashSet<String>();
        for (String code : codes) {
            out.add(FrozenHospitalCatalog.canonicalCode(code));
        }
        return out;
    }

    private CutoverWatermark buildWatermark(HospitalProfile profile, String configurationSha256,
                                            Set<String> newDownload, Set<String> newRegistration) {
        CutoverWatermark watermark = new CutoverWatermark();
        watermark.setHospitalCode(profile.getHospitalCode());
        watermark.setDomainId(profile.getDomainId());
        watermark.setGeneratedAt(LocalDateTime.now(profile.getBusinessZone()).format(ISO));
        watermark.setConfigurationSha256(configurationSha256);
        watermark.setLegacyDownloadHospitals(new LinkedHashSet<String>(
                cutoverProperties.getWatermark().getLegacyDownloadHospitals()));
        watermark.setLegacyRegistrationHospitals(new LinkedHashSet<String>(
                cutoverProperties.getWatermark().getLegacyRegistrationHospitals()));
        watermark.setNewDownloadHospitals(newDownload);
        watermark.setNewRegistrationHospitals(newRegistration);

        // FTP 扫描水位（sync_scan_cursor，path+mtime 双高水位）：
        // 回滚后旧链路/工具A 的接管边界参考（审计截面，不是领取点）
        ScanCursor cursor = scanCursorRepository.findByHospital(profile.getHospitalCode()).orElse(null);
        if (cursor != null) {
            watermark.setWatermarkPath(cursor.getWatermarkPath());
            watermark.setWatermarkMtime(cursor.getWatermarkMtime() == null
                    ? null : cursor.getWatermarkMtime().format(ISO));
        }

        // 台账锚点（W1）：单院 max(id) / max(registered_at)
        JobAnchor anchor = jobRepository.selectMaxAnchor(profile.getHospitalCode());
        if (anchor != null) {
            watermark.setMaxJobId(anchor.getMaxJobId());
            watermark.setMaxRegisteredAt(anchor.getMaxRegisteredAt() == null
                    ? null : anchor.getMaxRegisteredAt().format(ISO));
        }

        // 状态截面（W2）：14 态全量 + 在途段摘要
        List<StateCountSnapshot> snapshots =
                jobRepository.selectStateCounts(profile.getHospitalCode());
        for (StateCountSnapshot snapshot : snapshots) {
            watermark.getStateCountsAndOldestTimes().put(snapshot.getState(),
                    CutoverWatermark.StateSnapshot.of(snapshot.getCount(),
                            snapshot.getOldestFirstSeenAt()));
        }
        watermark.setDownloadInFlight(CutoverWatermark.InFlightSnapshot.of(
                sumStates(snapshots, SyncJobStateNames.DOWNLOAD_IN_FLIGHT),
                oldestOfStates(snapshots, SyncJobStateNames.DOWNLOAD_IN_FLIGHT)));
        watermark.setRegistrationInFlight(CutoverWatermark.InFlightSnapshot.of(
                sumStates(snapshots, Collections.singletonList("REGISTERING")),
                oldestOfStates(snapshots, Collections.singletonList("REGISTERING"))));

        // 在途核对（W3/W4）：REGISTERING 抽样查 Oracle
        watermark.setOracleCommittedButRegistering(
                reconcileOracleCommittedButRegistering(profile));
        return watermark;
    }

    /** 在途核对：REGISTERING 近 7 天抽样查 Oracle（已提交未 REGISTERED = 崩溃恢复候选） */
    private CutoverWatermark.ReconciliationSnapshot reconcileOracleCommittedButRegistering(
            HospitalProfile profile) {
        CutoverWatermark.ReconciliationSnapshot reconciliation =
                new CutoverWatermark.ReconciliationSnapshot();
        LocalDateTime lower = LocalDateTime.now(profile.getBusinessZone())
                .minusDays(RECONCILIATION_LOOKBACK_DAYS);
        List<SyncJob> pending = jobRepository.selectRegisteringForReconciliation(
                profile.getHospitalCode(), RECONCILIATION_SAMPLE_LIMIT);
        reconciliation.setCheckedJobs(pending.size());
        for (SyncJob job : pending) {
            if (job.getFirstSeenAt() != null && job.getFirstSeenAt().isBefore(lower)) {
                continue; // 老旧积压另行人工处理，不混入在途核对
            }
            try {
                if (!oracleRepository.findStudiesByInstanceUid(job.getStudyInstanceUid()).isEmpty()) {
                    reconciliation.setCommittedButRegistering(
                            reconciliation.getCommittedButRegistering() + 1);
                    if (reconciliation.getCommittedJobIdSamples().size() < 10) {
                        reconciliation.getCommittedJobIdSamples().add(job.getId());
                    }
                }
            } catch (RuntimeException e) {
                log.warn("在途核对单检查查询失败（跳过）: {}/{} {}",
                        job.getHospitalCode(), job.getId(), e.getMessage());
            }
        }
        return reconciliation;
    }

    /** 写 JSON 附件 + .sha256 校验文件；写失败抛错（不产生无校验和的附件） */
    private int writeArtifact(Path outputDir, CutoverWatermark watermark) {
        try {
            Files.createDirectories(outputDir);
            String json = JSON.toJSONString(watermark,
                    SerializerFeature.PrettyFormat, SerializerFeature.WriteMapNullValue);
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            Path jsonFile = outputDir.resolve(watermark.getHospitalCode()
                    + "-cutover-watermark.json");
            Path shaFile = outputDir.resolve(jsonFile.getFileName() + ".sha256");
            Files.write(jsonFile, bytes);
            Files.write(shaFile, (sha256Hex(bytes) + "  "
                    + jsonFile.getFileName() + "\n").getBytes(StandardCharsets.UTF_8));
            log.info("水印附件已写入: {} (sha256={})", jsonFile, sha256Hex(bytes));
            return 1;
        } catch (IOException e) {
            throw new IllegalStateException("水印附件写入失败: "
                    + watermark.getHospitalCode() + " " + e.getMessage(), e);
        }
    }

    /** 配置快照哈希：全部 sync.* 生效属性（键排序后 k=v 拼接）的 SHA-256 */
    String configurationSha256() {
        Map<String, String> collected = new TreeMap<String, String>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (source instanceof EnumerablePropertySource) {
                for (String key : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
                    if (key.startsWith("sync.")) {
                        collected.put(key, String.valueOf(source.getProperty(key)));
                    }
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : collected.entrySet()) {
            sb.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
        }
        return sha256Hex(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private List<String> targetHospitals(Map<String, HospitalProfile> profiles) {
        List<String> configured = cutoverProperties.getWatermark().getHospitals();
        if (configured == null || configured.isEmpty()) {
            return new ArrayList<String>(profiles.keySet());
        }
        for (String code : configured) {
            if (!profiles.containsKey(code)) {
                throw new IllegalStateException("sync.cutover.watermark.hospitals "
                        + "配置了契约外医院: " + code);
            }
        }
        return configured;
    }

    private Set<String> coverageOrAll(RoleOwnershipProperties.Role role,
                                      Map<String, HospitalProfile> profiles) {
        if (!role.isEnabled() || role.getHospitals().isEmpty()) {
            return new LinkedHashSet<String>(profiles.keySet());
        }
        return new LinkedHashSet<String>(role.getHospitals());
    }

    private static Set<String> lowerCased(Iterable<String> values) {
        Set<String> lower = new LinkedHashSet<String>();
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.trim().isEmpty()) {
                    lower.add(value.trim().toLowerCase());
                }
            }
        }
        return lower;
    }

    private static long sumStates(List<StateCountSnapshot> snapshots, List<String> states) {
        long sum = 0L;
        for (StateCountSnapshot snapshot : snapshots) {
            if (states.contains(snapshot.getState())) {
                sum += snapshot.getCount();
            }
        }
        return sum;
    }

    private static LocalDateTime oldestOfStates(List<StateCountSnapshot> snapshots,
                                                List<String> states) {
        LocalDateTime oldest = null;
        for (StateCountSnapshot snapshot : snapshots) {
            if (states.contains(snapshot.getState())
                    && snapshot.getOldestFirstSeenAt() != null
                    && (oldest == null || snapshot.getOldestFirstSeenAt().isBefore(oldest))) {
                oldest = snapshot.getOldestFirstSeenAt();
            }
        }
        return oldest;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder sb = new StringBuilder();
            for (byte b : digest.digest(bytes)) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 在途段状态名（水印摘要口径；与 SyncJobState 常量同步维护） */
    private static final class SyncJobStateNames {
        static final List<String> DOWNLOAD_IN_FLIGHT = Collections.unmodifiableList(
                java.util.Arrays.asList("DISCOVERED", "OBSERVING", "READY",
                        "TRANSFERRING", "STAGED", "APPENDING"));
    }
}
