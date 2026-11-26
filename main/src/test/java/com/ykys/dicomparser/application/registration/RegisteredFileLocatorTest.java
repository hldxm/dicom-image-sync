package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.hospital.DefaultHospitalAdapter;
import com.ykys.dicomparser.hospital.HospitalAdapter;
import com.ykys.dicomparser.hospital.HospitalAdapterRegistry;
import com.ykys.dicomparser.hospital.Xxx11HospitalAdapter;
import com.ykys.dicomparser.hospital.Xxx2HospitalAdapter;
import com.ykys.dicomparser.testsupport.TestProfiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 注册前文件定位器（代码设计 7.2 文件路径门禁）：锚段逆映射与可读性判定。
 * 重建必须与 DefaultHospitalAdapter.toDatabasePath 严格互逆——布局 B
 * （锚段在 finalRoot 之下）与布局 A（锚段在 finalRoot 路径内）都要还原出
 * 唯一的磁盘绝对路径。
 */
class RegisteredFileLocatorTest {

    @TempDir
    Path tempDir;

    private final RegisteredFileLocator locator = testLocator();

    @Test
    void locatesExistingReadableFile() throws IOException {
        Path file = tempDir.resolve("xxx2/2024/06/01/1.dcm");
        Files.createDirectories(file.getParent());
        Files.write(file, "dicom".getBytes(StandardCharsets.UTF_8));
        HospitalProfile profile = profileWithRoot(tempDir.toString());

        Path located = locator.locate(profile, record("xxx2/2024/06/01", "1.dcm"));
        assertNotNull(located);
        assertEquals(file, located);
        assertTrue(locator.isReadableFile(located));
    }

    @Test
    void missingFileIsNotReadable() {
        HospitalProfile profile = profileWithRoot(tempDir.toString());
        Path located = locator.locate(profile, record("xxx2/2024/06/01", "gone.dcm"));
        assertNotNull(located);
        assertFalse(locator.isReadableFile(located), "不存在/不可读文件必须挡下");
    }

    @Test
    void directoryIsNotReadableFile() throws IOException {
        Files.createDirectories(tempDir.resolve("xxx2/dir"));
        HospitalProfile profile = profileWithRoot(tempDir.toString());
        Path located = locator.locate(profile, record("xxx2", "dir"));
        assertTrue(Files.isDirectory(located));
        assertFalse(locator.isReadableFile(located), "目录不是可注册文件");
    }

    @Test
    void incompleteIdentityReturnsNull() {
        HospitalProfile profile = profileWithRoot(tempDir.toString());
        assertNull(locator.locate(profile, record(null, "1.dcm")), "documentPath 缺失");
        assertNull(locator.locate(profile, record("xxx2/x", null)), "documentName 缺失");
        assertNull(locator.locate(profile, record(" ", "1.dcm")), "空白路径");
        assertNull(locator.locate(TestProfiles.profile(), record("xxx2/x", "1.dcm")),
                "finalRoot 未配置");
        assertNull(locator.locate(profileWithRoot(""), record("xxx2/x", "1.dcm")));
    }

    @Test
    void leadingAndTrailingSlashesAreNormalized() throws IOException {
        Path file = tempDir.resolve("xxx2/2024/1.dcm");
        Files.createDirectories(file.getParent());
        Files.write(file, "dicom".getBytes(StandardCharsets.UTF_8));
        HospitalProfile profile = profileWithRoot(tempDir.toString());
        Path located = locator.locate(profile, record("/xxx2/2024/", "1.dcm"));
        assertEquals(file, located);
    }

    @Test
    void layoutAFinalRootContainingAnchorDoesNotDoubleSegments() throws IOException {
        // 回归（2026-08-26 本地全链路实测）：finalRoot 自含锚段（xxx3）时
        // document_path 从锚段首现处起算，重建若直接拼 finalRoot 会重复
        // 锚段前缀，文件永不可读、注册永远保持 2
        Path file = tempDir.resolve("xxx3/ImageData/xxx3-test/series-001/1.dcm");
        Files.createDirectories(file.getParent());
        Files.write(file, "dicom".getBytes(StandardCharsets.UTF_8));
        HospitalProfile profile = HospitalProfile.builder()
                .hospitalCode("xxx3")
                .domainId("dom")
                .finalRoot(tempDir.resolve("xxx3/ImageData").toString())
                .build();

        Path located = locator.locate(profile,
                record("xxx3/ImageData/xxx3-test/series-001", "1.dcm"));

        assertNotNull(located);
        assertEquals(file, located);
        assertTrue(locator.isReadableFile(located));
    }

    @Test
    void layoutAAnchorAtFinalRootStartKeepsPathRelative() {
        // finalRoot 以锚段开头（相对路径配置）：前缀为空，document_path 即全路径
        HospitalProfile profile = HospitalProfile.builder()
                .hospitalCode("xxx3")
                .domainId("dom")
                .finalRoot("xxx3/ImageData")
                .build();
        assertEquals(Paths.get("xxx3/ImageData/xxx3-test/1", "1.dcm"),
                locator.locate(profile, record("xxx3/ImageData/xxx3-test/1", "1.dcm")));
    }

