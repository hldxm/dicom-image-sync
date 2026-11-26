package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.hospital.DefaultHospitalAdapter;
import com.ykys.dicomparser.hospital.HospitalAdapterRegistry;
import com.ykys.dicomparser.hospital.Xxx11HospitalAdapter;
import com.ykys.dicomparser.hospital.Xxx2HospitalAdapter;
import org.junit.jupiter.api.Test;

import java.nio.file.Paths;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * image360 契约行组装（代码设计 6.9 / 8.4）：字段口径逐一对照现网
 * DicomParseTaskV3Async 写入行为。
 */
class Image360RecordAssemblerTest {

    private final Image360RecordAssembler assembler = new Image360RecordAssembler(
            new HospitalAdapterRegistry(new PathSafetyPolicy(),
                    new Xxx2HospitalAdapter(new PathSafetyPolicy()),
                    new Xxx11HospitalAdapter(new PathSafetyPolicy())));

    private final HospitalProfile xxx3 = HospitalProfile.builder()
            .hospitalCode("xxx3").domainId("1.3.6.1.4.1.10000.001.001.1.3")
            .finalRoot("/data/xxx3/ImageData").storageId(141).build();

    private com.ykys.dicomparser.domain.model.ParsedSeriesMetadata series(String uid) {
        return new com.ykys.dicomparser.domain.model.ParsedSeriesMetadata(uid, "FTP");
    }

    private RemoteFileSnapshot source(String remoteRelativePath, String seriesPath) {
        return new RemoteFileSnapshot(
                new RemoteFileKey("ftp1", remoteRelativePath),
                new TreeSet<String>(java.util.Arrays.asList("1.9.1")),
                seriesPath, 1024L, null, null, false);
    }

    private ParsedDicomMetadata dicom(String sop) {
        return new ParsedDicomMetadata("1.2.3", "1.9.1", sop, "1.2.840.10008.5.1.4.1.1.7",
                7, "A\\P", "DERIVED\\PRIMARY", null, "010203", "1", null, "040506",
                "comment", "0\\0\\0", "OT", 8, 6, 8, 8, "1\\0\\0\\0\\1\\0", null);
    }

    private StagedFileResult staged(FileCategory category, String remoteRel, String finalName,
                                    ParsedDicomMetadata dicom) {
        return new StagedFileResult(
                source(remoteRel, "/st/20260101"), category, true,
                category.isDicomParseable(), null,
                finalName != null
                        ? Paths.get("/data/xxx3/ImageData/st/20260101", finalName)
                        : null,
                1024L, "abc", dicom, null, null, series("1.9.1"));
    }

    @Test
    void successDicomRecordMirrorsLegacyFieldMapping() {
        Image360Record r = assembler.toSuccessRecord(
                staged(FileCategory.STANDARD_DICOM, "st/20260101/a.dcm", "a.dcm",
                        dicom("1.2.826.0.1.3680043.9.3")),
                xxx3);

        assertEquals("1.3.6.1.4.1.10000.001.001.1.3", r.getDomainId());
        assertEquals("1.9.1", r.getSeriesInstanceUid(), "series 取归属判定结果（原 DWD 627 行口径，v6 已换血）");
        assertEquals("1.2.826.0.1.3680043.9.3", r.getSopInstanceUid());
        assertEquals(141, r.getStorageId());
        // document_path = 锚段起的目录（现网 628 行 localDir 口径，不含文件名）
        assertEquals("xxx3/ImageData/st/20260101", r.getDocumentPath());
        assertEquals("a.dcm", r.getDocumentName());
        assertEquals("/st/20260101/a.dcm", r.getSourceDocumentPath());
        assertEquals("dcm", r.getFileType());
        assertEquals(Integer.valueOf(1), r.getTransportStatus());
        assertEquals(Integer.valueOf(1), r.getParseStatus());
        assertEquals("OT", r.getModality());
        assertEquals(Integer.valueOf(8), r.getImageHeight());
        assertEquals(Integer.valueOf(7), r.getInstanceNumber());
    }

    @Test
    void jpgAttachmentGetsParseFlagOneLegacyStyle() {
        Image360Record r = assembler.toSuccessRecord(
                staged(FileCategory.IMAGE_ATTACHMENT, "st/20260101/w.jpg", "w.jpg", null),
                xxx3);
        assertEquals(Integer.valueOf(1), r.getTransportStatus());
        assertEquals(Integer.valueOf(1), r.getParseStatus(), "现网 645 行：JPG 仅下载也写 parse=1");
        assertNull(r.getSopInstanceUid());
        assertEquals("jpg", r.getFileType());
        assertEquals("1.9.1", r.getSeriesInstanceUid(), "未配变换的院附件 series 恒写真值");
    }

