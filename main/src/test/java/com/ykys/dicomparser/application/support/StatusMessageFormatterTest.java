package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.ProcessingFailure;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import org.junit.jupiter.api.Test;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 状态消息口径（代码设计 9.2 / 13.1）：固定中文、简短、无换行、无患者信息与完整路径 */
class StatusMessageFormatterTest {

    private final StatusMessageFormatter formatter = new StatusMessageFormatter();

    @Test
    void countsEachFailureKindAndCarriesTraceId() {
        List<StagedFileResult> staged = new ArrayList<StagedFileResult>();
        staged.add(failed(ProcessingFailure.Kind.TRANSFER_FAILED));
        staged.add(failed(ProcessingFailure.Kind.TRANSFER_FAILED));
        staged.add(failed(ProcessingFailure.Kind.PARSE_FAILED));
        staged.add(failed(ProcessingFailure.Kind.ATTRIBUTION_CONFLICT));
        staged.add(failed(ProcessingFailure.Kind.BLANK_SOP_UID));
        staged.add(ok());

        String message = formatter.downloadFailure(staged, "dl-ab12-3");
        assertTrue(message.startsWith("下载失败："), message);
        assertTrue(message.contains("传输2"), message);
        assertTrue(message.contains("解析1"), message);
        assertTrue(message.contains("归属冲突1"), message);
        assertTrue(message.contains("UID为空1"), message);
        assertTrue(message.endsWith("dl-ab12-3"), message);
        assertFalse(message.contains("\n"));
        assertFalse(message.contains("\r"));
    }

    @Test
    void nullKindIsCountedAsInvalidWithoutCrash() {
        List<StagedFileResult> staged = new ArrayList<StagedFileResult>();
        staged.add(failed(null)); // 防御口径：kind 缺失按无效计
        String message = formatter.downloadFailure(staged, "dl-1-1");
        assertTrue(message.contains("无效"), message);
    }

    @Test
    void truncatesToHardLimitWithoutNewline() {
        List<StagedFileResult> staged = new ArrayList<StagedFileResult>();
        for (int i = 0; i < 30; i++) {
            staged.add(failed(ProcessingFailure.Kind.TRANSFER_FAILED));
        }
        String message = formatter.downloadFailure(staged, "dl-x");
        assertTrue(message.length() <= StatusMessageFormatter.MAX_LENGTH, message);
    }

    @Test
    void unexpectedMessageIsShortAndHasTraceId() {
        String message = formatter.unexpectedDownloadFailure("dl-ab-9");
        assertTrue(message.contains("dl-ab-9"));
        assertTrue(message.length() <= 40, message);
    }

    @Test
    void verificationNoteCarriesPrefixCountReportIdAndTraceId() {
        String note = formatter.verificationNote(
                "最终文件缺失或不可读 sop=…a1b2c3d4", 2, "ab12cd34", "trace-9");
        assertTrue(note.startsWith(StatusMessageFormatter.VERIFICATION_NOTE_PREFIX + "："), note);
        assertTrue(note.contains("最终文件缺失或不可读"), note);
        assertTrue(note.contains("共2项"), note);
        assertTrue(note.contains("reportId=ab12cd34"), note);
        assertTrue(note.contains("traceId=trace-9"), note);
    }

    @Test
    void verificationNoteOmitsTraceIdWhenAbsent() {
        String note = formatter.verificationNote("验证查询异常: RuntimeException", 1, "ff001122", null);
        assertTrue(note.startsWith(StatusMessageFormatter.VERIFICATION_NOTE_PREFIX + "："), note);
        assertTrue(note.contains("验证查询异常"), note);
        assertFalse(note.contains("traceId="), note);
    }

    @Test
    void verificationNoteTruncatesAndStripsNewline() {
        String longFact = new String(new char[300]).replace('\0', '事') + "\n";
        String note = formatter.verificationNote(longFact, 99, "ab12cd34", "trace-9");
        assertTrue(note.length() <= StatusMessageFormatter.MAX_LENGTH, note);
        assertFalse(note.contains("\n"));
        assertFalse(note.contains("\r"));
    }

    // ==================== 夹具 ====================

    private StagedFileResult failed(ProcessingFailure.Kind kind) {
        return new StagedFileResult(snapshot(), FileCategory.STANDARD_DICOM, false, false,
                null, null, 0L, null, null, null,
                new ProcessingFailure(kind, "detail"), null);
    }

    private StagedFileResult ok() {
        return new StagedFileResult(snapshot(), FileCategory.IMAGE_ATTACHMENT, true, true,
                Paths.get("ready"), Paths.get("final"), 1L, "sha", null, null, null,
                new com.ykys.dicomparser.domain.model.ParsedSeriesMetadata("1.9", "FTP"));
    }

    private RemoteFileSnapshot snapshot() {
        return new RemoteFileSnapshot(new RemoteFileKey("ftp", "a/1.dcm"),
                new TreeSet<String>(), "/a", 1L, null, null, false);
    }
}