    @Test
    void explicitAnchorConfigDrivesLayout() throws IOException {
        // Profile 显式锚段优先于医院 code（如医院11 共享根 "xxx11" 口径）
        Path file = tempDir.resolve("share/root/2024/1.dcm");
        Files.createDirectories(file.getParent());
        Files.write(file, "dicom".getBytes(StandardCharsets.UTF_8));
        HospitalProfile profile = HospitalProfile.builder()
                .hospitalCode("xxx3")
                .domainId("dom")
                .finalRoot(tempDir.resolve("share/root").toString())
                .databasePathAnchor("share")
                .build();

        assertEquals(file, locator.locate(profile, record("share/root/2024", "1.dcm")));
    }

    @Test
    void roundTripsWithDefaultHospitalAdapterOnBothLayouts() {
        // 写入（toDatabasePath）与重建（locate）互逆性钉子：两种布局下，
        // 最终绝对路径 → document_path → 重建必须还原同一路径。
        // 写入口径同 Image360RecordAssembler：document_path 锚定的是目录（getParent）
        HospitalAdapter adapter = new DefaultHospitalAdapter(new PathSafetyPolicy());
        // 检查根（v6=绝对规范化路径）与旧 DWD SERIESPATH 同形
        String seriesRoot = "/xxx3-test/series-001";
        com.ykys.dicomparser.domain.model.ParsedSeriesMetadata series =
                new com.ykys.dicomparser.domain.model.ParsedSeriesMetadata("1.9.1", "FTP");

        HospitalProfile layoutA = HospitalProfile.builder()
                .hospitalCode("xxx3")
                .domainId("dom")
                .finalRoot(tempDir.resolve("xxx3/ImageData").toString())
                .build();
        Path finalA = adapter.resolveFinalAbsolutePath(layoutA, seriesRoot, series, "LOCALTEST_001.dcm");
        assertEquals(finalA, locator.locate(layoutA,
                record(adapter.toDatabasePath(layoutA, finalA.getParent()), "LOCALTEST_001.dcm")));

        HospitalProfile layoutB = HospitalProfile.builder()
                .hospitalCode("xxx3")
                .domainId("dom")
                .finalRoot(tempDir.toString())
                .build();
        Path finalB = adapter.resolveFinalAbsolutePath(layoutB, seriesRoot, series, "LOCALTEST_001.dcm");
        assertEquals(finalB, locator.locate(layoutB,
                record(adapter.toDatabasePath(layoutB, finalB.getParent()), "LOCALTEST_001.dcm")));
    }

    @Test
    void indeterminableAnchorThrowsContractViolation() {
        // 锚段无法确定（缺医院 code 且未显式配置）＝部署契约错误，上抛而非静默
        HospitalProfile profile = HospitalProfile.builder()
                .domainId("dom")
                .finalRoot(tempDir.toString())
                .build();
        assertThrows(ContractViolationException.class,
                () -> locator.locate(profile, record("x/1", "1.dcm")));
    }

    @Test
    void oracleImageRoundTripsBothLayoutsEvenWhenFileIsMissing() {
        HospitalAdapter adapter = new DefaultHospitalAdapter(new PathSafetyPolicy());
        HospitalProfile layoutA = HospitalProfile.builder().hospitalCode("xxx3")
                .finalRoot(tempDir.resolve("xxx3/ImageData").toString()).storageId(141).build();
        Path fileA = tempDir.resolve("xxx3/ImageData/exam/1.dcm");
        assertFalse(Files.exists(fileA));
        assertEquals(fileA, locator.locateOracle(layoutA,
                oracleImage(adapter.toDatabasePath(layoutA, fileA.getParent()), "1.dcm", 141)));

        HospitalProfile layoutB = layoutA.toBuilder().finalRoot(tempDir.toString()).build();
        Path fileB = tempDir.resolve("xxx3/exam/2.dcm");
        assertEquals(fileB, locator.locateOracle(layoutB,
                oracleImage(adapter.toDatabasePath(layoutB, fileB.getParent()), "2.dcm", 141)));
        assertFalse(locator.isReadableFile(fileB), "缺文件仍须成功定位，交 FILE 核验报缺");
    }

    @Test
    void oracleImageSupportsRelativeRootAndConfiguredOrSharedAnchor() {
        HospitalProfile relative = HospitalProfile.builder().hospitalCode("xxx3")
                .finalRoot("xxx3/ImageData").storageId(141).build();
        assertEquals(Paths.get("xxx3/ImageData/exam/1.dcm").toAbsolutePath().normalize(),
                locator.locateOracle(relative, oracleImage("xxx3/ImageData/exam", "1.dcm", 141)));

        HospitalProfile configured = relative.toBuilder()
                .finalRoot(tempDir.resolve("share/root").toString()).databasePathAnchor("share").build();
        assertEquals(tempDir.resolve("share/root/exam/1.dcm"), locator.locateOracle(configured,
                oracleImage("share/root/exam", "1.dcm", 141)));

        HospitalProfile shared = HospitalProfile.builder().hospitalCode("xxx6")
                .finalRoot(tempDir.resolve("xxx11").toString()).storageId(141).build();
        assertEquals(tempDir.resolve("xxx11/exam/1.dcm"), locator.locateOracle(shared,
                oracleImage("xxx11/exam", "1.dcm", 141)));
    }