    @Test
    void attachmentSeriesUidTransformedForConfiguredHospital() {
        // 2026-09-29 族⑥：旧链 image360 附件行落写侧变换字面空间——本链附件
        // 行同口径写加工值（复用 Oracle 写侧变换同一规则源）；DICOM 行恒写真值
        HospitalProfile transformable = HospitalProfile.builder()
                .hospitalCode("xxx3").domainId("1.3.6.1.4.1.10000.001.001.1.3")
                .finalRoot("/data/xxx3/ImageData").storageId(141)
                .transform(HospitalProfile.TransformSettings.builder()
                        .patientIdPrefix("C").accessionPrefix("C")
                        .studyUidSegment3("936").seriesUidSegment3("933")
                        .build())
                .build();

        Image360Record jpg = assembler.toSuccessRecord(
                staged(FileCategory.IMAGE_ATTACHMENT, "st/20260101/w.jpg", "w.jpg", null),
                transformable);
        assertEquals("1.9.933", jpg.getSeriesInstanceUid(), "附件 series 写变换字面（段3→933）");

        Image360Record dicom = assembler.toSuccessRecord(
                staged(FileCategory.STANDARD_DICOM, "st/20260101/a.dcm", "a.dcm",
                        dicom("1.2.826.0.1.3680043.9.3")),
                transformable);
        assertEquals("1.9.1", dicom.getSeriesInstanceUid(), "DICOM 行不套附件变换");
    }

    @Test
    void otherCurrentFileLeavesParseFlagBlank() {
        Image360Record r = assembler.toSuccessRecord(
                staged(FileCategory.OTHER_CURRENT, "st/20260101/readme.txt", "readme.txt", null),
                xxx3);
        assertEquals(Integer.valueOf(1), r.getTransportStatus());
        assertNull(r.getParseStatus(), "现网 649-651 行：未知类型 parse 留空");
        assertEquals("txt", r.getFileType());
    }

    @Test
    void transportFailureRecordKeepsRenamedNameWithoutDigitAppend() {
        // 改名链（.pk/.dic→.dcm）由 FileProcessingService.intendedFinal 在路径
        // 推导时完成并随 intendedFinalPath 传入，失败行原样使用——补数字后缀
        // .dcm 只在解析成功路径（1011 行）
        StagedFileResult failedPk = new StagedFileResult(
                source("st/20260101/a.dcm.pk", "/st/20260101"),
                FileCategory.COMPRESSED_DICOM, false, false, null,
                Paths.get("/data/xxx3/ImageData/st/20260101/a.dcm"),
                0L, null, null, null, null, series("1.9.1"));
        Image360Record r = assembler.toTransportFailureRecord(failedPk, xxx3);
        assertEquals(Integer.valueOf(-1), r.getTransportStatus());
        assertNull(r.getParseStatus(), "未执行解析不得写 parse_status（6.9）");
        assertEquals("a.dcm", r.getDocumentName(), "改名链结果原样（656-658 行）");
        assertEquals("dcm", r.getFileType());
        assertEquals("xxx3/ImageData/st/20260101", r.getDocumentPath(), "目录口径（628 行）");

        StagedFileResult failedDigit = new StagedFileResult(
                source("st/20260101/12345.001", "/st/20260101"),
                FileCategory.DIGIT_SUFFIX_DICOM, false, false, null,
                Paths.get("/data/xxx3/ImageData/st/20260101/12345.001"),
                0L, null, null, null, null, series("1.9.1"));
        Image360Record rd = assembler.toTransportFailureRecord(failedDigit, xxx3);
        assertEquals("12345.001", rd.getDocumentName(),
                "补 .dcm 只在解析成功路径（1011 行），失败行不追加");
    }

    @Test
    void parseFailureRecordWritesOneAndMinusOne() {
        StagedFileResult failed = new StagedFileResult(
                source("st/20260101/a.dcm", "/st/20260101"),
                FileCategory.STANDARD_DICOM, true, false, null,
                Paths.get("/data/xxx3/ImageData/st/20260101/a.dcm"),
                1024L, "abc", null, null, null, series("1.9.1"));
        Image360Record r = assembler.toParseFailureRecord(failed, xxx3);
        assertEquals(Integer.valueOf(1), r.getTransportStatus());
        assertEquals(Integer.valueOf(-1), r.getParseStatus());
    }

    @Test
    void attributedSeriesWithoutFinalPathIsContractViolation() {
        // P1-2 不变量钉子：产线构造点归属与最终路径同生同灭——
        // 归属在而路径缺=构造方违约，宁可炸也不静默退化远端路径推导
        // （原降级链四个私有方法即该死分支，已删）
        StagedFileResult broken = new StagedFileResult(
                source("st/20260101/a.dcm", "/st/20260101"),
                FileCategory.STANDARD_DICOM, true, false, null, null,
                1024L, "abc", null, null, null, series("1.9.1"));
        assertThrows(ContractViolationException.class,
                () -> assembler.toSuccessRecord(broken, xxx3));
        assertThrows(ContractViolationException.class,
                () -> assembler.toTransportFailureRecord(broken, xxx3));
        assertThrows(ContractViolationException.class,
                () -> assembler.toParseFailureRecord(broken, xxx3));
    }

    @Test
    void boundaryIdentityIncompleteReturnsNullButSuccessRecordFails() {
        StagedFileResult noSeries = new StagedFileResult(
                source("st/20260101/a.dcm", "/st/20260101"),
                FileCategory.STANDARD_DICOM, true, false, null,
                Paths.get("/data/xxx3/ImageData/st/20260101/a.dcm"),
                1024L, "abc", dicom("1.2.826.0.1.3680043.9.3"), null, null, null);
        assertNull(assembler.toTransportFailureRecord(noSeries, xxx3),
                "缺归属 Series：不制造匿名失败行（6.9）");
        assertNull(assembler.toParseFailureRecord(noSeries, xxx3));
        assertThrows(ContractViolationException.class,
                () -> assembler.toSuccessRecord(noSeries, xxx3),
                "成功记录身份缺失即违约，不得静默");
    }
}
