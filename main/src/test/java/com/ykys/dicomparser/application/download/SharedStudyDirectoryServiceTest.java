package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.mapper.ImageIdentityMapper;
import com.ykys.dicomparser.port.SyncEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.Date;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SharedStudyDirectoryServiceTest {
    private final ImageIdentityMapper identities = mock(ImageIdentityMapper.class);
    private final SyncEventRepository events = mock(SyncEventRepository.class);
    private final SharedStudyDirectoryService service = new SharedStudyDirectoryService(identities, events);
    private final HospitalProfile profile = HospitalProfile.builder().hospitalCode("xxx5_dr")
            .allowSharedStudyDirectories(true).build();
    private SyncJob job, owner;

    @BeforeEach void setUp() {
        job = new SyncJob(); job.setId(2L); job.setHospitalCode("xxx5_dr");
        job.setClaimToken("token"); job.setState("TRANSFERRING");
        owner = new SyncJob(); owner.setId(1L); owner.setHospitalCode("xxx5_dr");
        owner.setState("REGISTERED"); owner.setPatientId("patient-a");
        owner.setStudyInstanceUid("study"); owner.setStudyDate(new Date(0));
        when(identities.findStudyOwner("xxx5_dr", "study")).thenReturn(owner);
        when(identities.linkStudy(2L, "token", 1L, "study")).thenReturn(1);
    }
    private java.util.List<ParsedStudyMetadata> metadata(String patient) {
        return java.util.Collections.singletonList(new ParsedStudyMetadata(patient, null, null, null, null,
                new Date(0), null, null, null, null, null));
    }
    @Test void samePatientStudyLinksWithoutChangingCanonicalOwner() {
        assertTrue(service.tryLink(job, profile, "study", metadata("patient-a")));
        assertEquals(Long.valueOf(1), job.getCanonicalJobId());
        assertEquals("study", job.getStudyInstanceUid());
        assertEquals("TRANSFERRING", job.getState());
        verify(events).record(2L, "xxx5_dr", SyncEventTypes.STUDY_DIRECTORY_LINKED, "canonicalJob=1");
    }
    @Test void defaultOffDoesNotLookUpOwner() {
        assertFalse(service.tryLink(job, profile.toBuilder().allowSharedStudyDirectories(false).build(),
                "study", metadata("patient-a")));
        verify(identities, never()).findStudyOwner(any(), any());
    }
    @Test void differentPatientAndMissingPatientNeverLink() {
        assertFalse(service.tryLink(job, profile, "study", metadata("patient-b")));
        assertFalse(service.tryLink(job, profile, "study", metadata(null)));
        verify(identities, never()).linkStudy(any(), any(), any(), any());
    }
    @Test void reusedUidOnDifferentDayNeverLinks() {
        owner.setStudyDate(new Date(3L * 24 * 60 * 60 * 1000));
        assertFalse(service.tryLink(job, profile, "study", metadata("patient-a")));
        verify(identities, never()).linkStudy(any(), any(), any(), any());
    }
    @Test void heldOwnerAndDifferentSourceNeverLink() {
        owner.setState("QUARANTINED");
        assertFalse(service.tryLink(job, profile, "study", metadata("patient-a")));
        owner.setState("REGISTERED"); owner.setSourceId("archive");
        assertFalse(service.tryLink(job, profile, "study", metadata("patient-a")));
        verify(identities, never()).linkStudy(any(), any(), any(), any());
    }
    @Test void concurrentFirstPublisherNotReadyWaitsInsteadOfQuarantining() {
        owner.setState("TRANSFERRING"); owner.setPatientId(null);
        assertThrows(IllegalStateException.class, () -> service.tryLink(job, profile, "study", metadata("patient-a")));
        verify(identities, never()).linkStudy(any(), any(), any(), any());
    }
    @Test void lostClaimDoesNotSetInMemoryLinkOrRecordSuccess() {
        when(identities.linkStudy(2L, "token", 1L, "study")).thenReturn(0);
        assertThrows(ClaimLostException.class, () -> service.tryLink(job, profile, "study", metadata("patient-a")));
        assertNull(job.getCanonicalJobId());
        verifyNoInteractions(events);
    }

    @Test void noHeaderMayHideAMismatchingPatientOrDateElsewhereInTheBatch() {
        java.util.List<ParsedStudyMetadata> batch = new java.util.ArrayList<>(metadata("patient-a"));
        batch.add(metadata("patient-b").get(0));
        assertFalse(service.tryLink(job, profile, "study", batch));
        java.util.Collections.reverse(batch);
        assertFalse(service.tryLink(job, profile, "study", batch));
        batch = new java.util.ArrayList<>(metadata("patient-a"));
        batch.add(new ParsedStudyMetadata("patient-a", null, null, null, null,
                new Date(3L * 86400000), null, null, null, null, null));
        assertFalse(service.tryLink(job, profile, "study", batch));
        java.util.Collections.reverse(batch);
        assertFalse(service.tryLink(job, profile, "study", batch));
        batch.set(0, null);
        assertFalse(service.tryLink(job, profile, "study", batch));
        verify(identities, never()).linkStudy(any(), any(), any(), any());
    }

    /** 归因面（发布链 verifyNoExtraSuccessRows 与接管链跨目录门禁同源）：
     *  已绑主目录＋已 link 兄弟目录都出前缀；同院异源目录剔除、缺根目录行
     *  剔除；配了发现根时端点根口径拼接；Study UID 空无关联（零查询） */
    @Test void sharedStudyPrefixesCoverBoundOwnerAndLinkedSiblings() {
        owner.setRemoteStudyRoot("st/0101");
        SyncJob linked = new SyncJob();
        linked.setId(3L);
        linked.setHospitalCode("xxx5_dr");
        linked.setRemoteStudyRoot("st/0110");
        when(identities.findStudyDirectories("xxx5_dr", "study"))
                .thenReturn(java.util.Arrays.asList(owner, linked));

        assertEquals(java.util.Arrays.asList("/st/0101/", "/st/0110/"),
                service.sharedStudyPrefixes("xxx5_dr", null, "study", profile));

        linked.setSourceId("archive");
        assertEquals(java.util.Arrays.asList("/st/0101/"),
                service.sharedStudyPrefixes("xxx5_dr", null, "study", profile),
                "同院异源目录不参与归因");
        linked.setSourceId(null);
        linked.setRemoteStudyRoot(" ");
        assertEquals(java.util.Arrays.asList("/st/0101/"),
                service.sharedStudyPrefixes("xxx5_dr", null, "study", profile),
                "缺检查根的行剔除");

        HospitalProfile rooted = profile.toBuilder()
                .discovery(HospitalProfile.DiscoverySettings.builder()
                        .discoveryRoot("/ep/").build())
                .build();
        assertEquals(java.util.Arrays.asList("/ep/st/0101/"),
                service.sharedStudyPrefixes("xxx5_dr", null, "study", rooted),
                "发现根拼接与 historyPrefix 同构造");

        assertTrue(service.sharedStudyPrefixes("xxx5_dr", null, null, profile).isEmpty());
        assertTrue(service.sharedStudyPrefixes("xxx5_dr", null, " ", profile).isEmpty());
    }
}