    @Test
    void oracleImageRequiresKnownMatchingStorage() {
        HospitalProfile profile = profileWithRoot(tempDir.toString()).toBuilder().storageId(141).build();
        assertNull(locator.locateOracle(profile, oracleImage("xxx2/exam", "1.dcm", 142)));
        assertNull(locator.locateOracle(profile, oracleImage("xxx2/exam", "1.dcm", null)));
        HospitalProfile unknownStorage = profile.toBuilder().storageId(null).build();
        assertNull(locator.locateOracle(unknownStorage, oracleImage("xxx2/exam", "1.dcm", 141)));
        assertNull(locator.locateOracle(unknownStorage, oracleImage("xxx2/exam", "1.dcm", null)),
                "两侧 null 不是已知的同一存储");
        assertNotNull(locator.locate(unknownStorage, record("xxx2/exam", "1.dcm")),
                "原 image360 定位不增加存储门禁");
    }

    @Test
    void oracleImageMissingIdentityOrUnresolvableRootIsUnverified() {
        HospitalProfile profile = profileWithRoot(tempDir.toString()).toBuilder().storageId(141).build();
        assertNull(locator.locateOracle(null, oracleImage("xxx2/exam", "1.dcm", 141)));
        assertNull(locator.locateOracle(profile, null));
        assertNull(locator.locateOracle(profile, oracleImage(null, "1.dcm", 141)));
        assertNull(locator.locateOracle(profile, oracleImage("xxx2/exam", null, 141)));
        assertNull(locator.locateOracle(profile, oracleImage("xxx2/exam", " ", 141)));
        assertNull(locator.locateOracle(profile.toBuilder().finalRoot(null).build(),
                oracleImage("xxx2/exam", "1.dcm", 141)));
        assertNull(locator.locateOracle(profile.toBuilder().hospitalCode(null).build(),
                oracleImage("xxx2/exam", "1.dcm", 141)));
    }

    @Test
    void oracleImageRejectsUnknownOrUnsafeDatabaseDirectories() {
        HospitalProfile profile = profileWithRoot(tempDir.toString()).toBuilder().storageId(141).build();
        for (String directory : new String[]{"data/xxx2/2026", "/old/storage/xxx2/exam",
                "D:/old/xxx2/exam", "//server/share/xxx2", "xxx2/../escape", "xxx2/\u0000bad"}) {
            assertNull(locator.locateOracle(profile, oracleImage(directory, "1.dcm", 141)),
                    "路径不能通过删任意前缀或跨根猜测修复");
        }
    }

    @Test
    void oracleImageRequiresSingleSegmentFileName() {
        HospitalProfile profile = profileWithRoot(tempDir.toString()).toBuilder().storageId(141).build();
        for (String name : new String[]{"nested/1.dcm", "nested\\1.dcm", "/1.dcm", "D:1.dcm", "..", "."}) {
            assertNull(locator.locateOracle(profile, oracleImage("xxx2/exam", name, 141)));
        }
    }

    @Test
    void oracleImageCannotBorrowRootForAnotherDirectory() {
        HospitalProfile profile = profileWithRoot(tempDir.resolve("xxx2/current").toString())
                .toBuilder().storageId(141).build();
        assertNull(locator.locateOracle(profile, oracleImage("xxx2/other", "1.dcm", 141)),
                "存储相同也不能越出可证明的 finalRoot 映射范围");
    }

    @Test
    void oracleImageNormalizesDatabaseSeparators() {
        HospitalProfile profile = profileWithRoot(tempDir.toString()).toBuilder().storageId(141).build();
        assertEquals(tempDir.resolve("xxx2/2024/1.dcm"), locator.locateOracle(profile,
                oracleImage("/xxx2\\2024\\", "1.dcm", 141)));
    }

    // ==================== 夹具 ====================

    private static Image oracleImage(String documentPath, String documentName, Integer storageId) {
        Image image = new Image();
        image.setDocumentPath(documentPath);
        image.setDocumentName(documentName);
        image.setStorageId(storageId);
        return image;
    }

    private static RegisteredFileLocator testLocator() {
        PathSafetyPolicy policy = new PathSafetyPolicy();
        return new RegisteredFileLocator(new HospitalAdapterRegistry(
                policy,
                new Xxx2HospitalAdapter(policy),
                new Xxx11HospitalAdapter(policy)));
    }

    private HospitalProfile profileWithRoot(String root) {
        return HospitalProfile.builder()
                .hospitalCode("xxx2")
                .domainId("1.3.6.1.4.1.10000.001.001.1.2")
                .finalRoot(root)
                .build();
    }

    private Image360Record record(String documentPath, String documentName) {
        return Image360Record.builder()
                .domainId("dom")
                .seriesInstanceUid("1.9.1")
                .sopInstanceUid("1.2.3")
                .documentPath(documentPath)
                .documentName(documentName)
                .build();
    }
}
