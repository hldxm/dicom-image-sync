package com.ykys.dicomparser.domain.model;

import lombok.Builder;
import lombok.Value;

import java.util.Date;

/**
 * image360 现有契约行（代码设计 5.5 / 8.4）：字段与现网 insert 列一一对应
 * （DicomParseTaskV3Async 写入口径，29 列），不新增、不改名。
 * seriesInstanceUid 永远来自 DWD Series（现网语义：医院4等医院文件 UID ≠ DWD UID）。
 */
@Value
@Builder(toBuilder = true)
public class Image360Record {

    String domainId;
    String seriesInstanceUid;
    String sopInstanceUid;
    Integer instanceNumber;
    String patientOrientation;
    String imageType;
    Date instanceCreationDate;
    String instanceCreationTime;
    String acquisitionNumber;
    Date acquisitionDate;
    String acquisitionTime;
    String imageComments;
    Integer storageId;
    String documentPath;
    String documentName;
    String imagePosition;
    Date receiveTime;
    String modality;
    String sopClassUid;
    Integer imageHeight;
    Integer imageWidth;
    Integer bitsAllocated;
    Integer bitsStored;
    String imageOrientation;
    Integer transportStatus;
    Integer parseStatus;
    String fileType;
    String sourceDocumentPath;
    String ftpCode;

    public ImageBusinessKey businessKey() {
        return new ImageBusinessKey(domainId, seriesInstanceUid, sopInstanceUid,
                documentPath, documentName);
    }

    /** 可注册成功行（现网注册查询口径：transport=1 且 parse=1） */
    public boolean isSuccessRow() {
        return transportStatus != null && transportStatus == 1
                && parseStatus != null && parseStatus == 1;
    }

    /** 失败边界行：下载或解析未走完，解析从未产出元数据，sop 必然为空 */
    public boolean isFailureBoundaryRow() {
        return (transportStatus != null && transportStatus == -1)
                || (parseStatus != null && parseStatus == -1);
    }

    /**
     * 归属身份比较（代码设计 5.5）：冲突判断同时比较
     * source_document_path/ftp_code/storage_id 和最终路径；元数据字段不属身份，
     * 差异走受限修复或跳过。
     */
    public boolean identityEquals(Image360Record other) {
        return other != null
                && eq(domainId, other.domainId)
                && eq(seriesInstanceUid, other.seriesInstanceUid)
                && eq(sopInstanceUid, other.sopInstanceUid)
                && eq(documentPath, other.documentPath)
                && eq(documentName, other.documentName)
                && eq(sourceDocumentPath, other.sourceDocumentPath)
                && eq(ftpCode, other.ftpCode)
                && eq(storageId == null ? null : String.valueOf(storageId),
                      other.storageId == null ? null : String.valueOf(other.storageId));
    }

    /**
     * 自家失败边界行的可修复判定（断点续传自愈口径）：existing 是 sop 为空的
     * 失败行（传输/解析中断留下），expected 是同一文件后来解析出的成功行
     * （sop 非空）。归属身份除 sop 外全部一致——路径、来源、医院、存储位
     * 相同即同一来源文件，sop 从空到有是补全身份而非归属变化，走受限修复。
     * 失败行没有可保护的已提交成功数据；两个非空且不同的 sop 仍按归属冲突
     * 处理（同路径不同内容，D01 口径）。
     */
    public boolean repairableFromFailureRow(Image360Record expected) {
        return isFailureBoundaryRow()
                && sopInstanceUid == null
                && expected != null && expected.sopInstanceUid != null
                && eq(domainId, expected.domainId)
                && eq(seriesInstanceUid, expected.seriesInstanceUid)
                && eq(documentPath, expected.documentPath)
                && eq(documentName, expected.documentName)
                && eq(sourceDocumentPath, expected.sourceDocumentPath)
                && eq(ftpCode, expected.ftpCode)
                && eq(storageId == null ? null : String.valueOf(storageId),
                      expected.storageId == null ? null : String.valueOf(expected.storageId));
    }

    /**
     * 旧链失败残骸的可吸收判定（2026-09-24 换包批 B#2；2026-09-29 sop 等值
     * 扩展——xxx5 陈年 36＋新鲜 41 笔 dcm 失败行的解锁面）：existing 是旧链
     * （DicomParseTaskV3 一族）留下的失败边界行，expected 是本链对同一文件
     * 解析出的成功行。与 repairableFromFailureRow 的差别只在 series 不要求
     * 相等——旧链失败行携 DWD 归属 series，与文件真值归属（行 UID 权威）
     * 不同，吸收即按 expected 重归属。同一物理文件由 domainId+最终路径+
     * 来源 FTP 路径+ftp_code+storage_id 五重钉死（跨端点同相对路径不构成
     * 同一文件，F2）。sop 两形态可吸收：空（原形态，从未有已提交成功数据）
     * 或与 expected 相等——老链 dcm 失败边界行把 SOP 落成文件名去扩展名，
     * 文件名即 SOP UID 时与解析真值相等，sop 相等=同一文件身份自证
     *（SET sop 在相等时无操作）；两个非空且不同的 sop 仍按归属冲突处理
     *（同路径不同内容，D01 口径）。identityEquals 成立时本谓词可能同时
     * 成立，调用方先走 repair 既有路径。
     */
    public boolean absorbableLegacyFailureRow(Image360Record expected) {
        return isFailureBoundaryRow()
                && expected != null && expected.sopInstanceUid != null
                && (sopInstanceUid == null || eq(sopInstanceUid, expected.sopInstanceUid))
                && eq(domainId, expected.domainId)
                && eq(documentPath, expected.documentPath)
                && eq(documentName, expected.documentName)
                && eq(sourceDocumentPath, expected.sourceDocumentPath)
                && eq(ftpCode, expected.ftpCode)
                && eq(storageId == null ? null : String.valueOf(storageId),
                      expected.storageId == null ? null : String.valueOf(expected.storageId));
    }

