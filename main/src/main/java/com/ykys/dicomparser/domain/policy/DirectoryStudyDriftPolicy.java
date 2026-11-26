package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.*;
import java.util.List;
import java.util.ArrayList;

/** Explicit tolerance for legacy directory attribution; never changes file content or publish checks. */
public final class DirectoryStudyDriftPolicy {
    private static final long MAX_DRIFT_MILLIS = 7L * 24 * 60 * 60 * 1000;
    private DirectoryStudyDriftPolicy() { }

    public static boolean tolerates(HospitalProfile profile, SyncJob job, List<StagedFileResult> files) {
        List<ParsedStudyMetadata> headers = new ArrayList<>();
        for (StagedFileResult file : files) {
            if (file.getFailure() != null || file.getDicom() == null) continue;
            headers.add(file.getStudyTags());
        }
        return toleratesMetadata(profile, job, headers);
    }

    /** 首次混装以整批一致的患者号、检查号建立身份；已有绑定仍以台账为准。 */
    public static boolean toleratesMetadata(HospitalProfile profile, SyncJob job,
                                            List<ParsedStudyMetadata> headers) {
        if (!profile.isAllowDirectoryStudyUidDrift() || profile.isMultiSource()
                || headers.isEmpty()) return false;
        if (!blank(job.getStudyInstanceUid())) {
            for (ParsedStudyMetadata header : headers) {
                if (!matchesIdentity(job, header)) return false;
            }
            return true;
        }
        ParsedStudyMetadata first = headers.get(0);
        if (first == null || blank(first.getPatientId()) || blank(first.getAccessionNumber())
                || first.getStudyDate() == null)
            return false;
        if ((!blank(job.getPatientId()) && !same(job.getPatientId(), first.getPatientId()))
                || (!blank(job.getAccessionNumber())
                    && !same(job.getAccessionNumber(), first.getAccessionNumber()))) return false;
        long earliest = first.getStudyDate().getTime(), latest = earliest;
        for (ParsedStudyMetadata header : headers) {
            if (header == null || !same(first.getPatientId(), header.getPatientId())
                    || !same(first.getAccessionNumber(), header.getAccessionNumber())
                    || header.getStudyDate() == null) return false;
            earliest = Math.min(earliest, header.getStudyDate().getTime());
            latest = Math.max(latest, header.getStudyDate().getTime());
        }
        return latest - earliest <= MAX_DRIFT_MILLIS;
    }

    public static boolean permitsMetadata(HospitalProfile profile, SyncJob job, ParsedStudyMetadata metadata) {
        return profile.isAllowDirectoryStudyUidDrift() && !profile.isMultiSource()
                && matchesIdentity(job, metadata);
    }

    public static boolean matchesIdentity(SyncJob job, ParsedStudyMetadata metadata) {
        return metadata != null && !blank(job.getStudyInstanceUid())
                && !blank(job.getPatientId()) && !blank(job.getAccessionNumber())
                && !blank(metadata.getPatientId()) && !blank(metadata.getAccessionNumber())
                && job.getStudyDate() != null && metadata.getStudyDate() != null
                && Math.abs(job.getStudyDate().getTime() - metadata.getStudyDate().getTime()) <= MAX_DRIFT_MILLIS
                && job.getPatientId().trim().equals(metadata.getPatientId().trim())
                && job.getAccessionNumber().trim().equals(metadata.getAccessionNumber().trim());
    }

    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }

    private static boolean same(String left, String right) {
        return !blank(left) && !blank(right) && left.trim().equals(right.trim());
    }
}
