package com.ykys.dicomparser.domain.model;

import org.junit.jupiter.api.Test;

import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检查级 DICOM 头聚合语义（4.7 GENERALSTUDY 血缘，PR-V4）：
 * 首文件值建立、null 不覆盖（后续文件可补齐）、冲突按首见保留 WARN 观测
 * （2026-09-28 QUAR 裁决批旧链对齐，原拒绝任取整批回滚）。
 */
class ParsedStudyMetadataTest {

    private ParsedStudyMetadata study(String patientId, String name, String accession) {
        return new ParsedStudyMetadata(patientId, name, null, null, null, null, null,
                accession, null, null, null);
    }

    @Test
    void absorbKeepsFirstValueWhenLaterFileHasSameField() {
        ParsedStudyMetadata merged = study("P-1", "张三", "ACC-1")
                .absorb(study("P-1", "张三", "ACC-1"));
        assertEquals("P-1", merged.getPatientId());
        assertEquals("ACC-1", merged.getAccessionNumber());
    }

    @Test
    void absorbFillsNullFromLaterFile() {
        ParsedStudyMetadata merged = study("P-1", null, null)
                .absorb(study(null, "李四", "ACC-2"));
        assertEquals("P-1", merged.getPatientId(), "既有值不被 null 覆盖");
        assertEquals("李四", merged.getPatientName(), "缺失字段由后文件补齐");
        assertEquals("ACC-2", merged.getAccessionNumber());
    }

    @Test
    void absorbTreatsBlankStringAsMissing() {
        ParsedStudyMetadata merged = study("P-1", "张三", null)
                .absorb(study(null, "  ", "ACC-1"));
        assertEquals("张三", merged.getPatientName(), "空白串不覆盖（与 null 同语义）");
        assertEquals("ACC-1", merged.getAccessionNumber());
    }

    @Test
    void absorbKeepsFirstOnConflictingNonBlankValues() {
        // 2026-09-28 QUAR 裁决批旧链对齐：原拒绝任取抛 DataConflictException
        // 整批回滚——设备字段漂移（StudyTime 秒位乱码 368+PatientBirthDate/
        // Name 变体 2，xxx5 实测）复发不停，370 笔影像被挡在发布事务外零行
        // 落库；与 Series 级 2026-09-20 首见保留同款，冲突取首见值 WARN 观测
        assertEquals("P-1", study("P-1", null, null).absorb(study("P-2", null, null))
                .getPatientId(), "冲突首见保留：不任取也不整批回滚");
        assertEquals("张三", study(null, "张三", null).absorb(study(null, "李四", null))
                .getPatientName());
    }

    @Test
    void absorbComparesDatesByMillis() {
        Date d1 = new Date(1724800000000L);
        Date d2 = new Date(1724800000000L);
        Date other = new Date(1724900000000L);
        ParsedStudyMetadata withBirth = new ParsedStudyMetadata(
                null, null, d1, null, null, null, null, null, null, null, null);
        ParsedStudyMetadata sameBirth = new ParsedStudyMetadata(
                null, null, d2, null, null, null, null, null, null, null, null);
        ParsedStudyMetadata otherBirth = new ParsedStudyMetadata(
                null, null, other, null, null, null, null, null, null, null, null);

        assertEquals(d2, withBirth.absorb(sameBirth).getPatientBirthDate(),
                "毫秒相等即一致（Date.equals 按时间戳）");
        assertEquals(d1, withBirth.absorb(otherBirth).getPatientBirthDate(),
                "日期冲突同款首见保留（旧链对齐）");
    }

    @Test
    void absorbNullArgumentIsNoOp() {
        ParsedStudyMetadata original = study("P-1", "张三", null);
        assertEquals(original, original.absorb(null));
    }

    @Test
    void blankStudyProducesNoPayload() {
        assertTrue(study(null, null, null).isBlank(), "全空聚合不产生检查级载荷");
        assertTrue(new ParsedStudyMetadata(null, null, null, null, null, null, null,
                null, null, null, null).isBlank());
        assertFalse(study("P-1", null, null).isBlank());
        assertNull(study(null, null, null).getPatientId());
    }
}
