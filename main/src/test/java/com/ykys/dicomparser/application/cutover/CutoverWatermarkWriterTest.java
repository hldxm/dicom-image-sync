package com.ykys.dicomparser.application.cutover;

import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncCutoverProperties;
import com.ykys.dicomparser.domain.model.ScanCursor;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.entity.Study;
import com.ykys.dicomparser.port.OracleRegistrationRepository;
import com.ykys.dicomparser.port.ScanCursorRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import com.ykys.dicomparser.port.SyncJobRepository.JobAnchor;
import com.ykys.dicomparser.port.SyncJobRepository.StateCountSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 切换水印一次性工具（代码设计 10.4 / 18.8，v6 台账口径 PR-V5）：
 * 旧注册集合 ∩ 新注册覆盖非空拒绝生成（双写者防护）；逐院落 JSON+sha256
 * 附件（台账锚点/14 态截面/扫描水位）；REGISTERING 在途核对 7 天回看、
 * 100 上限、Oracle 已提交计 committedButRegistering 并留样本。
 */
class CutoverWatermarkWriterTest {

    private static final String STUDY_UID = "1.2.840.113619.2.55.3.2831183777.781.1692954357.999";

    @TempDir
    Path tempDir;

    private SyncCutoverProperties cutoverProperties;
    private RoleOwnershipProperties roleOwnership;
    private HospitalProfileProperties profileProperties;
    private SyncJobRepository jobRepository;
    private OracleRegistrationRepository oracleRepository;
    private ScanCursorRepository scanCursorRepository;
    private MockEnvironment environment;
    private CutoverWatermarkWriter writer;

