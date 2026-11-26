package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.adapter.dicom.DicomDecoder;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.domain.policy.DirectoryStudyDriftPolicy;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.UkClaimLedgerRepository;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.*;

/** image360 认领只证明文件发布，仍把认领 SOP 纳入 Oracle 计划，缺登记时实际补写。 */
@Component
public class ClaimedImagePlanResolver {
    private final UkClaimLedgerRepository claims;
    private final Image360Repository images;
    private final RegisteredFileLocator locator;
    private final DicomDecoder decoder;

    public ClaimedImagePlanResolver(UkClaimLedgerRepository claims, Image360Repository images,
                                   RegisteredFileLocator locator, DicomDecoder decoder) {
        this.claims = claims;
        this.images = images;
        this.locator = locator;
        this.decoder = decoder;
    }

    public void includeClaims(SyncJob job, HospitalProfile profile, List<ParsedSeriesMetadata> series,
                              Map<String, List<Image360Record>> qualified) {
        Set<String> included = new HashSet<>();
        for (List<Image360Record> rows : qualified.values()) {
            for (Image360Record row : rows) included.add(row.getSopInstanceUid());
        }
        OracleWriteTransform transform = OracleWriteTransform.from(profile);
        for (UkClaimRecord claim : claims.findByJob(job.getId())) {
            if (blank(claim.getSopInstanceUid())) fail("认领台账 SOP 缺失");
            if (included.contains(claim.getSopInstanceUid())) continue;
            List<Image360Record> found = images.findByDomainAndSop(profile.getDomainId(), claim.getSopInstanceUid());
            if (found.size() != 1) fail("认领文件对应的 image360 成功行缺失或不唯一");
            Image360Record row = found.get(0);
            if (!row.isSuccessRow() || !Objects.equals(row.getDomainId(), profile.getDomainId())
                    || !Objects.equals(row.getSopInstanceUid(), claim.getSopInstanceUid())) {
                fail("认领文件发布证据不一致");
            }
            // 优先使用本次已发布文件；旧成功行保留在另一目录时不把旧路径猜成新路径。
            // 只有实际可读、文件头 SOP 相等的候选才能纳入计划。
            Image360Record local = row.toBuilder().documentPath(claim.getDocumentPath())
                    .storageId(profile.getStorageId()).build();
            Path file = locator.locate(profile, local);
            if (!locator.isReadableFile(file)) {
                local = row;
                file = locator.locate(profile, row);
            }
            if (!locator.isReadableFile(file)) fail("认领影像文件不可读，不能补登记");
            Attributes header;
            try {
                header = decoder.decodeHeader(file).getDataset();
            } catch (java.io.IOException e) {
                throw new ContractViolationException("认领影像文件头读取失败，不能补登记");
            }
            if (!claim.getSopInstanceUid().equals(header.getString(Tag.SOPInstanceUID))) {
                fail("认领影像文件头 SOP 不符");
            }
            if (conflicts(job.getPatientId(), header.getString(Tag.PatientID))
                    || conflicts(job.getAccessionNumber(), header.getString(Tag.AccessionNumber))) {
                fail("认领影像文件头患者或检查号不符");
            }
            String study = header.getString(Tag.StudyInstanceUID);
            if (blank(study)) fail("认领影像文件头检查 UID 缺失");
            ParsedStudyMetadata identity = new ParsedStudyMetadata(header.getString(Tag.PatientID),
                    null, null, null, null, header.getDate(Tag.StudyDate), null,
                    header.getString(Tag.AccessionNumber), null, null, null);
            if (!OracleRegistrationTransaction.formEquivalentStudyUid(job.getStudyInstanceUid(), study)
                    && !DirectoryStudyDriftPolicy.permitsMetadata(profile, job, identity)) {
                fail("认领影像文件头检查与本任务不一致");
            }
            String truth = header.getString(Tag.SeriesInstanceUID);
            String key = null;
            for (ParsedSeriesMetadata candidate : series) {
                if (Objects.equals(truth, candidate.getSeriesInstanceUid())) key = candidate.getSeriesInstanceUid();
            }
            if (key == null && !blank(truth) && transform != null) {
                for (ParsedSeriesMetadata candidate : series) {
                    if (Objects.equals(transform.applySeriesUid(truth), candidate.getSeriesInstanceUid())) {
                        key = candidate.getSeriesInstanceUid();
                    }
                }
            }
            if (key == null) fail("认领影像文件头系列不在本任务台账");
            qualified.computeIfAbsent(key, ignored -> new ArrayList<>())
                    .add(local.toBuilder().seriesInstanceUid(key).build());
            included.add(claim.getSopInstanceUid());
        }
    }

    private static boolean conflicts(String expected, String actual) {
        return !blank(expected) && (blank(actual) || !expected.trim().equals(actual.trim()));
    }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static void fail(String message) { throw new ContractViolationException(message); }
}
