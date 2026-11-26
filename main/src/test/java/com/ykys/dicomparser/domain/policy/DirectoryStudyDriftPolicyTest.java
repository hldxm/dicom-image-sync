package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DirectoryStudyDriftPolicyTest {
    private final HospitalProfile enabled = HospitalProfile.builder().allowDirectoryStudyUidDrift(true).build();
    private SyncJob job() {
        SyncJob job = new SyncJob(); job.setStudyInstanceUid("bound");
        job.setPatientId("patient"); job.setAccessionNumber("accession"); job.setStudyDate(new Date(0));
        return job;
    }
    private StagedFileResult file(String patient, String accession) {
        ParsedDicomMetadata dicom = new ParsedDicomMetadata("other", "series", "sop", "class", 1,
                null, null, null, null, null, null, null, null, null, "CT", 1, 1, 1, 1, null, null);
        ParsedStudyMetadata tags = new ParsedStudyMetadata(patient, null, null, null, null,
                new Date(7L * 24 * 60 * 60 * 1000), null, accession, null, null, null);
        return new StagedFileResult(null, FileCategory.STANDARD_DICOM, true, true, null, null,
                1, "sha", dicom, tags, null, null);
    }
    @Test void explicitPolicyAcceptsSevenDayStudyDriftWithMatchingPatientAndAccession() {
        assertTrue(DirectoryStudyDriftPolicy.tolerates(enabled, job(), Collections.singletonList(file("patient", "accession"))));
        assertFalse(DirectoryStudyDriftPolicy.tolerates(HospitalProfile.builder().build(), job(),
                Collections.singletonList(file("patient", "accession"))));
    }
    @Test void everySuccessfulFileMustMatchTheBoundDirectory() {
        assertFalse(DirectoryStudyDriftPolicy.tolerates(enabled, job(), Arrays.asList(
                file("patient", "accession"), file("other-patient", "accession"))));
        assertFalse(DirectoryStudyDriftPolicy.tolerates(enabled, job(), Collections.singletonList(file("patient", "other-exam"))));
        assertFalse(DirectoryStudyDriftPolicy.tolerates(enabled, job(), Collections.singletonList(file("patient", null))));
        assertFalse(DirectoryStudyDriftPolicy.tolerates(enabled, job(), Collections.emptyList()));
    }
    @Test void unboundDirectoryUsesAllHeadersToEstablishInitialIdentity() {
        SyncJob unbound = new SyncJob();
        List<StagedFileResult> files = Arrays.asList(file("patient", "accession"), file("patient", "accession"));
        assertTrue(DirectoryStudyDriftPolicy.tolerates(enabled, unbound, files));
        assertFalse(DirectoryStudyDriftPolicy.tolerates(HospitalProfile.builder().build(), unbound, files));
        assertFalse(DirectoryStudyDriftPolicy.tolerates(enabled, unbound,
                Arrays.asList(files.get(0), file("other", "accession"))));
        assertFalse(DirectoryStudyDriftPolicy.tolerates(enabled, unbound,
                Arrays.asList(file("other", "accession"), files.get(0))));
        assertFalse(DirectoryStudyDriftPolicy.tolerates(enabled, unbound,
                Arrays.asList(files.get(0), file("patient", null))));
        assertFalse(DirectoryStudyDriftPolicy.tolerates(enabled, unbound,
                Arrays.asList(files.get(0), file("patient", "other-exam"))));
        unbound.setPatientId("existing-patient");
        assertFalse(DirectoryStudyDriftPolicy.tolerates(enabled, unbound, files));
    }

    @Test void alreadyBoundDirectoryDoesNotInventMissingIdentity() {
        SyncJob bound = new SyncJob(); bound.setStudyInstanceUid("bound");
        assertFalse(DirectoryStudyDriftPolicy.tolerates(enabled, bound,
                Collections.singletonList(file("patient", "accession"))));
    }

    @Test void reusedAccessionCannotJoinStudiesBeyondSevenDaysOrWithoutDates() {
        ParsedStudyMetadata valid = file("patient", "accession").getStudyTags();
        ParsedStudyMetadata distant = new ParsedStudyMetadata("patient", null, null, null, null,
                new Date(90L * 24 * 60 * 60 * 1000), null, "accession", null, null, null);
        assertFalse(DirectoryStudyDriftPolicy.permitsMetadata(enabled, job(), distant));
        assertFalse(DirectoryStudyDriftPolicy.toleratesMetadata(enabled, new SyncJob(), Arrays.asList(valid, distant)));
        assertFalse(DirectoryStudyDriftPolicy.toleratesMetadata(enabled, new SyncJob(), Arrays.asList(distant, valid)));
        SyncJob noDate = job(); noDate.setStudyDate(null);
        assertFalse(DirectoryStudyDriftPolicy.permitsMetadata(enabled, noDate, valid));
        ParsedStudyMetadata noHeaderDate = new ParsedStudyMetadata("patient", null, null, null, null,
                null, null, "accession", null, null, null);
        assertFalse(DirectoryStudyDriftPolicy.permitsMetadata(enabled, job(), noHeaderDate));
        assertFalse(DirectoryStudyDriftPolicy.toleratesMetadata(enabled, new SyncJob(), Collections.singletonList(noHeaderDate)));
        SyncJob justOutside = job(); justOutside.setStudyDate(new Date(-1));
        assertFalse(DirectoryStudyDriftPolicy.permitsMetadata(enabled, justOutside, valid));
    }
}