    @BeforeEach
    void setUp() {
        cutoverProperties = new SyncCutoverProperties();
        cutoverProperties.getWatermark().setOutputDir(tempDir.toString());
        cutoverProperties.getWatermark().getHospitals().add("xxx2"); // 单院控制面
        roleOwnership = new RoleOwnershipProperties();
        roleOwnership.getDownload().setEnabled(true);
        roleOwnership.getRegistration().setEnabled(true);
        roleOwnership.getRegistration().getHospitals().add("xxx2");
        profileProperties = new HospitalProfileProperties();
        jobRepository = Mockito.mock(SyncJobRepository.class);
        oracleRepository = Mockito.mock(OracleRegistrationRepository.class);
        scanCursorRepository = Mockito.mock(ScanCursorRepository.class);
        environment = new MockEnvironment();
        environment.setProperty("sync.verification.enabled", "true");
        environment.setProperty("sync.roles.registration.enabled", "true");
        writer = new CutoverWatermarkWriter(cutoverProperties, profileProperties,
                roleOwnership, jobRepository, oracleRepository, scanCursorRepository,
                environment);

        when(jobRepository.selectMaxAnchor(anyString()))
                .thenReturn(new JobAnchor(5L, LocalDateTime.of(2026, 8, 29, 10, 0)));
        when(jobRepository.selectStateCounts(anyString())).thenReturn(Arrays.asList(
                new StateCountSnapshot("REGISTERED", 4L, LocalDateTime.of(2026, 8, 28, 8, 0)),
                new StateCountSnapshot("TRANSFERRING", 1L, LocalDateTime.of(2026, 8, 29, 9, 0))));
        when(jobRepository.selectRegisteringForReconciliation(anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(Collections.<SyncJob>emptyList());
        when(scanCursorRepository.findByHospital(anyString()))
                .thenReturn(java.util.Optional.of(cursor()));
    }

    @Test
    void legacyRegistrationOverlapRefusesGeneration() {
        cutoverProperties.getWatermark().getLegacyRegistrationHospitals().add("XXX2"); // 大小写不敏感

        assertThrows(IllegalStateException.class, () -> writer.writeAll());

        verify(jobRepository, Mockito.never()).selectMaxAnchor(anyString());
        assertTrue(listJsonFiles().isEmpty(), "拒绝时不得产生任何部分可信附件");
    }

    @Test
    void channelCodeCoverageOverlappingParentHospitalRefuses() {
        // 医院级归并（20260918 审核 R1）：旧集合 xxx5、新覆盖仅 xxx5_ct——
        // 字符串不交集但同院同域，仍是双写者，拒绝生成
        cutoverProperties.getWatermark().getLegacyRegistrationHospitals().add("xxx5");
        roleOwnership.getRegistration().getHospitals().add("xxx5_ct");

        assertThrows(IllegalStateException.class, () -> writer.writeAll());

        verify(jobRepository, Mockito.never()).selectMaxAnchor(anyString());
    }

    @Test
    void unknownHospitalInTargetListRefuses() {
        cutoverProperties.getWatermark().getHospitals().add("no-such-hospital");

        assertThrows(IllegalStateException.class, () -> writer.writeAll());
    }

    @Test
    void writesLedgerSectionWithSha256Artifact() throws Exception {
        int written = writer.writeAll();

        assertEquals(1, written);
        List<Path> jsons = listJsonFiles();
        assertEquals(1, jsons.size(), "单院清单只落一个附件");
        Path json = jsons.get(0);
        assertEquals("xxx2-cutover-watermark.json", json.getFileName().toString());
        String content = new String(Files.readAllBytes(json), StandardCharsets.UTF_8);
        // fastjson 1.2.83 PrettyFormat：冒号后无空格、数组多行（断言按此钉住）
        assertTrue(content.contains("\"artifactVersion\":\"2\""), content);
        assertTrue(content.contains("\"maxJobId\":5"), content);
        assertTrue(content.contains("\"maxRegisteredAt\":\"2026-08-29T10:00:00\""), content);
        assertTrue(content.contains("\"watermarkPath\":\"incoming/pacs/st-z\""), content);
        assertTrue(content.contains("\"watermarkMtime\":\"2026-08-29T09:30:00\""), content);
        assertTrue(content.contains("\"REGISTERED\""), content);
        assertTrue(content.contains("\"downloadInFlight\""), content);
        assertTrue(content.contains("\"registrationInFlight\""), content);

        Path sha = tempDir.resolve(json.getFileName() + ".sha256");
        assertTrue(Files.exists(sha), "必须有同名 .sha256 校验文件");
        String shaLine = new String(Files.readAllBytes(sha), StandardCharsets.UTF_8).trim();
        assertTrue(shaLine.startsWith(sha256Of(json)), "校验和必须与 JSON 字节一致");
        assertTrue(shaLine.endsWith("xxx2-cutover-watermark.json"));
    }

    @Test
    void committedButRegisteringCountedWithSamplesAndLookbackFilter() {
        SyncJob stale = registeringJob(90L, LocalDateTime.now().minusDays(9)); // 超回看窗，跳过
        SyncJob recent = registeringJob(91L, LocalDateTime.now().minusDays(1), STUDY_UID);
        SyncJob recentClean = registeringJob(92L, LocalDateTime.now().minusDays(1),
                STUDY_UID + ".1"); // Oracle 无行（Mockito 缺省空集）= 未提交
        when(jobRepository.selectRegisteringForReconciliation(anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(Arrays.asList(stale, recent, recentClean));
        when(oracleRepository.findStudiesByInstanceUid(STUDY_UID))
                .thenReturn(Collections.singletonList(new Study()));

        writer.writeAll();

        // 3 行入样本、9 天老旧行不算、1 行 Oracle 已提交
        String content = readArtifact();
        assertTrue(content.contains("\"checkedJobs\":3"), content);
        assertTrue(content.contains("\"committedButRegistering\":1"), content);
        assertTrue(content.matches("(?s).*committedJobIdSamples\":\\[\\s*91\\s*\\].*"),
                "样本应含 91 而非 90: " + content);
        assertTrue(!content.matches("(?s).*committedJobIdSamples\":\\[\\s*90\\s*[,\\]].*"));
    }

    @Test
    void reconciliationQueryFailureSkipsSingleJobOnly() {
        when(jobRepository.selectRegisteringForReconciliation(anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(Collections.singletonList(registeringJob(93L, LocalDateTime.now().minusDays(1))));
        when(oracleRepository.findStudiesByInstanceUid(anyString()))
                .thenThrow(new RuntimeException("oracle 抖动"));

        writer.writeAll();

        String content = readArtifact();
        assertTrue(content.contains("\"checkedJobs\":1"), content);
        assertTrue(content.contains("\"committedButRegistering\":0"), content);
    }

    // ==================== 夹具 ====================

    private static ScanCursor cursor() {
        ScanCursor cursor = new ScanCursor();
        cursor.setHospitalCode("xxx2");
        cursor.setScanMode("INCREMENTAL");
        cursor.setWatermarkPath("incoming/pacs/st-z");
        cursor.setWatermarkMtime(LocalDateTime.of(2026, 8, 29, 9, 30));
        return cursor;
    }

    private static SyncJob registeringJob(long id, LocalDateTime firstSeenAt) {
        return registeringJob(id, firstSeenAt, STUDY_UID);
    }

    private static SyncJob registeringJob(long id, LocalDateTime firstSeenAt, String studyUid) {
        SyncJob job = new SyncJob();
        job.setId(id);
        job.setHospitalCode("xxx2");
        job.setRemoteStudyRoot("incoming/pacs/st-" + id);
        job.setState("REGISTERING");
        job.setStudyInstanceUid(studyUid);
        job.setFirstSeenAt(firstSeenAt);
        return job;
    }

    private List<Path> listJsonFiles() {
        List<Path> files = new java.util.ArrayList<Path>();
        try (java.util.stream.Stream<Path> stream = Files.list(tempDir)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                if (path.getFileName().toString().endsWith(".json")) {
                    files.add(path);
                }
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return files;
    }

    private String readArtifact() {
        try {
            return new String(Files.readAllBytes(
                    tempDir.resolve("xxx2-cutover-watermark.json")), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private String sha256Of(Path file) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest(Files.readAllBytes(file))) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
