package com.ykys.dicomparser.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 启动契约校验器（代码设计 10.4 / 11.3 / 16.5）：角色门禁、影子根、所有权清单 */
class StartupContractValidatorTest {

    @TempDir
    Path tempDir;

    private RoleOwnershipProperties roleOwnership;
    private SyncFilesystemProperties filesystemProperties;
    private SyncShadowProperties shadowProperties;
    private HospitalProfileProperties profileProperties;

    @BeforeEach
    void setUp() {
        roleOwnership = new RoleOwnershipProperties();
        filesystemProperties = new SyncFilesystemProperties();
        shadowProperties = new SyncShadowProperties();
        profileProperties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setFinalRoot(tempDir.resolve("final").toString());
        profileProperties.getHospitals().put("xxx2", overrides);
    }

    @Test
    void allRolesOffPassesQuietly() {
        validator(false, "").afterSingletonsInstantiated(); // 不抛即通过
    }

    @Test
    void activeDownloadWithoutFrozenStrategyFails() {
        roleOwnership.getDownload().setEnabled(true); // ACTIVE
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> validator(false, "").afterSingletonsInstantiated());
        assertTrue(e.getMessage().contains("no-replace"), e.getMessage());
    }

    @Test
    void activeDownloadWithHardLinkStrategyPassesInDev() {
        roleOwnership.getDownload().setEnabled(true);
        filesystemProperties.getNoReplace().setStrategy("hard-link");
        assertDoesNotThrow(() -> validator(false, "").afterSingletonsInstantiated());
    }

    @Test
    void shadowDownloadWithoutRootFails() {
        roleOwnership.getDownload().setEnabled(true);
        roleOwnership.getDownload().setMode("SHADOW");
        filesystemProperties.getNoReplace().setStrategy("hard-link");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> validator(false, "").afterSingletonsInstantiated());
        assertTrue(e.getMessage().contains("sync.shadow.root"), e.getMessage());
    }

    @Test
    void shadowDownloadWithRootPasses() {
        roleOwnership.getDownload().setEnabled(true);
        roleOwnership.getDownload().setMode("SHADOW");
        filesystemProperties.getNoReplace().setStrategy("hard-link");
        shadowProperties.setRoot(tempDir.resolve("shadow").toString());
        assertDoesNotThrow(() -> validator(false, "").afterSingletonsInstantiated());
    }

    @Test
    void shadowRegistrationIsInvalid() {
        roleOwnership.getRegistration().setEnabled(true);
        roleOwnership.getRegistration().setMode("SHADOW");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> validator(false, "").afterSingletonsInstantiated());
        assertTrue(e.getMessage().contains("注册角色不支持影子"), e.getMessage());
    }

    @Test
    void productionFileRootWithoutAllowanceFails() {
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setFinalRoot("/users/xxx/data/final"); // 生产存储指纹
        profileProperties.getHospitals().put("xxx2", overrides);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> validator(false, "").afterSingletonsInstantiated());
        assertTrue(e.getMessage().contains("生产存储"), e.getMessage());
    }

    @Test
    void productionWriteRoleWithoutManifestFails() {
        roleOwnership.getDownload().setEnabled(true);
        filesystemProperties.getNoReplace().setStrategy("hard-link");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> validator(true, "").afterSingletonsInstantiated());
        assertTrue(e.getMessage().contains("ownership-manifest"), e.getMessage());
    }

    @Test
    void productionWriteRoleWithOverlappingWritersFails() throws IOException {
        roleOwnership.getDownload().setEnabled(true);
        filesystemProperties.getNoReplace().setStrategy("hard-link");
        Path manifest = tempDir.resolve("ownership.properties");
        Files.write(manifest, (
                "new-download=dicom-image-sync-v2\n"
                        + "legacy-download=dicom-image-sync-v2,legacy-jar\n").getBytes(
                StandardCharsets.UTF_8));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> validator(true, manifest.toString()).afterSingletonsInstantiated());
        assertTrue(e.getMessage().contains("重叠"), e.getMessage());
    }

    @Test
    void manifestChannelCodeOverlappingParentHospitalFails() throws IOException {
        // 医院码重叠按医院本体归并判定（20260918 审核 R1）：legacy=xxx5、
        // new=xxx5_ct 字符串不等但同院同域=同一写者，必须判重叠拒启
        roleOwnership.getRegistration().setEnabled(true);
        roleOwnership.getRegistration().getHospitals().add("xxx5_ct");
        HospitalProfileProperties.Overrides xxx5Ct =
                new HospitalProfileProperties.Overrides();
        xxx5Ct.setFinalRoot(tempDir.resolve("final").toString());
        xxx5Ct.setOracleHospitalId("0");
        profileProperties.getHospitals().put("xxx5_ct", xxx5Ct);
        Path manifest = tempDir.resolve("ownership.properties");
        Files.write(manifest, (
                "new-registration=xxx5_ct\n"
                        + "legacy-registration=xxx5\n").getBytes(
                StandardCharsets.UTF_8));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> validator(true, manifest.toString()).afterSingletonsInstantiated());
        assertTrue(e.getMessage().contains("重叠"), e.getMessage());
    }

    @Test
    void productionWriteRoleWithDisjointManifestPasses() throws IOException {
        roleOwnership.getDownload().setEnabled(true);
        roleOwnership.getRegistration().setEnabled(true);
        roleOwnership.getRegistration().getHospitals().add("xxx2");
        HospitalProfileProperties.Overrides strategyConfigured =
                new HospitalProfileProperties.Overrides();
        strategyConfigured.setFinalRoot(tempDir.resolve("final").toString());
        strategyConfigured.setOracleHospitalId("5");
        profileProperties.getHospitals().put("xxx2", strategyConfigured);
        filesystemProperties.getNoReplace().setStrategy("hard-link");
        Path manifest = tempDir.resolve("ownership.properties");
        Files.write(manifest, (
                "new-download=dicom-image-sync-v2\n"
                        + "legacy-download=legacy-jar\n"
                        + "new-registration=dicom-image-sync-v2\n"
                        + "legacy-registration=\n").getBytes(StandardCharsets.UTF_8));
        assertDoesNotThrow(() -> validator(true, manifest.toString())
                .afterSingletonsInstantiated());
    }

    @Test
    void registrationWithoutOracleHospitalIdFails() {
        roleOwnership.getRegistration().setEnabled(true);
        roleOwnership.getRegistration().getHospitals().add("xxx2");
        // setUp 的 xxx2 覆盖项未配置 oracle-hospital-id
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> validator(false, "").afterSingletonsInstantiated());
        assertTrue(e.getMessage().contains("oracle-hospital-id"), e.getMessage());
    }

    @Test
    void registrationWithOracleHospitalIdPassesInDev() {
        roleOwnership.getRegistration().setEnabled(true);
        roleOwnership.getRegistration().getHospitals().add("xxx2");
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setFinalRoot(tempDir.resolve("final").toString());
        overrides.setOracleHospitalId("5");
        profileProperties.getHospitals().put("xxx2", overrides);
        assertDoesNotThrow(() -> validator(false, "").afterSingletonsInstantiated());
    }

    @Test
    void registrationWithExplicitlyBlankOracleHospitalIdPasses() {
        roleOwnership.getRegistration().setEnabled(true);
        roleOwnership.getRegistration().getHospitals().add("xxx2");
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        overrides.setFinalRoot(tempDir.resolve("final").toString());
        overrides.setOracleHospitalId(" ");
        profileProperties.getHospitals().put("xxx2", overrides);
        assertDoesNotThrow(() -> validator(false, "").afterSingletonsInstantiated());
    }

    @Test
    void registrationIdGateOnlyChecksCoveredHospitals() {
        roleOwnership.getRegistration().setEnabled(true);
        roleOwnership.getRegistration().getHospitals().add("xxx3"); // 只覆盖 xxx3
        HospitalProfileProperties.Overrides xxx3 =
                new HospitalProfileProperties.Overrides();
        xxx3.setFinalRoot(tempDir.resolve("final").toString());
        xxx3.setOracleHospitalId("3");
        profileProperties.getHospitals().put("xxx3", xxx3);
        // xxx2 未被角色覆盖：其未配置院内码不构成违规
        assertDoesNotThrow(() -> validator(false, "").afterSingletonsInstantiated());
    }

    // ==================== 夹具 ====================
    private StartupContractValidator validator(boolean allowProduction, String manifestPath) {
        return new StartupContractValidator(roleOwnership, filesystemProperties,
                shadowProperties, profileProperties, allowProduction, manifestPath);
    }
}
