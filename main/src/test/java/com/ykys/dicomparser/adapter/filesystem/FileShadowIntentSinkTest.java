package com.ykys.dicomparser.adapter.filesystem;

import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.ShadowArtifactManifest;
import com.ykys.dicomparser.domain.model.ShadowIntentRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 影子制品（代码设计 5.7 / 待确认 #20）：互斥校验、脱敏、封印校验和、封印后拒绝追加 */
class FileShadowIntentSinkTest {

    @TempDir
    Path tempDir;

    @Test
    void rejectsRootOverlappingFinalRoot() {
        Path finalRoot = tempDir.resolve("final");
        assertThrows(ContractViolationException.class, () ->
                new FileShadowIntentSink(finalRoot.getParent(), "run-1",
                        finalRoots(finalRoot)));
        assertThrows(ContractViolationException.class, () ->
                new FileShadowIntentSink(finalRoot, "run-1",
                        finalRoots(finalRoot)));
    }

    @Test
    void appendsMaskedRecordsAndSealsWithManifestSha() throws IOException {
        Path shadowRoot = tempDir.resolve("shadow");
        FileShadowIntentSink sink = new FileShadowIntentSink(shadowRoot, "run-1",
                finalRoots(tempDir.resolve("final")));

        Map<String, Object> nested = new LinkedHashMap<String, Object>();
        nested.put("patientBirthDate", "2000-01-01");
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("documentPath", "/xxx3/st/1.dcm");
        payload.put("patientName", "张三");
        payload.put("patientId", "P123456");
        payload.put("nested", nested);
        sink.append(ShadowIntentRecord.builder()
                .type(ShadowIntentRecord.Type.IMAGE360_INTENT)
                .runId("run-1").traceId("dl-1").recordedAt(java.time.Instant.now())
                .domainId("dom").examPk(9).hospitalCode("xxx3")
                .payload(payload)
                .build());

        ShadowArtifactManifest manifest = sink.sealAndChecksum();
        assertEquals("run-1", manifest.getRunId());
        assertEquals(1, manifest.getRecordCount());

        Path artifact = shadowRoot.resolve("run-1").resolve("shadow-intent.jsonl");
        assertEquals(artifact, manifest.getArtifactPath());
        assertEquals(IntegrityDigest.sha256(artifact), manifest.getArtifactSha256());

        List<String> lines = Files.readAllLines(artifact, StandardCharsets.UTF_8);
        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("IMAGE360_INTENT"), line);
        assertTrue(line.contains("\"documentPath\":\"/xxx3/st/1.dcm\""), line);
        assertFalse(line.contains("张三"), "患者姓名必须脱敏: " + line);
        assertFalse(line.contains("P123456"), "患者ID必须脱敏: " + line);
        assertFalse(line.contains("2000-01-01"), "嵌套出生日期必须脱敏: " + line);
        assertTrue(line.contains("sha256:"), line);

        Path manifestFile = shadowRoot.resolve("run-1").resolve("manifest.sha256");
        String content = new String(Files.readAllBytes(manifestFile), StandardCharsets.UTF_8);
        assertEquals(manifest.getArtifactSha256() + "  shadow-intent.jsonl\n", content);

        sink.close();
    }

    @Test
    void sealedSinkRejectsFurtherAppends() throws IOException {
        FileShadowIntentSink sink = new FileShadowIntentSink(tempDir.resolve("shadow"), "run-2",
                finalRoots(tempDir.resolve("final")));
        sink.append(record("run-2"));
        sink.sealAndChecksum();
        assertThrows(ContractViolationException.class, () -> sink.append(record("run-2")));
        assertThrows(ContractViolationException.class, () -> sink.sealAndChecksum());
    }

    @Test
    void orderedFieldsPlaceIdentityBeforeFlattenedPayload() throws IOException {
        FileShadowIntentSink sink = new FileShadowIntentSink(tempDir.resolve("shadow"), "run-3",
                finalRoots(tempDir.resolve("final")));
        sink.append(record("run-3"));
        sink.sealAndChecksum();
        Path artifact = tempDir.resolve("shadow").resolve("run-3").resolve("shadow-intent.jsonl");
        String line = Files.readAllLines(artifact, StandardCharsets.UTF_8).get(0);
        // toOrderedMap 将 payload 展平进顶层：身份字段必须排在业务字段之前
        int typeAt = line.indexOf("\"type\"");
        int runAt = line.indexOf("\"runId\"");
        int payloadKeyAt = line.indexOf("\"k\"");
        assertTrue(typeAt >= 0 && runAt > typeAt && payloadKeyAt > runAt, line);
    }

    // ==================== 夹具 ====================

    private ShadowIntentRecord record(String runId) {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("k", "v");
        return ShadowIntentRecord.builder()
                .type(ShadowIntentRecord.Type.FILE_PUBLISH_PLAN)
                .runId(runId).traceId("dl-9").recordedAt(java.time.Instant.now())
                .domainId("dom").examPk(1).hospitalCode("xxx3")
                .payload(payload)
                .build();
    }

    private List<Path> finalRoots(Path... roots) {
        List<Path> out = new ArrayList<Path>();
        for (Path root : roots) {
            out.add(root);
        }
        return out;
    }
}