    /**
     * 附件失败行的可吸收判定（2026-09-29 族⑥代码批）：existing 是旧链对同一
     * 附件文件留下的明确失败态行——老链早期「已见未抽」标记行（transport=-1）
     * 或近期解析/传输失败行（transport=1/parse=-1），sop 必空（附件永不解析、
     * 无 SOP）；expected 是本链附件计划行（附件身份由调用方分支入口钉死，
     * 本类不携带计划侧标志——模型构造函数与 29 列现网契约、mapper 结果
     * 映射逐参对应，加字段即断库内读回）。与 absorbableLegacyFailureRow 的
     * 差别：expected 侧 sop 也为空（附件结构性无 SOP，旧谓词在此形态上
     * 恒不成立——repair/absorb 均要求 expected.sop 非空，jpg 332 笔 preflight
     * 冲突的根因），file_type 加入身份钉死（无扩展名 DICOM 在 file_type 列
     * 显形为数字尾段，不得借附件分支吸收 DICOM 残骸）。0/0、1/NULL 等
     * 未识别状态不命中（isFailureBoundaryRow 只认明确失败标志），保守
     * 保持硬冲突。
     */
    public boolean absorbableAttachmentRow(Image360Record expected) {
        return attachmentIdentityMatches(expected) && isFailureBoundaryRow();
    }

    /**
     * 附件成功行的可保留判定（keep-old，2026-09-29 族⑥代码批）：existing 是
     * 旧链已抽成功的附件行（transport=1/parse=1，文件已入存储位），本链对
     * 同一物理文件重下载不覆写——旧行已是可用资产，重归属无增值。豁免的
     * 唯一字段是 series（两链归属判断不同代）；五重身份减 series＋file_type
     * ＋两侧 sop 空全等钉死同一物理文件。同系列幂等复用由本谓词承接
     *（series 豁免下同系列成功行必命中）——identityEquals 不含 file_type
     * 与状态，附件面不得以其短路（20260929 外审 C25-2）。预检/发布后集合
     * 校验与 upsert 三落点共用本谓词。
     */
    public boolean keepableAttachmentRow(Image360Record expected) {
        return attachmentIdentityMatches(expected) && isSuccessRow();
    }

    /**
     * 保留同一物理 DICOM 的旧成功行：SOP、路径、来源与存储全等，Series 只允许
     * 原值或调用方按医院配置推导的变换值。任意第三种键必须先经过多来源文件头
     * 与内容核验并建立显式身份映射，不能仅放行后留给注册端无限等待。
     * file_type 不参与身份比较：无扩展名旧 DICOM 可能记成数字尾段。
     */
    public boolean keepableLegacySuccessRow(Image360Record expected, String literalSeriesUid) {
        return isSuccessRow()
                && expected != null
                && (eq(seriesInstanceUid, expected.seriesInstanceUid)
                    || (literalSeriesUid != null && eq(seriesInstanceUid, literalSeriesUid)))
                && sopInstanceUid != null
                && expected.sopInstanceUid != null
                && eq(sopInstanceUid, expected.sopInstanceUid)
                && eq(domainId, expected.domainId)
                && eq(documentPath, expected.documentPath)
                && eq(documentName, expected.documentName)
                && eq(sourceDocumentPath, expected.sourceDocumentPath)
                && eq(ftpCode, expected.ftpCode)
                && eq(storageId == null ? null : String.valueOf(storageId),
                      expected.storageId == null ? null : String.valueOf(expected.storageId));
    }

    /**
     * 附件分支共同身份面：两侧 sop 皆空＋身份全等。expected 侧「是附件
     * 计划行」由调用方附件分支入口保证，不在本谓词内重复表达。
     */
    private boolean attachmentIdentityMatches(Image360Record expected) {
        return expected != null
                && sopInstanceUid == null
                && expected.sopInstanceUid == null
                && eq(domainId, expected.domainId)
                && eq(documentPath, expected.documentPath)
                && eq(documentName, expected.documentName)
                && eq(sourceDocumentPath, expected.sourceDocumentPath)
                && eq(ftpCode, expected.ftpCode)
                && eq(fileType, expected.fileType)
                && eq(storageId == null ? null : String.valueOf(storageId),
                      expected.storageId == null ? null : String.valueOf(expected.storageId));
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
