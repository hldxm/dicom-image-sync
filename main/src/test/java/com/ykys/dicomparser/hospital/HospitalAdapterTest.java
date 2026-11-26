package com.ykys.dicomparser.hospital;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 医院适配器契约样本（代码设计 6.6 / 16.3：各医院路径映射契约）。
 * 语义逐一取自现网 DicomParseTaskV3Async：本地根 + SERIESPATH 拼接、
 * 医院2 image1/image2 剥段、医院11 锚段 "xxx11"、改名链 .pk/.PK/.dic→.dcm + 数字补 .dcm。
 */
class HospitalAdapterTest {

    private final PathSafetyPolicy pathSafetyPolicy = new PathSafetyPolicy();
    private final DefaultHospitalAdapter defaultAdapter = new DefaultHospitalAdapter(pathSafetyPolicy);
    private final Xxx2HospitalAdapter xxx2Adapter = new Xxx2HospitalAdapter(pathSafetyPolicy);
    private final Xxx11HospitalAdapter xxx11Adapter = new Xxx11HospitalAdapter(pathSafetyPolicy);

    private ParsedSeriesMetadata series(String uid) {
        return new ParsedSeriesMetadata(uid, "FTP");
    }

    private HospitalProfile profile(String code, String finalRoot) {
        return HospitalProfile.builder().hospitalCode(code).finalRoot(finalRoot).build();
    }

    // ==================== 最终绝对路径 ====================

    @Test
    void defaultFinalPathIsRootPlusSeriesPathPlusRelativeFile() {
        Path p = defaultAdapter.resolveFinalAbsolutePath(profile("xxx3", "/data/xxx3/ImageData"),
                "/st/1", series("u1"), "a.dcm");
        assertEquals(Paths.get("/data/xxx3/ImageData/st/1/a.dcm"), p);
    }

    @Test
    void nestedRelativeFileKeepsSubdirectories() {
        Path p = defaultAdapter.resolveFinalAbsolutePath(profile("xxx1", "/data/xxx1"),
                "/st/1", series("u1"), "sub/2/a.dcm");
        assertEquals(Paths.get("/data/xxx1/st/1/sub/2/a.dcm"), p);
    }

    @Test
    void missingFinalRootFailsLoudly() {
        assertThrows(ContractViolationException.class, () -> defaultAdapter.resolveFinalAbsolutePath(
                profile("xxx3", null), "/st", series("u1"), "a.dcm"));
    }

    @Test
    void xxx2StripsImageSegmentsFromLocalPathOnly() {
        Path p = xxx2Adapter.resolveFinalAbsolutePath(profile("xxx2", "/data/xxx2/image"),
                "/image1/20230901/st", series("u1"), "a.dcm");
        assertEquals(Paths.get("/data/xxx2/image/20230901/st/a.dcm"), p);

        Path p2 = xxx2Adapter.resolveFinalAbsolutePath(profile("xxx2", "/data/xxx2/image"),
                "/image2/20230920/st", series("u1"), "b.dcm");
        assertEquals(Paths.get("/data/xxx2/image/20230920/st/b.dcm"), p2);
    }

    // v6：远端序列根随 DWD 退场——检查目录（remoteStudyRoot）为唯一扫描基准，
    // 遍历防护在扫描层（PathSafetyPolicy）；Series 归属移至 SeriesCandidateIndex（6.3）。

    // ==================== 数据库路径 ====================

    @Test
    void databasePathStartsAtHospitalCodeAnchor() {
        Path finalPath = Paths.get("/data/xxx3/ImageData/st/1/a.dcm");
        assertEquals("xxx3/ImageData/st/1/a.dcm",
                defaultAdapter.toDatabasePath(profile("xxx3", "/data/xxx3/ImageData"), finalPath));
    }

    @Test
    void xxx11AnchorDefaultsToSharedSegmentNotHospitalCode() {
        // 现网：医院11 系三院共享 .../xxx11/ 根，document_path 从 "xxx11" 起截断
        Path finalPath = Paths.get("/data/xxx11/st/1/a.dcm");
        assertEquals("xxx11/st/1/a.dcm",
                xxx11Adapter.toDatabasePath(profile("xxx6", "/data/xxx11/"), finalPath));
    }

    @Test
    void anchorExplicitlyConfiguredWins() {
        Path finalPath = Paths.get("/data/custom/st/1/a.dcm");
        HospitalProfile custom = HospitalProfile.builder()
                .hospitalCode("xxx3").finalRoot("/data/custom")
                .databasePathAnchor("custom").build();
        assertEquals("custom/st/1/a.dcm", defaultAdapter.toDatabasePath(custom, finalPath));
    }

    @Test
    void missingAnchorIsContractViolation() {
        Path finalPath = Paths.get("/data/other/st/1/a.dcm");
        assertThrows(ContractViolationException.class,
                () -> defaultAdapter.toDatabasePath(profile("xxx3", "/data/other"), finalPath));
    }

    // ==================== 改名契约 ====================

    @Test
    void finalFileNameReplicatesLegacyRenameChain() {
        assertEquals("a.dcm", defaultAdapter.normalizeFinalFileName("a.dcm.pk",
                FileCategory.COMPRESSED_DICOM));
        assertEquals("b.dcm", defaultAdapter.normalizeFinalFileName("b.dic.PK",
                FileCategory.COMPRESSED_DICOM));
        assertEquals("c.dcm", defaultAdapter.normalizeFinalFileName("c.dic",
                FileCategory.COMPRESSED_DICOM));
        // 现网数字后缀：完整文件名补 ".dcm"（"12345.001" → "12345.001.dcm"）
        assertEquals("12345.001.dcm", defaultAdapter.normalizeFinalFileName("12345.001",
                FileCategory.DIGIT_SUFFIX_DICOM));
        assertEquals("w.jpg", defaultAdapter.normalizeFinalFileName("w.jpg",
                FileCategory.IMAGE_ATTACHMENT));
        assertEquals("readme.txt", defaultAdapter.normalizeFinalFileName("readme.txt",
                FileCategory.OTHER_CURRENT));
    }

    // ==================== 注册表路由 ====================

    @Test
    void registryRoutesKnownHospitalsAndDefaultsOthers() {
        HospitalAdapterRegistry registry = new HospitalAdapterRegistry(
                pathSafetyPolicy, xxx2Adapter, xxx11Adapter);
        assertEquals("xxx2", registry.forHospitalCode("xxx2").hospitalCode());
        assertEquals("xxx11", registry.forHospitalCode("xxx6").hospitalCode());
        assertEquals("xxx11", registry.forHospitalCode("xxx7").hospitalCode());
        assertEquals("xxx11", registry.forHospitalCode("xxx8").hospitalCode());
        assertEquals("default", registry.forHospitalCode("xxx3").hospitalCode());
        assertEquals("default", registry.forHospitalCode("anything").hospitalCode());
    }
}
