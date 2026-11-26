package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.registration.RegisteredFileLocator;
import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.mapper.ImageIdentityMapper;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.dcm4che3.data.*;
import org.dcm4che3.io.DicomOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MultiSourceIdentityServiceTest {
    @TempDir Path temp;
    ImageIdentityMapper catalog;
    Image360Repository images;
    SyncJobRepository jobs;
    RegisteredFileLocator locator;
    MultiSourceIdentityService service;
    HospitalProfile profile;
    Map<String, ImageIdentity> identities;
    Map<String, SyncJob> owners;

    @BeforeEach void setup() throws Exception {
        catalog = mock(ImageIdentityMapper.class); images = mock(Image360Repository.class);
        jobs = mock(SyncJobRepository.class); locator = mock(RegisteredFileLocator.class);
        com.ykys.dicomparser.hospital.HospitalAdapterRegistry adapters =
                mock(com.ykys.dicomparser.hospital.HospitalAdapterRegistry.class);
        when(adapters.forHospitalCode("xxx1")).thenReturn(new com.ykys.dicomparser.hospital.DefaultHospitalAdapter(
                new com.ykys.dicomparser.domain.policy.PathSafetyPolicy()));
        service = new MultiSourceIdentityService(catalog, images, jobs, locator,
                new com.ykys.dicomparser.application.support.FinalPathGuard(),
                new com.ykys.dicomparser.application.support.Image360RecordAssembler(adapters),
                new com.ykys.dicomparser.application.registration.PublishedImageResolver(
                        catalog, images, locator));
        Path root = Files.createDirectory(temp.resolve("xxx1"));
        profile = HospitalProfile.builder().hospitalCode("xxx1").domainId("test-domain")
                .finalRoot(root.toString()).storageId(141)
                .discovery(HospitalProfile.DiscoverySettings.builder().ftpCode("PRIMARY").build())
                .additionalSources(Collections.singletonList(HospitalProfile.DiscoverySettings.builder()
                        .sourceId("archive").ftpCode("ARCHIVE").build())).build();
        identities = new HashMap<>(); owners = new HashMap<>();
        when(catalog.find(anyString(), anyString())).thenAnswer(a -> identities.get(a.getArgument(1)));
        when(catalog.findSeries(anyString(), anyString())).thenAnswer(a -> identities.values().stream()
                .filter(i -> i.getSeriesUid().equals(a.getArgument(1))).collect(Collectors.toList()));
        when(catalog.findFinalPath(anyString())).thenAnswer(a -> identities.values().stream()
                .filter(i -> i.getFinalPath().equals(a.getArgument(0))).collect(Collectors.toList()));
        when(catalog.reserve(any())).thenAnswer(a -> {
            ImageIdentity i = a.getArgument(0); i.setId((long) identities.size() + 1);
            assertNull(identities.put(i.getImageKey(), i), "reservation cannot replace an identity");
            return 1;
        });
        when(catalog.findStudyOwner(anyString(), anyString())).thenAnswer(a -> owners.get(a.getArgument(1)));
        when(catalog.linkStudy(anyLong(), anyString(), anyLong(), anyString())).thenReturn(1);
        when(jobs.bindStudyUid(anyLong(), anyString())).thenAnswer(a -> {
            SyncJob owner = job(a.getArgument(0), "", "first");
            owner.setStudyInstanceUid(a.getArgument(1)); owners.put(a.getArgument(1), owner);
            return StudyUidBindResult.BOUND;
        });
        when(images.findByDomainAndSop(anyString(), anyString())).thenReturn(Collections.emptyList());
    }

    @Test void lineageActiveSurvivesRetiringTheLastAdditionalSource() {
        HospitalProfile retired = profile.toBuilder()
                .additionalSources(Collections.emptyList()).build();
        when(catalog.existsForHospital("xxx1")).thenReturn(1);
        assertTrue(service.lineageActive(profile), "多源在配恒活跃");
        assertTrue(service.lineageActive(retired), "已建立身份的院退役最后附加源后身份机器仍活跃");
        HospitalProfile never = profile.toBuilder().hospitalCode("other")
                .additionalSources(Collections.emptyList()).build();
        when(catalog.existsForHospital("other")).thenReturn(0);
        assertFalse(service.lineageActive(never), "从未建立身份的单源院不活跃");
        verify(catalog, times(1)).existsForHospital("xxx1");
    }

    @Test void renamedCopyReusesCanonicalFileAndKeepsPhysicalSource() throws Exception {
        SyncJob first = job(1L, "", "first");
        StagedFileResult original = prepare(first, file(first, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same"));
        publishFixture(original);
        SyncJob second = job(2L, "archive", "different-directory");
        StagedFileResult copy = prepare(second, file(second, "renamed.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same"));
        assertEquals(original.getIntendedFinalPath(), copy.getIntendedFinalPath());
        assertEquals(original.getImageIdentity().getId(), copy.getImageIdentity().getId());
        assertEquals("different-directory/renamed.dcm", copy.getSource().getKey().getRemoteRelativePath());
        assertEquals("PRIMARY", copy.getImageIdentity().getFtpCode());
        assertEquals(1L, second.getCanonicalJobId());
        assertEquals("1.2.3", second.getStudyInstanceUid());
        assertEquals(1, identities.size());
        service.completeReplicas(second, profile.forSource("archive"), Collections.singletonList(copy));
        verify(catalog).markReplica(eq(2L), eq("renamed.dcm"), eq(copy.getImageIdentity()), eq(true), anyLong(), any());
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(catalog);
        order.verify(catalog).recordReuseBytes(2L, "renamed.dcm", "xxx1");
        order.verify(catalog).markReplica(eq(2L), eq("renamed.dcm"), eq(copy.getImageIdentity()), eq(true), anyLong(), any());
        order.verify(catalog).recordReuseBytes(2L, "renamed.dcm", "xxx1");
    }

    @Test void overlapEightyAndTwentyNewCreatesOnlyTwentyMoreIdentities() throws Exception {
        SyncJob first = job(1L, "", "first"), second = job(2L, "archive", "second");
        List<StagedFileResult> originals = new ArrayList<>(), copies = new ArrayList<>();
        for (int i = 0; i < 100; i++) originals.add(file(first, i + ".dcm", "1.2.3", "1.2.4", "1.2.5." + i, "P1", "same"));
        List<StagedFileResult> canonical = service.prepare(first, profile, originals);
        for (StagedFileResult f : canonical) publishFixture(f);
        for (int i = 20; i < 120; i++) copies.add(file(second, i + ".dcm", "1.2.3", "1.2.4", "1.2.5." + i, "P1", "same"));
        List<StagedFileResult> resolved = service.prepare(second, profile.forSource("archive"), copies);
        assertEquals(120, identities.size());
        assertEquals(80, resolved.stream().filter(f -> f.getImageIdentity().isPublished()).count());
        assertEquals(20, resolved.stream().filter(f -> !f.getImageIdentity().isPublished()).count());
        // The already linked source can later append another unique file.
        prepare(second, file(second, "later.dcm", "1.2.3", "1.2.4", "1.2.5.120", "P1", "later"));
        assertEquals(121, identities.size());
    }

    @Test void existingReplicaCapturesAccountingBytesOnceBeforeFingerprintUpdate() throws Exception {
        SyncJob first = job(1L, "", "first");
        StagedFileResult original = prepare(first, file(first, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same"));
        publishFixture(original);
        SyncJob second = job(2L, "archive", "second");
        StagedFileResult copy = prepare(second, file(second, "two.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same"));
        when(catalog.recordReuseBytes(2L, "two.dcm", "xxx1")).thenReturn(1);
        service.completeReplicas(second, profile.forSource("archive"), Collections.singletonList(copy));
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(catalog);
        order.verify(catalog).recordReuseBytes(2L, "two.dcm", "xxx1");
        order.verify(catalog).markReplica(eq(2L), eq("two.dcm"), any(), eq(true), anyLong(), any());
        verify(catalog, times(1)).recordReuseBytes(2L, "two.dcm", "xxx1");
    }

    @Test void sameSopDifferentBytesIsConflictAndLeavesFormalFileIntact() throws Exception {
        SyncJob first = job(1L, "", "first"), second = job(2L, "archive", "second");
        StagedFileResult canonical = prepare(first, file(first, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "old"));
        publishFixture(canonical);
        StagedFileResult changed = file(second, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "changed");
        assertThrows(DataConflictException.class, () -> prepare(second, changed));
        assertEquals(canonical.getStagedSha256(), IntegrityDigest.sha256(canonical.getIntendedFinalPath()));
        verify(catalog, never()).markReplica(anyLong(), anyString(), any(), anyBoolean(), anyLong(), any());
    }

    @Test void sameSopDifferentSeriesIsConflict() throws Exception {
        SyncJob first = job(1L, "", "first"), second = job(2L, "archive", "second");
        prepare(first, file(first, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same"));
        StagedFileResult changed = file(second, "one.dcm", "1.2.3", "1.2.9", "1.2.5", "P1", "same");
        assertThrows(DataConflictException.class, () -> prepare(second, changed));
    }

    @Test void sameSeriesCannotBeLinkedToAnotherStudy() throws Exception {
        SyncJob first = job(1L, "", "first"), second = job(2L, "archive", "second");
        prepare(first, file(first, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same"));
        StagedFileResult changed = file(second, "two.dcm", "1.2.99", "1.2.4", "1.2.6", "P1", "same");
        assertThrows(DataConflictException.class, () -> prepare(second, changed));
        assertEquals(1, identities.size());
    }

    @Test void differentPatientAndManualHoldCannotBeBypassedByAnotherSource() throws Exception {
        SyncJob first = job(1L, "", "first"), second = job(2L, "archive", "second");
        prepare(first, file(first, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same"));
        StagedFileResult changed = file(second, "two.dcm", "1.2.3", "1.2.4", "1.2.6", "P2", "same");
        assertThrows(DataConflictException.class, () -> prepare(second, changed));
        owners.get("1.2.3").setState("CANCELLED");
        StagedFileResult copy = file(second, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same");
        assertThrows(DataConflictException.class, () -> prepare(second, copy));
        verify(catalog, never()).linkStudy(anyLong(), anyString(), anyLong(), anyString());
    }

    @Test void reservationSurvivesFailedPublicationButIsNotCompletionEvidence() throws Exception {
        SyncJob first = job(1L, "", "first"), second = job(2L, "archive", "second");
        StagedFileResult original = prepare(first, file(first, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same"));
        assertFalse(Files.exists(original.getIntendedFinalPath()));
        StagedFileResult retry = prepare(second, file(second, "renamed.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same"));
        assertEquals(original.getIntendedFinalPath(), retry.getIntendedFinalPath());
        assertFalse(retry.getImageIdentity().isPublished());
        verify(catalog, never()).markPublished(anyLong());
    }

    @Test void damagedPublishedFileIsNotReportedAsReused() throws Exception {
        SyncJob first = job(1L, "", "first"), second = job(2L, "archive", "second");
        StagedFileResult original = prepare(first, file(first, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same"));
        publishFixture(original);
        Files.write(original.getIntendedFinalPath(), new byte[]{1, 2, 3});
        StagedFileResult copy = file(second, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same");
        assertThrows(DataConflictException.class, () -> prepare(second, copy));
    }

    @Test void existingLegacyFileRequiresActualHeaderAndContentProof() throws Exception {
        SyncJob source = job(2L, "archive", "second");
        StagedFileResult copy = file(source, "new-name.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same");
        Path legacy = Paths.get(profile.getFinalRoot()).resolve("legacy.dcm");
        Files.copy(copy.getReadyPath(), legacy);
        Image360Record old = Image360Record.builder().domainId(profile.getDomainId())
                .seriesInstanceUid("1.2.4").sopInstanceUid("1.2.5").transportStatus(1).parseStatus(1)
                .sourceDocumentPath("/legacy/old-name.dcm").ftpCode("PRIMARY").storageId(141).build();
        when(images.findByDomainAndSop(profile.getDomainId(), "1.2.5")).thenReturn(Collections.singletonList(old));
        when(locator.locate(profile.forSource("archive"), old)).thenReturn(legacy);
        StagedFileResult resolved = prepare(source, copy);
        assertEquals(legacy, resolved.getIntendedFinalPath());
        assertEquals("/legacy/old-name.dcm", resolved.getImageIdentity().getSourceDocumentPath());
    }

    @Test void onlyVerifiedUnchangedPhysicalCopiesCanSkipNetworkTransfer() throws Exception {
        SyncJob first = job(1L, "", "first");
        StagedFileResult staged = file(first, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same");
        StagedFileResult original = prepare(first, staged); publishFixture(original);
        VerifiedFileReplica replica = new VerifiedFileReplica();
        replica.setRemotePath("one.dcm"); replica.setFileSize(staged.getSource().getSize());
        replica.setSourceMtime(java.time.LocalDateTime.ofInstant(staged.getSource().getModifiedTime(), profile.getBusinessZone()));
        replica.setFinalPath(original.getIntendedFinalPath().toString()); replica.setSha256(original.getStagedSha256());
        when(catalog.findVerifiedReplicas(1L)).thenReturn(Collections.singletonList(replica));
        SortedMap<RemoteFileKey, RemoteFileSnapshot> files = new TreeMap<>(Comparator.comparing(RemoteFileKey::getRemoteRelativePath));
        files.put(staged.getSource().getKey(), staged.getSource());
        BatchSnapshot snapshot = new BatchSnapshot(new StudyJobKey("xxx1", "first", 1L), "first", files, Instant.now());
        assertEquals(original.getIntendedFinalPath(), service.reusableReplicas(first, profile, snapshot).get("first/one.dcm"));
        replica.setSourceMtime(replica.getSourceMtime().minusSeconds(1));
        assertTrue(service.reusableReplicas(first, profile, snapshot).isEmpty());
        replica.setSourceMtime(java.time.LocalDateTime.ofInstant(staged.getSource().getModifiedTime(), profile.getBusinessZone()));
        replica.setFileSize(replica.getFileSize() + 1);
        assertTrue(service.reusableReplicas(first, profile, snapshot).isEmpty());
        assertTrue(service.reusableReplicas(job(2L, "archive", "second"), profile.forSource("archive"), snapshot).isEmpty());
    }

    @Test void legacyImage360SuccessCanSkipNetworkTransferAcrossNewRoot() throws Exception {
        HospitalProfile configured = profile.toBuilder()
                .finalRoot(temp.resolve("xxx1-new").toString()).build();
        Files.createDirectories(Paths.get(configured.getFinalRoot()));
        Path legacy = temp.resolve("xxx1").resolve("first").resolve("one.dcm");
        Files.createDirectories(legacy.getParent());
        SyncJob source = job(1L, "", "first");
        StagedFileResult staged = file(source, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same");
        Files.copy(staged.getReadyPath(), legacy);
        Image360Record old = Image360Record.builder().domainId(configured.getDomainId())
                .seriesInstanceUid("1.2.4").sopInstanceUid("1.2.5")
                .transportStatus(1).parseStatus(1).storageId(141)
                .sourceDocumentPath("/first/one.dcm").ftpCode("PRIMARY")
                .build();
        when(images.findTransportedRecordsUnder("/first/", "PRIMARY"))
                .thenReturn(Collections.singletonList(old));
        when(locator.locate(any(HospitalProfile.class), eq(old))).thenReturn(legacy);

        SortedMap<RemoteFileKey, RemoteFileSnapshot> files = new TreeMap<>(
                Comparator.comparing(RemoteFileKey::getRemoteRelativePath));
        files.put(staged.getSource().getKey(), staged.getSource());
        BatchSnapshot snapshot = new BatchSnapshot(
                new StudyJobKey("xxx1", "first", 1L), "first", files, Instant.now());

        assertEquals(legacy, service.reusableReplicas(source, configured, snapshot)
                .get("first/one.dcm"));
        HospitalProfile singleSource = configured.toBuilder()
                .additionalSources(Collections.emptyList()).build();
        assertEquals(legacy, service.verifiedImage360Replicas(source, singleSource, snapshot)
                .get("first/one.dcm"));
    }

    @Test void publishedArtifactProofCanSkipNetworkTransferWithoutIdentityJoin() throws Exception {
        SyncJob source = job(1L, "", "first");
        StagedFileResult staged = file(source, "one.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same");
        StagedFileResult original = prepare(source, staged);
        publishFixture(original);

        SyncArtifactRepository artifacts = mock(SyncArtifactRepository.class);
        SyncArtifact row = new SyncArtifact();
        row.setJobId(1L); row.setImageIdentityId(original.getImageIdentity().getId());
        row.setRemotePath("one.dcm"); row.setState("PUBLISHED");
        row.setSourceMtime(java.time.LocalDateTime.ofInstant(
                staged.getSource().getModifiedTime(), profile.getBusinessZone()));
        row.setFileSize(staged.getSource().getSize()); row.setSha256(original.getStagedSha256());
        row.setFinalPath(original.getIntendedFinalPath().toString());
        Map<Long, List<SyncArtifact>> byJob = new HashMap<>();
        byJob.put(1L, Collections.singletonList(row));
        when(artifacts.findByJobIds(anyCollection())).thenReturn(byJob);
        com.ykys.dicomparser.hospital.HospitalAdapterRegistry adapters =
                mock(com.ykys.dicomparser.hospital.HospitalAdapterRegistry.class);
        MultiSourceIdentityService artifactService = new MultiSourceIdentityService(catalog, images, jobs,
                locator, new com.ykys.dicomparser.application.support.FinalPathGuard(),
                new com.ykys.dicomparser.application.support.Image360RecordAssembler(adapters),
                new com.ykys.dicomparser.application.registration.PublishedImageResolver(catalog, images, locator),
                artifacts);
        SortedMap<RemoteFileKey, RemoteFileSnapshot> files = new TreeMap<>(Comparator.comparing(RemoteFileKey::getRemoteRelativePath));
        files.put(staged.getSource().getKey(), staged.getSource());
        BatchSnapshot snapshot = new BatchSnapshot(new StudyJobKey("xxx1", "first", 1L), "first", files, Instant.now());

        assertEquals(original.getIntendedFinalPath(),
                artifactService.reusableReplicas(source, profile, snapshot).get("first/one.dcm"));
    }

    @Test void ambiguousLegacySeriesMappingCannotChooseAnArbitraryOwnerForNewImage() throws Exception {
        SyncJob source = job(1L, "", "first");
        ImageIdentity one = new ImageIdentity(); one.setStudyUid("1.2.3"); one.setSeriesUid("1.2.4");
        one.setSopUid("1.2.5"); one.setRecordSeriesUid("1.8.1");
        ImageIdentity two = new ImageIdentity(); two.setStudyUid("1.2.3"); two.setSeriesUid("1.2.4");
        two.setSopUid("1.2.6"); two.setRecordSeriesUid("1.8.2");
        when(catalog.findSeries("xxx1", "1.2.4")).thenReturn(Arrays.asList(one, two));
        StagedFileResult fresh = file(source, "new.dcm", "1.2.3", "1.2.4", "1.2.7", "P1", "same");
        assertThrows(DataConflictException.class, () -> prepare(source, fresh));
        verify(catalog, never()).reserve(any());
    }

    @Test void attachmentKeysAreScopedToStudySeriesAndRelativePath() {
        String one = MultiSourceIdentityService.imageKey("study", "series", null, "report.jpg");
        assertNotEquals(one, MultiSourceIdentityService.imageKey("other", "series", null, "report.jpg"));
        assertNotEquals(one, MultiSourceIdentityService.imageKey("study", "other", null, "report.jpg"));
        assertNotEquals(one, MultiSourceIdentityService.imageKey("study", "series", null, "different.jpg"));
    }

    @Test void differentSopsAtSameSourceRelativePathReserveDistinctStableDestinations() throws Exception {
        SyncJob first = job(1L, "", "same"), second = job(2L, "archive", "same");
        StagedFileResult one = prepare(first, file(first, "0001.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "one"));
        // No file has been published yet: the durable reservation alone must prevent collision.
        StagedFileResult two = prepare(second, file(second, "0001.dcm", "1.2.3", "1.2.4", "1.2.6", "P1", "two"));
        assertNotEquals(one.getIntendedFinalPath(), two.getIntendedFinalPath());
        assertEquals(two.getImageIdentity().getImageKey() + ".dcm", two.getIntendedFinalPath().getFileName().toString());
        StagedFileResult retry = prepare(second, file(second, "0001.dcm", "1.2.3", "1.2.4", "1.2.6", "P1", "two"));
        assertEquals(two.getIntendedFinalPath(), retry.getIntendedFinalPath());
        publishFixture(one);
        publishFixture(two);
        assertEquals(one.getStagedSha256(), IntegrityDigest.sha256(one.getIntendedFinalPath()));
        assertEquals(two.getStagedSha256(), IntegrityDigest.sha256(two.getIntendedFinalPath()));
    }

    @Test void unownedExistingFileAndMissingFileDatabaseClaimAlsoForceSeparatePath() throws Exception {
        SyncJob source = job(1L, "", "first");
        StagedFileResult staged = file(source, "0001.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "new");
        Files.createDirectories(staged.getIntendedFinalPath().getParent());
        Files.write(staged.getIntendedFinalPath(), new byte[]{7, 8});
        StagedFileResult resolved = prepare(source, staged);
        assertNotEquals(staged.getIntendedFinalPath(), resolved.getIntendedFinalPath());
        assertArrayEquals(new byte[]{7, 8}, Files.readAllBytes(staged.getIntendedFinalPath()));
        StagedFileResult another = file(source, "0002.dcm", "1.2.3", "1.2.4", "1.2.6", "P1", "new2");
        when(images.findByDomainPathAndName(profile.getDomainId(), "xxx1/first", "0002.dcm"))
                .thenReturn(Collections.singletonList(Image360Record.builder().transportStatus(1).parseStatus(1).build()));
        assertNotEquals(another.getIntendedFinalPath(), prepare(source, another).getIntendedFinalPath());
    }

    @Test void retryableFailureAtSamePathRetainsRepairAndIdenticalFormalFile() throws Exception {
        SyncJob source = job(1L, "", "first");
        StagedFileResult staged = file(source, "0001.dcm", "1.2.3", "1.2.4", "1.2.5", "P1", "same");
        Image360Record failed = Image360Record.builder().domainId(profile.getDomainId())
                .seriesInstanceUid("old-series").sopInstanceUid(null).fileType("dcm")
                .documentPath("xxx1/first").documentName("0001.dcm").transportStatus(1).parseStatus(-1)
                .sourceDocumentPath("/first/0001.dcm").ftpCode("PRIMARY").storageId(141).build();
        when(images.findByDomainPathAndName(profile.getDomainId(), "xxx1/first", "0001.dcm"))
                .thenReturn(Collections.singletonList(failed));
        Files.createDirectories(staged.getIntendedFinalPath().getParent());
        Files.copy(staged.getReadyPath(), staged.getIntendedFinalPath());
        assertEquals(staged.getIntendedFinalPath(), prepare(source, staged).getIntendedFinalPath());
        assertEquals(staged.getStagedSha256(), IntegrityDigest.sha256(staged.getIntendedFinalPath()));
    }

    @Test void adoptedLegacyMappingKeepsRawLineageAndRegistersNumericTypeFromAnotherFtp() throws Exception {
        String raw = "1.2.840.113704.1.1001", recorded = "1.2.933.999999.1001";
        SyncJob source = job(2L, "archive", "second");
        StagedFileResult copy = file(source, "new-name.dcm", "1.2.3", raw, "1.2.5", "P1", "same");
        Path legacy = Paths.get(profile.getFinalRoot()).resolve("1.2.5");
        Files.copy(copy.getReadyPath(), legacy);
        Image360Record old = Image360Record.builder().domainId(profile.getDomainId())
                .seriesInstanceUid(recorded).sopInstanceUid("1.2.5").fileType("5")
                .documentPath("xxx1").documentName("1.2.5").transportStatus(1).parseStatus(1)
                .sourceDocumentPath("/legacy/1.2.5").ftpCode("PRIMARY").storageId(141).build();
        HospitalProfile archive = profile.forSource("archive");
        when(images.findByDomainAndSop(profile.getDomainId(), "1.2.5")).thenReturn(Collections.singletonList(old));
        when(locator.locate(archive, old)).thenReturn(legacy);
        StagedFileResult resolved = prepare(source, copy);
        assertEquals(raw, resolved.getAttributedSeries().getSeriesInstanceUid());
        assertEquals(recorded, resolved.getImageIdentity().getRecordSeriesUid());
        assertEquals(legacy, resolved.getIntendedFinalPath());
        resolved.getImageIdentity().setPublished(true);
        when(images.findByDomainAndSeries(profile.getDomainId(), recorded)).thenReturn(Collections.singletonList(old));
        com.ykys.dicomparser.application.registration.PublishedImageResolver lookup =
                new com.ykys.dicomparser.application.registration.PublishedImageResolver(catalog, images, locator);
        assertEquals(Collections.singletonList(old), lookup.resolve(source, archive, raw));
        when(locator.isReadableFile(legacy)).thenReturn(true);
        com.ykys.dicomparser.port.SyncSeriesRepository lineage = mock(com.ykys.dicomparser.port.SyncSeriesRepository.class);
        when(lineage.findByJob(source.getId())).thenReturn(Collections.singletonList(resolved.getAttributedSeries()));
        source.setState("REGISTERING");
        HospitalProfile configured = profile.toBuilder().oracleHospitalId(5).oracleHospitalIdConfigured(true).build();
        when(locator.locate(configured.forSource("archive"), old)).thenReturn(legacy);
        com.ykys.dicomparser.application.registration.RegistrationPlanFactory factory =
                new com.ykys.dicomparser.application.registration.RegistrationPlanFactory(lineage, images, locator,
                        mock(com.ykys.dicomparser.application.registration.SeriesTwinEvidenceVerifier.class), lookup,
                        mock(com.ykys.dicomparser.port.SyncArtifactRepository.class),
                        mock(com.ykys.dicomparser.application.registration.ClaimedImagePlanResolver.class));
        PlanBuildResult plan = factory.build(source, configured);
        assertTrue(plan.isReady(), plan.getShortMessage());
        assertEquals(1, plan.getPlan().getImages().size());
        assertEquals(raw, plan.getPlan().getImages().get(0).getSeriesInstanceUid());
        assertEquals("1.2.5", plan.getPlan().getImages().get(0).getDocumentName());
    }

    private StagedFileResult prepare(SyncJob job, StagedFileResult file) {
        return service.prepare(job, profile.forSource(job.getSourceId()), Collections.singletonList(file)).get(0);
    }

    private SyncJob job(long id, String source, String root) {
        SyncJob job = new SyncJob(); job.setId(id); job.setHospitalCode("xxx1"); job.setSourceId(source);
        job.setRemoteStudyRoot(root); job.setState("STAGED"); job.setClaimToken("test-claim-" + id);
        job.setPatientId("P1"); return job;
    }

    private void publishFixture(StagedFileResult file) throws Exception {
        Files.createDirectories(file.getIntendedFinalPath().getParent());
        Files.copy(file.getReadyPath(), file.getIntendedFinalPath());
        file.getImageIdentity().setPublished(true);
    }

    private StagedFileResult file(SyncJob job, String name, String study, String series, String sop,
                                  String patient, String content) throws Exception {
        Path ready = Files.createTempFile(temp, "staged-", ".dcm");
        Attributes ds = new Attributes();
        ds.setString(Tag.StudyInstanceUID, VR.UI, study); ds.setString(Tag.SeriesInstanceUID, VR.UI, series);
        ds.setString(Tag.SOPInstanceUID, VR.UI, sop); ds.setString(Tag.SOPClassUID, VR.UI, UID.CTImageStorage);
        ds.setString(Tag.PatientID, VR.LO, patient); ds.setString(Tag.ImageComments, VR.LT, content);
        try (DicomOutputStream output = new DicomOutputStream(ready.toFile())) {
            output.writeDataset(ds.createFileMetaInformation(UID.ExplicitVRLittleEndian), ds);
        }
        String ftp = profile.forSource(job.getSourceId()).getDiscovery().getFtpCode();
        String path = job.getRemoteStudyRoot() + "/" + name;
        RemoteFileSnapshot remote = new RemoteFileSnapshot(new RemoteFileKey(ftp, path), new TreeSet<>(),
                job.getRemoteStudyRoot(), Files.size(ready), Instant.parse("2026-10-01T00:00:00Z"), null, false);
        ParsedDicomMetadata dicom = new ParsedDicomMetadata(study, series, sop, UID.CTImageStorage,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        ParsedStudyMetadata tags = new ParsedStudyMetadata(patient, null, null, null, null, null, null, null, null, null, null);
        return new StagedFileResult(remote, FileCategory.STANDARD_DICOM, true, true, ready,
                Paths.get(profile.getFinalRoot()).resolve(path), Files.size(ready), IntegrityDigest.sha256(ready),
                dicom, tags, null, new ParsedSeriesMetadata(series, ftp));
    }
}
