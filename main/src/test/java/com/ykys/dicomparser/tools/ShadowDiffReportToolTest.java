package com.ykys.dicomparser.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 影子差异报告工具（代码设计 5.7 / 16.5 / #20）：三类差异计数与展平格式兼容 */
class ShadowDiffReportToolTest {

    @TempDir
    Path tempDir;

    @Test
    void identicalRowsReportZeroDifferences() throws IOException {
        String legacy = "{"
                + "\"domainId\":\"dom\",\"seriesInstanceUid\":\"1.9.1\",\"sopInstanceUid\":\"1.2.7\","
                + "\"documentPath\":\"/st/1.dcm\",\"documentName\":\"1.dcm\","
                + "\"transportStatus\":1,\"parseStatus\":1,\"fileType\":\"dcm\","
                + "\"storageId\":141,\"ftpCode\":\"FTP\",\"sourceDocumentPath\":\"/st/1.dcm\"}";
        String shadow = "{"
                + "\"type\":\"IMAGE360_INTENT\",\"runId\":\"run-1\",\"traceId\":\"dl-1\","
                + "\"domainId\":\"dom\",\"examPk\":5,\"hospitalCode\":\"xxx2\","
                + "\"seriesInstanceUid\":\"1.9.1\",\"sopInstanceUid\":\"1.2.7\","
                + "\"documentPath\":\"/st/1.dcm\",\"documentName\":\"1.dcm\","
                + "\"transportStatus\":1,\"parseStatus\":1,\"fileType\":\"dcm\","
                + "\"storageId\":141,\"ftpCode\":\"FTP\",\"sourceDocumentPath\":\"/st/1.dcm\"}";
        assertEquals(0, ShadowDiffReportTool.report(
                file("legacy.jsonl", legacy), file("shadow.jsonl", shadow)));
    }

    @Test
    void threeDiffClassesAreAllCounted() throws IOException {
        String common = "\"domainId\":\"dom\",\"seriesInstanceUid\":\"%s\",\"sopInstanceUid\":\"%s\","
                + "\"documentPath\":\"/st/%s.dcm\",\"documentName\":\"%s.dcm\"";
        // 仅在旧
        String onlyLegacy = "{" + String.format(common, "1.9.1", "1.2.1", "1", "1")
                + ",\"transportStatus\":1}";
        // 仅在新（影子行，其他 type 的行必须被忽略）
        String ignoredType = "{\"type\":\"FILE_PUBLISH_PLAN\",\"domainId\":\"dom\","
                + "\"seriesInstanceUid\":\"1.9.9\",\"sopInstanceUid\":\"1.2.9\","
                + "\"documentPath\":\"/st/x\",\"documentName\":\"x\"}";
        String onlyShadow = "{\"type\":\"IMAGE360_INTENT\"," + String.format(
                common, "1.9.2", "1.2.2", "2", "2") + "}";
        // 同键字段不同：storageId 旧=141 新=null
        String sameKeyLegacy = "{" + String.format(common, "1.9.3", "1.2.3", "3", "3")
                + ",\"storageId\":141}";
        String sameKeyShadow = "{\"type\":\"IMAGE360_INTENT\"," + String.format(
                common, "1.9.3", "1.2.3", "3", "3") + "}";
        int differences = ShadowDiffReportTool.report(
                file("legacy.jsonl", onlyLegacy + "\n" + sameKeyLegacy),
                file("shadow.jsonl", ignoredType + "\n" + onlyShadow + "\n" + sameKeyShadow));
        assertEquals(3, differences); // 仅旧 1 + 仅新 1 + 同键字段不同 1
    }

    @Test
    void blankLinesAreSkipped() throws IOException {
        String legacy = "{\"domainId\":\"dom\",\"seriesInstanceUid\":\"1.9.1\","
                + "\"sopInstanceUid\":\"1.2.7\",\"documentPath\":\"/st/1.dcm\","
                + "\"documentName\":\"1.dcm\"}";
        String shadow = "{\"type\":\"IMAGE360_INTENT\",\"domainId\":\"dom\","
                + "\"seriesInstanceUid\":\"1.9.1\",\"sopInstanceUid\":\"1.2.7\","
                + "\"documentPath\":\"/st/1.dcm\",\"documentName\":\"1.dcm\"}";
        assertEquals(0, ShadowDiffReportTool.report(
                file("legacy.jsonl", "\n" + legacy + "\n\n"),
                file("shadow.jsonl", legacy.isEmpty() ? "" : shadow + "\n")));
    }

    // ==================== 夹具 ====================

    private Path file(String name, String content) throws IOException {
        Path path = tempDir.resolve(name);
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        return path;
    }
}
