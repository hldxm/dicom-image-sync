package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.hospital.HospitalAdapter;
import com.ykys.dicomparser.hospital.HospitalAdapterRegistry;
import org.springframework.stereotype.Component;

import java.util.Date;

/**
 * StagedFileResult → image360 现有契约行（代码设计 6.9 mapper.toExistingContract 落点）。
 * 字段口径逐一取自现网 DicomParseTaskV3Async：seriesInstanceUid/ftpCode 永远取归属行
 * （v6=同目录已解析内容 ParsedSeriesMetadata；一期为 DWD，627 行）、
 * documentPath = 锚段截断（664-670 行）、documentName = 遗留改名链
 * （656-658 行）、fileType = 改名后文件名末段（662 行）、receiveTime = 当前时间、
 * storageId = Profile 配置（96/631 行现网全局值 141）。
 * 成品行标志：transport=1；DICOM 三类与 jpg 附件 parse=1（638-651 行现网口径），
 * 其他现网文件 parse 留空。
 */
@Component
public class Image360RecordAssembler {

    private final HospitalAdapterRegistry adapterRegistry;

    public Image360RecordAssembler(HospitalAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    /** 成功批次行（6.9 发布事务用）：身份与元数据必须齐备，缺失即违约 */
    public Image360Record toSuccessRecord(StagedFileResult staged, HospitalProfile profile) {
        if (staged.getIntendedFinalPath() == null || staged.getAttributedSeries() == null) {
            throw new ContractViolationException(
                    "成功记录缺少最终路径或归属 Series，不得进入发布: " + staged.getSource().getKey());
        }
        Image360Record result = build(staged, profile, 1, successParseFlag(staged.getCategory()));
        com.ykys.dicomparser.domain.model.ImageIdentity identity = staged.getImageIdentity();
        if (identity != null) {
            result = result.toBuilder().seriesInstanceUid(identity.getRecordSeriesUid())
                    .sourceDocumentPath(identity.getSourceDocumentPath()).ftpCode(identity.getFtpCode())
                    .storageId(identity.getStorageId()).build();
        }
        return result;
    }

    /**
     * 下载失败行（6.9 独立边界）：transport=-1、parse 留空（现网 653 行口径，
     * 未执行解析不得写 parse_status）。身份不完整时返回 null——调用方只记日志，
     * 不制造匿名失败行。
     */
    public Image360Record toTransportFailureRecord(StagedFileResult staged,
                                                   HospitalProfile profile) {
        if (!hasBoundaryIdentity(staged)) {
            return null;
        }
        return build(staged, profile, -1, null);
    }

    /**
     * 解析失败行（6.9 独立边界）：transport=1、parse=-1（现网 1131/1209 行口径，
     * 只有实际开始解析后才允许写）。身份不完整返回 null，同上。
     */
    public Image360Record toParseFailureRecord(StagedFileResult staged, HospitalProfile profile) {
        if (!hasBoundaryIdentity(staged)) {
            return null;
        }
        return build(staged, profile, 1, -1);
    }

    private boolean hasBoundaryIdentity(StagedFileResult staged) {
        return staged.getAttributedSeries() != null
                && staged.getSource() != null
                && staged.getSource().getKey() != null
                && staged.getSource().getSeriesPath() != null
                && !staged.getSource().getSeriesPath().trim().isEmpty();
    }

    private Integer successParseFlag(FileCategory category) {
        // 638-651 行：DICOM 可解析类与 jpg 均写 parse=1；其他现网文件留空
        return category.isDicomParseable() || category == FileCategory.IMAGE_ATTACHMENT
                ? Integer.valueOf(1) : null;
    }

    private Image360Record build(StagedFileResult staged, HospitalProfile profile,
                                 int transportStatus, Integer parseStatus) {
        if (staged.getIntendedFinalPath() == null) {
            // 不变量钉子（P1-2）：产线构造点归属与最终路径同生同灭
            // （FileProcessingService 的 intendedFinalOrNull 与 attributed.orElse
            // 同一 Optional 派生），归属在而路径缺=构造方违约——宁可炸也不静默
            // 退化到远端路径推导（原降级链四个私有方法即此死分支，已删）
            throw new ContractViolationException(
                    "归属 Series 存在但最终路径缺失: " + staged.getSource().getKey());
        }
        ParsedSeriesMetadata series = staged.getAttributedSeries();
        HospitalAdapter adapter = adapterRegistry.forHospitalCode(profile.getHospitalCode());

        java.nio.file.Path finalAbs = staged.getIntendedFinalPath();
        String finalName = finalAbs.getFileName().toString();

        ParsedDicomMetadata dicom = staged.getDicom();
        boolean attachment = staged.getCategory() == FileCategory.IMAGE_ATTACHMENT;
        return Image360Record.builder()
                .domainId(profile.getDomainId())
                .seriesInstanceUid(attachmentSeriesUid(profile, series, attachment))
                .sopInstanceUid(dicom != null ? dicom.getSopInstanceUid() : null)
                .instanceNumber(dicom != null ? dicom.getInstanceNumber() : null)
                .patientOrientation(dicom != null ? dicom.getPatientOrientation() : null)
                .imageType(dicom != null ? dicom.getImageType() : null)
                .instanceCreationDate(dicom != null ? dicom.getInstanceCreationDate() : null)
                .instanceCreationTime(dicom != null ? dicom.getInstanceCreationTime() : null)
                .acquisitionNumber(dicom != null ? dicom.getAcquisitionNumber() : null)
                .acquisitionDate(dicom != null ? dicom.getAcquisitionDate() : null)
                .acquisitionTime(dicom != null ? dicom.getAcquisitionTime() : null)
                .imageComments(dicom != null ? dicom.getImageComments() : null)
                .storageId(profile.getStorageId())
                // 现网 628 行：document_path = localDir（目录，不含文件名），文件名单列
                .documentPath(adapter.toDatabasePath(profile, finalAbs.getParent()))
                .documentName(finalName)
                .imagePosition(dicom != null ? dicom.getImagePosition() : null)
                .receiveTime(new Date())
                .modality(dicom != null ? dicom.getModality() : null)
                .sopClassUid(dicom != null ? dicom.getSopClassUid() : null)
                .imageHeight(dicom != null ? dicom.getImageHeight() : null)
                .imageWidth(dicom != null ? dicom.getImageWidth() : null)
                .bitsAllocated(dicom != null ? dicom.getBitsAllocated() : null)
                .bitsStored(dicom != null ? dicom.getBitsStored() : null)
                .imageOrientation(dicom != null ? dicom.getImageOrientation() : null)
                .transportStatus(transportStatus)
                .parseStatus(parseStatus)
                .fileType(fileTypeOf(finalName))
                .sourceDocumentPath("/" + staged.getSource().getKey().getRemoteRelativePath())
                .ftpCode(series.getFtpCode())
                .build();
    }

    /**
     * 附件 series 落库字面（2026-09-29 族⑥代码批）：image360 是与旧链共享的
     * 现网行表，旧链对附件统一写变换字面空间（Series 第 3 段→段字面量，
     * DWD 归属写库前先变换）——本链附件行同口径写加工值（复用 Oracle
     * 写侧变换同一规则源，未配 transform 的院恒写真值、行为不变），与旧链
     * 同归属的行两侧字面天然重合。DICOM 行不在此列：sop 锚定真值、走既有
     * absorb/adoption 通道，series 恒写真值。台账（sync_series）仍存文件
     * 真值，不随本方法变换。
     */
    private String attachmentSeriesUid(HospitalProfile profile,
                                       ParsedSeriesMetadata series, boolean attachment) {
        if (!attachment) {
            return series.getSeriesInstanceUid();
        }
        OracleWriteTransform transform = OracleWriteTransform.from(profile);
        return transform == null
                ? series.getSeriesInstanceUid() : transform.applySeriesUid(series.getSeriesInstanceUid());
    }

    /** 现网 662 行：改名后文件名按最后一个 '.' 取段；无点取全名 */
    private String fileTypeOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(dot + 1);
    }
}
