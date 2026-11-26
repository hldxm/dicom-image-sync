package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Series 归属索引（代码设计 6.3，v6）：登记=同目录已解析内容（文件内实际
 * Series UID）；附件归属走确定性候选（唯一=该候选，多候选=最小 Series UID，
 * 2026-09-20 xxx5 切换提速批）；同 UID 的 ftpCode 不一致 = 数据冲突
 * （保持观察告警）；Series 级字段冲突按首见保留（WARN 观测，同批）。
 */
class SeriesCandidateIndexTest {

    @Test
    void sameUidSameFtpCodeIsIdempotent() {
        SeriesCandidateIndex index = new SeriesCandidateIndex();
        index.register(new ParsedSeriesMetadata("1.9.1", "FTP"));
        index.register(new ParsedSeriesMetadata("1.9.1", "FTP"));
        assertEquals(1, index.size());
    }

    @Test
    void sameUidDifferentFtpCodeIsDataConflict() {
        SeriesCandidateIndex index = new SeriesCandidateIndex();
        index.register(new ParsedSeriesMetadata("1.9.1", "FTP"));
        assertThrows(DataConflictException.class,
                () -> index.register(new ParsedSeriesMetadata("1.9.1", "FTP2")));
    }

    @Test
    void byUidAndAllUidsReflectRegisteredEntries() {
        SeriesCandidateIndex index = new SeriesCandidateIndex();
        index.register(new ParsedSeriesMetadata("1.9.1", "FTP"));
        index.register(new ParsedSeriesMetadata("1.9.0", "FTP"));
        assertTrue(index.byUid("1.9.1").isPresent());
        assertFalse(index.byUid("1.9.9").isPresent());
        assertEquals("[1.9.0, 1.9.1]", index.allUids().toString());
        assertEquals(2, index.asMap().size());
    }

    // ==================== 确定性归属（2026-09-20 xxx5 切换提速批）====================

    @Test
    void deterministicCandidateSingleIsThatCandidate() {
        SeriesCandidateIndex index = new SeriesCandidateIndex();
        index.register(new ParsedSeriesMetadata("1.9.1", "FTP"));
        assertEquals("1.9.1", index.deterministicCandidate().get().getSeriesInstanceUid());
    }

    @Test
    void deterministicCandidateMultiPicksLowestUid() {
        SeriesCandidateIndex index = new SeriesCandidateIndex();
        // 登记顺序故意逆序：确定性=TreeMap 首键（最小 UID），与登记顺序无关
        index.register(new ParsedSeriesMetadata("1.9.9", "FTP"));
        index.register(new ParsedSeriesMetadata("1.9.2", "FTP"));
        index.register(new ParsedSeriesMetadata("1.9.5", "FTP"));
        assertEquals("1.9.2", index.deterministicCandidate().get().getSeriesInstanceUid(),
                "多候选=最小 Series UID（同批跨重试稳定）");
    }

    @Test
    void deterministicCandidateEmptyIsEmpty() {
        assertFalse(new SeriesCandidateIndex().deterministicCandidate().isPresent());
    }

    // ==================== Series 级字段冲突首见保留（4.7，2026-09-20 xxx5 切换提速批）====================

    /** 15 参全字段构造：uid/ftpCode + 指定的 Series 级字段（其余 null） */
    private ParsedSeriesMetadata series(String uid, String modality, String seriesNumber,
                                        java.util.Date seriesDate, String laterality,
                                        String institution) {
        return new ParsedSeriesMetadata(uid, "FTP", modality, seriesNumber, seriesDate,
                null, null, null, null, null, null, null, laterality, null, institution);
    }

    @Test
    void sameUidConflictingSeriesLevelFieldKeepsFirstSeen() {
        SeriesCandidateIndex index = new SeriesCandidateIndex();
        index.register(series("1.9.1", "CT", "1", null, null, null));
        // 设备复用 Series UID 时字段漂移是常态：不再失败，首见保留（WARN 观测）
        index.register(series("1.9.1", "MR", "1", null, null, null));
        assertEquals(1, index.size());
        assertEquals("CT", index.byUid("1.9.1").get().getModality(), "首见保留：登记行不覆盖");

        index.register(series("1.9.2", "CT", "1", null, "L", null));
        index.register(series("1.9.2", "CT", "1", null, "R", null));
        assertEquals("L", index.byUid("1.9.2").get().getLaterality(),
                "laterality 双方非空且不同同样首见保留");
    }

    @Test
    void sameUidNullSeriesLevelFieldIsNotConflict() {
        SeriesCandidateIndex index = new SeriesCandidateIndex();
        index.register(series("1.9.1", "CT", null, null, null, null));
        index.register(series("1.9.1", null, "2", null, null, null));
        assertEquals(1, index.size(), "缺失不构成矛盾，双方非空且不同才走首见保留");
    }

    @Test
    void sameUidSeriesDateConflictKeepsFirstSeen() {
        SeriesCandidateIndex index = new SeriesCandidateIndex();
        index.register(series("1.9.1", "CT", "1",
                new java.util.Date(1724800000000L), null, null));
        index.register(series("1.9.1", "CT", "1",
                new java.util.Date(1724900000000L), null, null));
        assertEquals(1, index.size());
        assertEquals(1724800000000L, index.byUid("1.9.1").get().getSeriesDate().getTime(),
                "SeriesDate 毫秒值不同同样首见保留");
    }

    @Test
    void registerWithoutUidIsContractFailure() {
        SeriesCandidateIndex index = new SeriesCandidateIndex();
        assertThrows(DataConflictException.class,
                () -> index.register(new ParsedSeriesMetadata(" ", "FTP")));
    }
}
