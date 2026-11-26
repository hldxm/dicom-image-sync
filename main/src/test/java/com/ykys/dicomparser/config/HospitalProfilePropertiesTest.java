package com.ykys.dicomparser.config;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 医院 Profile 配置装配（代码设计 3.2 / 18.4 迁移已确认规则）：
 * 现网兼容基线（转换名单、医院11 锚段）作为默认值冻结在代码内，
 * 配置只能覆盖契约目录的 14 码（10 院 + xxx5 四通道拆码）。
 */
class HospitalProfilePropertiesTest {

    @Test
    void evidenceReuseBindsPerHospitalAndDefaultsToStrict() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        org.springframework.boot.context.properties.bind.Binder binder = new org.springframework.boot.context.properties.bind.Binder(
                new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(
                        new java.util.HashMap<String, Object>() {{
                            put("sync.hospitals.xxx5_ct.reuse-existing-oracle-registration", true);
                            put("sync.hospitals.xxx5_ct.allow-directory-study-uid-drift", true);
                            put("sync.hospitals.xxx5_dr.allow-shared-study-directories", true);
                        }}));
        binder.bind("sync", org.springframework.boot.context.properties.bind.Bindable.ofInstance(properties));
        Map<String, HospitalProfile> profiles = properties.buildProfiles();
        assertTrue(profiles.get("xxx5_ct").isReuseExistingOracleRegistration());
        assertTrue(profiles.get("xxx5_ct").isAllowDirectoryStudyUidDrift());
        assertTrue(profiles.get("xxx5_dr").isAllowSharedStudyDirectories());
        assertFalse(profiles.get("xxx2").isReuseExistingOracleRegistration());
        assertFalse(profiles.get("xxx5_dr").isAllowDirectoryStudyUidDrift());
    }

    @Test
    void legacyBaselineAppliedToAllHospitals() {
        Map<String, HospitalProfile> profiles = new HospitalProfileProperties().buildProfiles();
        assertEquals(14, profiles.size());

        // 现网“转换服务器上的文件”名单
        assertTrue(profiles.get("xxx3").isRewriteDicomOutput());
        assertTrue(profiles.get("xxx5").isRewriteDicomOutput());
        assertTrue(profiles.get("xxx6").isRewriteDicomOutput());
        assertTrue(profiles.get("xxx7").isRewriteDicomOutput());
        assertTrue(profiles.get("xxx8").isRewriteDicomOutput());
        assertFalse(profiles.get("xxx1").isRewriteDicomOutput());
        assertFalse(profiles.get("xxx2").isRewriteDicomOutput());
        assertFalse(profiles.get("xxx4").isRewriteDicomOutput());
        assertFalse(profiles.get("xxx9").isRewriteDicomOutput());
        assertFalse(profiles.get("xxx10").isRewriteDicomOutput());

        // 通道拆码继承 xxx5 重写与锚段：共享根 + 同院存量路径口径，
        // 默认原样复制会造成同院两种成品行为（字符集补写丢失，20260918 审核 R3）
        assertTrue(profiles.get("xxx5_ct").isRewriteDicomOutput());
        assertTrue(profiles.get("xxx5_dr").isRewriteDicomOutput());
        assertTrue(profiles.get("xxx5_mri").isRewriteDicomOutput());
        assertTrue(profiles.get("xxx5_pet").isRewriteDicomOutput());
        assertEquals("xxx5", profiles.get("xxx5_ct").getDatabasePathAnchor());
        assertEquals("xxx5", profiles.get("xxx5_dr").getDatabasePathAnchor());
        assertEquals("xxx5", profiles.get("xxx5_mri").getDatabasePathAnchor());
        assertEquals("xxx5", profiles.get("xxx5_pet").getDatabasePathAnchor());

        // 医院11 系三院锚段 "xxx11"，其余回落医院 code（anchor 空由适配器解析）
        assertEquals("xxx11", profiles.get("xxx6").getDatabasePathAnchor());
        assertEquals("xxx11", profiles.get("xxx8").getDatabasePathAnchor());
        assertEquals("1.3.6.1.4.1.10000.001.001.1.3", profiles.get("xxx3").getDomainId());

        // 附件默认 jpg
        assertEquals(java.util.Collections.singletonList("jpg"),
                profiles.get("xxx3").getAttachmentExtensions());
    }

    @Test
    void overridesWinOverBaseline() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx3 = new HospitalProfileProperties.Overrides();
        xxx3.setFinalRoot("/custom/xxx3");
        xxx3.setRewriteDicomOutput(false);
        xxx3.setDefaultDicomCharset("GB18030");
        xxx3.setIgnoredExtensions(java.util.Collections.singletonList("md5"));
        xxx3.setEmptySourceWaitWindow(java.time.Duration.ofSeconds(3));
        xxx3.setSourceUnstableAlertWindow(java.time.Duration.ofSeconds(4));
        xxx3.setFtpOutageWindow(java.time.Duration.ofSeconds(5));
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx3", xxx3);
        properties.setHospitals(map);

        HospitalProfile profile = properties.buildProfiles().get("xxx3");
        assertEquals("/custom/xxx3", profile.getFinalRoot());
        assertFalse(profile.isRewriteDicomOutput());
        assertEquals("GB18030", profile.getDefaultDicomCharset());
        assertEquals(java.util.Collections.singletonList("md5"), profile.getIgnoredExtensions());
        assertEquals(java.time.Duration.ofSeconds(3), profile.getEmptySourceWaitWindow());
        assertEquals(java.time.Duration.ofSeconds(4), profile.getSourceUnstableAlertWindow());
        assertEquals(java.time.Duration.ofSeconds(5), profile.getFtpOutageWindow());
    }

    @Test
    void quiescenceWindowDefaultsToOneMinuteAndIsOverridable() {
        // 缺省 = 1 分钟（1613561 定稿，生产行为）；覆盖必须能一路流到 SourceQuiescencePolicy
        HospitalProfileProperties properties = new HospitalProfileProperties();
        assertEquals(java.time.Duration.ofMinutes(1),
                properties.buildProfiles().get("xxx3").getSourceQuiescenceWindow());

        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        xxx2.setSourceQuiescenceWindow(java.time.Duration.ofSeconds(2));
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);

        assertEquals(java.time.Duration.ofSeconds(2),
                properties.buildProfiles().get("xxx2").getSourceQuiescenceWindow());
    }

    @Test
    void unknownHospitalCodeFailsStartup() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("no-such-hospital", new HospitalProfileProperties.Overrides());
        properties.setHospitals(map);
        assertThrows(IllegalStateException.class, properties::buildProfiles);
    }

    // ==================== 一级目录白名单（模态口径旋钮）====================

    /** 组装只含 discovery 块的 xxx1 覆盖（topDirInclude 传 null = 未配置该键） */
    private static HospitalProfileProperties xxx1WithTopDirs(java.util.List<String> topDirInclude) {
        HospitalProfileProperties.Overrides.Discovery discovery =
                new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("XXX1FTP_NEW");
        discovery.setTopDirInclude(topDirInclude);
        HospitalProfileProperties.Overrides xxx1 = new HospitalProfileProperties.Overrides();
        xxx1.setDiscovery(discovery);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx1", xxx1);
        HospitalProfileProperties properties = new HospitalProfileProperties();
        properties.setHospitals(map);
        return properties;
    }

    @Test
    void topDirIncludeNormalizesToTrimmedSortedDistinctList() {
        // trim、去重、字典序、不可变；未配置该键 = 空清单 = 全部下钻
        HospitalProfile profile = xxx1WithTopDirs(java.util.Arrays.asList(" MR ", "CT", "MR"))
                .buildProfiles().get("xxx1");
        assertEquals(java.util.Arrays.asList("CT", "MR"),
                profile.getDiscovery().getTopDirInclude(), "trim+去重+字典序");

        HospitalProfile omitted = xxx1WithTopDirs(null).buildProfiles().get("xxx1");
        assertTrue(omitted.getDiscovery().getTopDirInclude().isEmpty(),
                "未配置 = 空清单（全部下钻，现网缺省行为）");
    }

    @Test
    void topDirIncludeWithPathSeparatorFailsStartup() {
        // 白名单是发现根下一级目录名而非路径：带 "/" 启动拒绝，不静默半生效
        assertThrows(IllegalStateException.class,
                () -> xxx1WithTopDirs(java.util.Arrays.asList("CT", "MR/2026")).buildProfiles());
    }

    @Test
    void topDirIncludeBlankEntryFailsStartup() {
        // 空项=配置笔误（多余逗号），静默忽略会让白名单比配置者预期的窄
        assertThrows(IllegalStateException.class,
                () -> xxx1WithTopDirs(java.util.Arrays.asList("CT", "  ")).buildProfiles());
    }

    // ==================== PR-V4：注册段旋钮装配（7.2 v6）====================

    @Test
    void quietWindowDefaultsToOneMinute() {
        Map<String, HospitalProfile> profiles = new HospitalProfileProperties().buildProfiles();
        for (HospitalProfile profile : profiles.values()) {
            assertEquals(java.time.Duration.ofMinutes(1), profile.getQuietWindow(),
                    "静默窗口缺省 1 分钟（测试环境可逐院缩短）");
            assertNull(profile.getOracleHospitalId(),
                    "未配置院内码 = 该院不开注册，注册角色门禁应拦截");
            assertFalse(profile.isOracleHospitalIdConfigured(),
                    "未配置时 configured 必须 false（与显式配空区分）");
        }
    }

    @Test
    void quietWindowZeroOrNegativeOverrideDisablesWindow() {
        // 显式配 0s/负值原样下传（无启动校验拦截）：运行时 QuietWindowPolicy 判
        // EXPIRED 立即注册——"配 0s 关闭"是文档承诺的逐院关闭通道，配置层必须放行
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides zero = new HospitalProfileProperties.Overrides();
        zero.setQuietWindow(java.time.Duration.ZERO);
        HospitalProfileProperties.Overrides negative = new HospitalProfileProperties.Overrides();
        negative.setQuietWindow(java.time.Duration.ofSeconds(-1));
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", zero);
        map.put("xxx3", negative);
        properties.setHospitals(map);

        assertEquals(java.time.Duration.ZERO,
                properties.buildProfiles().get("xxx2").getQuietWindow());
        assertEquals(java.time.Duration.ofSeconds(-1),
                properties.buildProfiles().get("xxx3").getQuietWindow());
    }

    @Test
    void quietWindowAndOracleHospitalIdOverridesAreApplied() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        xxx2.setQuietWindow(java.time.Duration.ofSeconds(30));
        xxx2.setOracleHospitalId("5");
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);

        HospitalProfile profile = properties.buildProfiles().get("xxx2");
        assertEquals(java.time.Duration.ofSeconds(30), profile.getQuietWindow());
        assertEquals(Integer.valueOf(5), profile.getOracleHospitalId());
        assertTrue(profile.isOracleHospitalIdConfigured());
    }

    @Test
    void blankOracleHospitalIdMeansExplicitNull() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx5 =
                new HospitalProfileProperties.Overrides();
        xxx5.setOracleHospitalId(" ");
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx5", xxx5);
        properties.setHospitals(map);

        HospitalProfile profile = properties.buildProfiles().get("xxx5");
        assertNull(profile.getOracleHospitalId());
        assertTrue(profile.isOracleHospitalIdConfigured());
    }

    @Test
    void nonNumericOracleHospitalIdFailsStartup() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        xxx2.setOracleHospitalId("abc");
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> properties.buildProfiles());
        assertTrue(e.getMessage().contains("oracle-hospital-id"), e.getMessage());
    }

    // ==================== PR-8：可见性验证等级装配（12 章 / 18.8）====================

    @Test
    void verificationLevelDefaultsToFile() {
        Map<String, HospitalProfile> profiles = new HospitalProfileProperties().buildProfiles();
        for (HospitalProfile profile : profiles.values()) {
            assertEquals(com.ykys.dicomparser.domain.model.VerificationLevel.FILE,
                    profile.getVerificationLevel(), profile.getHospitalCode());
        }
    }

    @Test
    void verificationLevelOverrideIsParsedCaseInsensitive() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx3 = new HospitalProfileProperties.Overrides();
        xxx3.setVerificationLevel(" database ");
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx3", xxx3);
        properties.setHospitals(map);

        assertEquals(com.ykys.dicomparser.domain.model.VerificationLevel.DATABASE,
                properties.buildProfiles().get("xxx3").getVerificationLevel());
    }

    @Test
    void invalidVerificationLevelFailsStartup() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        xxx2.setVerificationLevel("strict");
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                properties::buildProfiles);
        assertTrue(e.getMessage().contains("verification-level"), e.getMessage());
    }

    // ==================== 源端静默窗口（6.2；缺省全院 1 分钟，测试环境可逐院缩短）====================

    @Test
    void sourceQuiescenceWindowIsFixedAtOneMinuteForAllHospitals() {
        Map<String, HospitalProfile> profiles = new HospitalProfileProperties().buildProfiles();
        for (HospitalProfile profile : profiles.values()) {
            assertEquals(java.time.Duration.ofMinutes(1),
                    profile.getSourceQuiescenceWindow(), profile.getHospitalCode());
        }
    }

    // ==================== v6.1：分块发现旋钮装配 ====================

    @Test
    void chunkDepthAndFreshWindowOverridesAreApplied() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery =
                new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("FTP_XXX2");
        discovery.setChunkDepth(4);
        discovery.setStudyDirDepth(5);
        discovery.setFreshWindowDays(14);
        xxx2.setDiscovery(discovery);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);

        HospitalProfile.DiscoverySettings settings =
                properties.buildProfiles().get("xxx2").getDiscovery();
        assertEquals(4, settings.getChunkDepth());
        assertEquals(5, settings.getStudyDirDepth());
        assertEquals(Integer.valueOf(14), settings.getFreshWindowDays());
    }

    @Test
    void chunkDepthDefaultsToFlatOneWithoutOverride() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx3 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery =
                new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("FTP_XXX3");
        xxx3.setDiscovery(discovery);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx3", xxx3);
        properties.setHospitals(map);

        HospitalProfile.DiscoverySettings settings =
                properties.buildProfiles().get("xxx3").getDiscovery();
        assertEquals(1, settings.getChunkDepth(), "未配置回落平面块（缺省 1）");
        assertNull(settings.getFreshWindowDays(), "未配置 = 用全局新鲜窗");
        assertFalse(settings.isTrustedMtime(),
                "目录 mtime 插队车道缺省关（零行为变化）");
    }

    @Test
    void trustedMtimeOverrideOpensFastlanePerHospital() {
        // v6.1.1 插队车道逐院开关：配置开只影响该院，别院缺省关
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery =
                new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("FTP_XXX2");
        discovery.setTrustedMtime(true);
        xxx2.setDiscovery(discovery);
        HospitalProfileProperties.Overrides xxx3 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery xxx3Discovery =
                new HospitalProfileProperties.Overrides.Discovery();
        xxx3Discovery.setFtpCode("FTP_XXX3");
        xxx3.setDiscovery(xxx3Discovery);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        map.put("xxx3", xxx3);
        properties.setHospitals(map);

        Map<String, HospitalProfile> profiles = properties.buildProfiles();
        assertTrue(profiles.get("xxx2").getDiscovery().isTrustedMtime());
        assertFalse(profiles.get("xxx3").getDiscovery().isTrustedMtime());
    }

    @Test
    void chunkDepthExceedingStudyDirDepthFailsStartup() {
        // 硬不变量：检查目录永不跨块（跨块的检查在块间 diff/水位口径下必漏）
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery =
                new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("FTP_XXX2");
        discovery.setChunkDepth(5);
        discovery.setStudyDirDepth(4);
        xxx2.setDiscovery(discovery);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                properties::buildProfiles);
        assertTrue(e.getMessage().contains("不得大于"), e.getMessage());
    }

    @Test
    void invalidChunkDepthAndFreshWindowValuesFailStartup() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery =
                new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("FTP_XXX2");
        discovery.setChunkDepth(0);
        xxx2.setDiscovery(discovery);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);
        assertThrows(IllegalStateException.class, properties::buildProfiles);

        discovery.setChunkDepth(1);
        discovery.setFreshWindowDays(-1);
        assertThrows(IllegalStateException.class, properties::buildProfiles);
    }

    // ==================== 2026-09：吞吐地板（断供看门狗）装配 ====================

    @Test
    void starvationDefaultsToNullWithoutOverride() {
        // 未配置 = 该院不巡检（等待期新院缺省形态，零行为）
        Map<String, HospitalProfile> profiles = new HospitalProfileProperties().buildProfiles();
        for (HospitalProfile profile : profiles.values()) {
            assertNull(profile.getStarvation(), profile.getHospitalCode());
        }
    }

    @Test
    void starvationFloorsOverrideIsApplied() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery =
                new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("FTP_XXX2");
        xxx2.setDiscovery(discovery);
        HospitalProfileProperties.Overrides.Starvation starvation =
                new HospitalProfileProperties.Overrides.Starvation();
        starvation.setDiscoveredFloor(500);
        starvation.setRegisteredFloor(100);
        xxx2.setStarvation(starvation);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);

        HospitalProfile.StarvationSettings floors =
                properties.buildProfiles().get("xxx2").getStarvation();
        assertEquals(500, floors.getDiscoveredFloor());
        assertEquals(100, floors.getRegisteredFloor());
    }

    @Test
    void starvationFloorPartialConfigLeavesOthersZero() {
        // 只配注册地板：发现地板回落 0（关闭该项），且不要求开发现层
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx1 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Starvation starvation =
                new HospitalProfileProperties.Overrides.Starvation();
        starvation.setRegisteredFloor(50);
        xxx1.setStarvation(starvation);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx1", xxx1);
        properties.setHospitals(map);

        HospitalProfile.StarvationSettings floors =
                properties.buildProfiles().get("xxx1").getStarvation();
        assertEquals(0, floors.getDiscoveredFloor());
        assertEquals(50, floors.getRegisteredFloor());
    }

    @Test
    void negativeStarvationFloorFailsStartup() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Starvation starvation =
                new HospitalProfileProperties.Overrides.Starvation();
        starvation.setDiscoveredFloor(-1);
        xxx2.setStarvation(starvation);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                properties::buildProfiles);
        assertTrue(e.getMessage().contains("discovered-floor"), e.getMessage());
    }

    @Test
    void discoveredFloorWithoutDiscoveryFailsStartup() {
        // 无人发现则 first_seen_at 恒不增长，发现地板巡检必然永久告警——启动即拦
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Starvation starvation =
                new HospitalProfileProperties.Overrides.Starvation();
        starvation.setDiscoveredFloor(100);
        xxx2.setStarvation(starvation);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                properties::buildProfiles);
        assertTrue(e.getMessage().contains("未开发现层"), e.getMessage());
    }

    // ==================== 下载限速（2026-09 白天/夜间分档）====================

    @Test
    void throttleNullWhenUnset() {
        Map<String, HospitalProfile> profiles = new HospitalProfileProperties().buildProfiles();
        for (HospitalProfile profile : profiles.values()) {
            assertNull(profile.getThrottle());
        }
    }

    @Test
    void throttleParsedToBytesWithDefaultWindow() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx5 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery = new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("XXX5_CC");
        xxx5.setDiscovery(discovery);
        xxx5.setDownload(download(5.0, 10.0, null));
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx5", xxx5);
        properties.setHospitals(map);

        HospitalProfile.ThrottleSettings throttle =
                properties.buildProfiles().get("xxx5").getThrottle();
        assertEquals(5 * 1024 * 1024, throttle.getDayBytesPerSecond());
        assertEquals(10 * 1024 * 1024, throttle.getNightBytesPerSecond());
        assertEquals(com.ykys.dicomparser.domain.model.NightWindow.parse("20:00-07:00"),
                throttle.getNightWindow());
    }

    @Test
    void throttleSingleTierFallsBackAndCustomWindow() {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery = new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("XXX2FTP");
        xxx2.setDiscovery(discovery);
        xxx2.setDownload(download(4.0, null, "21:00-06:00"));
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);

        HospitalProfile.ThrottleSettings throttle =
                properties.buildProfiles().get("xxx2").getThrottle();
        assertEquals(4 * 1024 * 1024, throttle.getDayBytesPerSecond());
        assertEquals(4 * 1024 * 1024, throttle.getNightBytesPerSecond()); // 只配一档=全天同速
        assertEquals(com.ykys.dicomparser.domain.model.NightWindow.parse("21:00-06:00"),
                throttle.getNightWindow());
    }

    @Test
    void throttleInvalidValuesFailStartup() {
        assertThrottleRejected(download(-5.0, 10.0, null), "day");
        assertThrottleRejected(download(5.0, 0.0, null), "night");
        assertThrottleRejected(download(null, null, null), "至少配置一个速率");
        assertThrottleRejected(download(5.0, 10.0, "25:00-07:00"), "night-window");
        assertThrottleRejected(download(5.0, 10.0, "07:00-07:00"), "night-window");
    }

    private static HospitalProfileProperties.Overrides.Download download(Double day, Double night,
                                                               String nightWindow) {
        HospitalProfileProperties.Overrides.Throttle throttle = new HospitalProfileProperties.Overrides.Throttle();
        throttle.setDay(day);
        throttle.setNight(night);
        throttle.setNightWindow(nightWindow);
        HospitalProfileProperties.Overrides.Download download = new HospitalProfileProperties.Overrides.Download();
        download.setThrottle(throttle);
        return download;
    }

    private static void assertThrottleRejected(HospitalProfileProperties.Overrides.Download download,
                                               String expectedFragment) {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx11 = new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery = new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("XXX11FTP");
        xxx11.setDiscovery(discovery);
        xxx11.setDownload(download);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx6", xxx11);
        properties.setHospitals(map);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                properties::buildProfiles);
        assertTrue(e.getMessage().contains(expectedFragment), e.getMessage());
    }

    // ==================== Oracle 写侧变换（2026-09-24 写侧转化批）装配 ====================

    /** 四键齐全的 xxx5 形变换块 */
    private static HospitalProfileProperties.Overrides.Transform transform(
            String pid, String acc, String study, String series) {
        HospitalProfileProperties.Overrides.Transform t =
                new HospitalProfileProperties.Overrides.Transform();
        t.setPatientIdPrefix(pid);
        t.setAccessionPrefix(acc);
        t.setStudyUidSegment3(study);
        t.setSeriesUidSegment3(series);
        return t;
    }

    @Test
    void transformDefaultsToNullWithoutOverride() {
        // 未配置 = 该院不变换（缺省形态，全链零行为变化，opt-in）
        Map<String, HospitalProfile> profiles = new HospitalProfileProperties().buildProfiles();
        for (HospitalProfile profile : profiles.values()) {
            assertNull(profile.getTransform(), profile.getHospitalCode());
        }
    }

    @Test
    void transformOverrideAppliedAcrossXxx5ChannelsWithAgeDefault() {
        // xxx5 五码同配（同域必须同档）：各键落位、年龄换算缺省开、别院不受影响
        HospitalProfileProperties properties = new HospitalProfileProperties();
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        for (String code : java.util.Arrays.asList("xxx5", "xxx5_ct", "xxx5_dr", "xxx5_mri", "xxx5_pet")) {
            HospitalProfileProperties.Overrides override =
                    new HospitalProfileProperties.Overrides();
            override.setTransform(transform("C", "C", "936", "933"));
            map.put(code, override);
        }
        properties.setHospitals(map);

        Map<String, HospitalProfile> profiles = properties.buildProfiles();
        HospitalProfile.TransformSettings settings = profiles.get("xxx5").getTransform();
        assertEquals("C", settings.getPatientIdPrefix());
        assertEquals("C", settings.getAccessionPrefix());
        assertEquals("936", settings.getStudyUidSegment3());
        assertEquals("933", settings.getSeriesUidSegment3());
        assertTrue(settings.isPatientAgeNormalize(), "未显式配置回落开");
        assertNotNull(profiles.get("xxx5_dr").getTransform(), "通道拆码同配");
        assertNotNull(profiles.get("xxx5_pet").getTransform(), "PET 通道拆码同配");
        assertNull(profiles.get("xxx2").getTransform(), "别院不受影响");
    }

    @Test
    void transformPartialOrBlankConfigFailsStartup() {
        // 半配=患者号换了前缀而 UID 没换空间，同院两套口径混写比不变换更难察觉
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        xxx2.setTransform(transform("C", null, "936", "933"));
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);
        IllegalStateException missing = assertThrows(IllegalStateException.class,
                properties::buildProfiles);
        assertTrue(missing.getMessage().contains("accession-prefix"), missing.getMessage());

        HospitalProfileProperties.Overrides blank = new HospitalProfileProperties.Overrides();
        blank.setTransform(transform("  ", "C", "936", "933"));
        Map<String, HospitalProfileProperties.Overrides> blankMap = new LinkedHashMap<>();
        blankMap.put("xxx2", blank);
        HospitalProfileProperties blankProperties = new HospitalProfileProperties();
        blankProperties.setHospitals(blankMap);
        IllegalStateException whitespace = assertThrows(IllegalStateException.class,
                blankProperties::buildProfiles);
        assertTrue(whitespace.getMessage().contains("patient-id-prefix"), whitespace.getMessage());
    }

    @Test
    void transformSeg3ContainingDotFailsStartup() {
        // seg3 是 UID 第 3 段字面量而非前缀：含 '.' 会拼出错误形态的 UID
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx2 = new HospitalProfileProperties.Overrides();
        xxx2.setTransform(transform("C", "C", "1.936", "933"));
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", xxx2);
        properties.setHospitals(map);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                properties::buildProfiles);
        assertTrue(e.getMessage().contains("不得包含"), e.getMessage());
    }

    @Test
    void transformDomainInconsistencyFailsStartup() {
        // 同域（xxx5 四码共域）异档并存=同域两套 UID/前缀空间互相查不到，
        // 注册幂等链断裂——启动即拦
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides xxx5 = new HospitalProfileProperties.Overrides();
        xxx5.setTransform(transform("C", "C", "936", "933"));
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx5", xxx5);
        properties.setHospitals(map);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                properties::buildProfiles);
        assertTrue(e.getMessage().contains("transform 配置不一致"), e.getMessage());
    }

    @Test
    void transformOnLateChannelOnlyAlsoFailsStartup() {
        // 域门禁判"见过"必须 containsKey 而非 get()==null——未配档的域首码
        // 登记 null 值，拿 null 充当"未见过"会让"仅末/中通道配档"穿透门禁
        // （首码不配=域登记 null，末码 transform 顶上被当首个），异档照拦
        // 不到（20260924 外审 R3）
        for (String code : java.util.Arrays.asList("xxx5_mri", "xxx5_dr", "xxx5_ct")) {
            HospitalProfileProperties properties = new HospitalProfileProperties();
            HospitalProfileProperties.Overrides override =
                    new HospitalProfileProperties.Overrides();
            override.setTransform(transform("C", "C", "936", "933"));
            Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
            map.put(code, override);
            properties.setHospitals(map);
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    properties::buildProfiles);
            assertTrue(e.getMessage().contains("transform 配置不一致"),
                    code + ": " + e.getMessage());
        }
    }

    @Test
    void transformPatientAgeNormalizeFalseIsHonored() {
        HospitalProfileProperties.Overrides override =
                new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Transform t = transform("C", "C", "936", "933");
        t.setPatientAgeNormalize(false);
        override.setTransform(t);
        HospitalProfileProperties properties = new HospitalProfileProperties();
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx2", override);
        properties.setHospitals(map);

        assertFalse(properties.buildProfiles().get("xxx2")
                .getTransform().isPatientAgeNormalize());
    }
}
