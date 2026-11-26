package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.adapter.dicom.DicomDecoder;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.entity.*;
import com.ykys.dicomparser.port.*;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.nio.file.Paths;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ClaimedImagePlanResolverTest {
    private static final String SERIES = "1.2.840.10008.123456789";
    private final UkClaimLedgerRepository claims = mock(UkClaimLedgerRepository.class);
    private final Image360Repository images = mock(Image360Repository.class);
    private final RegisteredFileLocator locator = mock(RegisteredFileLocator.class);
    private final DicomDecoder decoder = mock(DicomDecoder.class);
    private final SyncSeriesRepository series = mock(SyncSeriesRepository.class);
    private final SyncArtifactRepository artifacts = mock(SyncArtifactRepository.class);
    private ClaimedImagePlanResolver resolver;
    private RegistrationPlanFactory factory;
    private SyncJob job;
    private HospitalProfile profile;
    private Image360Record retained;
    private Attributes header;

    @BeforeEach void setup() throws Exception {
        resolver = new ClaimedImagePlanResolver(claims, images, locator, decoder);
        factory = new RegistrationPlanFactory(series, images, locator, mock(SeriesTwinEvidenceVerifier.class),
                mock(PublishedImageResolver.class), artifacts, resolver);
        job = new SyncJob(); job.setId(1L); job.setHospitalCode("xxx5_ct"); job.setRemoteStudyRoot("root");
        job.setState("REGISTERING"); job.setClaimToken("token"); job.setStudyInstanceUid("1.2.840.1");
        job.setPatientId("patient"); job.setAccessionNumber("acc");
        profile = HospitalProfile.builder().hospitalCode("xxx5_ct").domainId("domain")
                .oracleHospitalId(0).oracleHospitalIdConfigured(true).storageId(141)
                .reuseExistingOracleRegistration(true).build();
        when(series.findByJob(1L)).thenReturn(Collections.singletonList(new ParsedSeriesMetadata(SERIES, "XXX5")));
        when(claims.findByJob(1L)).thenReturn(Collections.singletonList(new UkClaimRecord(1L, "new/path", "sop", null)));
        retained = Image360Record.builder().domainId("domain").sopInstanceUid("sop").seriesInstanceUid("old.series")
                .transportStatus(1).parseStatus(1).fileType("dcm").documentPath("old/path").documentName("sop.dcm")
                .storageId(141).build();
        when(images.findByDomainAndSop("domain", "sop")).thenReturn(Collections.singletonList(retained));
        when(locator.locate(eq(profile), any())).thenReturn(Paths.get("test.dcm"));
        when(locator.isReadableFile(any())).thenReturn(true);
        header = new Attributes(); header.setString(Tag.SOPInstanceUID, VR.UI, "sop");
        header.setString(Tag.SeriesInstanceUID, VR.UI, SERIES); header.setString(Tag.StudyInstanceUID, VR.UI, "1.2.840.1");
        header.setString(Tag.PatientID, VR.LO, "patient"); header.setString(Tag.AccessionNumber, VR.SH, "acc");
        when(decoder.decodeHeader(any())).thenReturn(new DicomDecoder.DecodedDicom(header, null, false, null));
    }

    @Test void mysqlClaimBecomesRealPlanEvenWhenNoOwnedImage360RowsExist() {
        PlanBuildResult result = factory.build(job, profile);
        assertTrue(result.isReady()); assertNotNull(result.getPlan());
        assertTrue(result.getPlan().isReuseExistingRegistration());
        assertEquals(1, result.getPlan().getImages().size());
        assertEquals("sop", result.getPlan().getImages().get(0).getSopInstanceUid());
        assertEquals(SERIES, result.getPlan().getImages().get(0).getSeriesInstanceUid());
        assertEquals("new/path", result.getPlan().getImages().get(0).getDocumentPath());
    }

    @Test void mysqlClaimWithZeroOracleRowsReallyRegistersAllThreeTables() {
        RegistrationPlan plan = factory.build(job, profile).getPlan();
        OracleRegistrationRepository oracle = mock(OracleRegistrationRepository.class);
        List<Study> studies = new ArrayList<>(); List<Series> storedSeries = new ArrayList<>(); List<Image> storedImages = new ArrayList<>();
        when(oracle.findImagesBySopInstanceUids(anyList())).thenAnswer(i -> new ArrayList<>(storedImages));
        when(oracle.findSeriesByInstanceUids(anyList())).thenAnswer(i -> new ArrayList<>(storedSeries));
        when(oracle.findStudiesByInstanceUids(anyList())).thenAnswer(i -> new ArrayList<>(studies));
        when(oracle.insertStudy(any())).thenAnswer(i -> { Study row = i.getArgument(0); row.setCommonStudyId(1); studies.add(row); return 1; });
        when(oracle.insertSeries(any())).thenAnswer(i -> { Series row = i.getArgument(0); row.setCommonSeriesId(2); storedSeries.add(row); return 1; });
        when(oracle.nextImageIds(1)).thenReturn(Collections.singletonList(3));
        when(oracle.insertImages(anyList())).thenAnswer(i -> { storedImages.addAll(i.getArgument(0)); return 1; });
        RegistrationResult registered = new OracleRegistrationTransaction(oracle).register(plan);
        assertTrue(registered.isComplete()); assertTrue(registered.getClaimedSopInstanceUids().isEmpty());
        assertEquals(1, studies.size()); assertEquals(1, storedSeries.size()); assertEquals(1, storedImages.size());
        assertEquals("sop", storedImages.get(0).getSopInstanceUid());
    }

    @Test void claimsAreIncludedInMixedBatchAndExistingSopIsNotDuplicated() {
        Image360Record own = retained.toBuilder().seriesInstanceUid(SERIES).sopInstanceUid("own").build();
        when(images.findByDomainAndSeries("domain", SERIES)).thenReturn(Collections.singletonList(own));
        RegistrationPlan plan = factory.build(job, profile).getPlan();
        assertEquals(2, plan.getImages().size());
        when(images.findByDomainAndSeries("domain", SERIES)).thenReturn(Collections.singletonList(retained.toBuilder().seriesInstanceUid(SERIES).build()));
        assertEquals(1, factory.build(job, profile).getPlan().getImages().size());
    }

    @Test void disappearedOrFailedMysqlOpponentIsNotCompletionEvidence() {
        when(images.findByDomainAndSop("domain", "sop")).thenReturn(Collections.emptyList());
        assertThrows(ContractViolationException.class, () -> factory.build(job, profile));
        when(images.findByDomainAndSop("domain", "sop")).thenReturn(Collections.singletonList(retained.toBuilder().parseStatus(-1).build()));
        assertThrows(ContractViolationException.class, () -> factory.build(job, profile));
    }

    @Test void wrongFileHeaderOrPatientCannotBeRegisteredFromClaim() {
        header.setString(Tag.SOPInstanceUID, VR.UI, "other");
        assertThrows(ContractViolationException.class, () -> factory.build(job, profile));
        header.setString(Tag.SOPInstanceUID, VR.UI, "sop"); header.setString(Tag.PatientID, VR.LO, "other");
        assertThrows(ContractViolationException.class, () -> factory.build(job, profile));
    }

    @Test void missingFileOrWrongStudyCannotBeRegisteredFromClaim() {
        when(locator.isReadableFile(any())).thenReturn(false);
        assertThrows(ContractViolationException.class, () -> factory.build(job, profile));
        when(locator.isReadableFile(any())).thenReturn(true); header.setString(Tag.StudyInstanceUID, VR.UI, "9.8.7.6");
        assertThrows(ContractViolationException.class, () -> factory.build(job, profile));
    }

    @Test void unconfiguredHospitalDoesNotReadClaimFiles() {
        PlanBuildResult result = factory.build(job, profile.toBuilder().reuseExistingOracleRegistration(false).build());
        assertFalse(result.isReady()); verifyNoInteractions(claims, decoder);
    }
}
