package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.mapper.ImageIdentityMapper;
import com.ykys.dicomparser.port.Image360Repository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PublishedImageResolverTest {
    @TempDir Path root;
    ImageIdentityMapper catalog;
    Image360Repository images;
    RegisteredFileLocator locator;
    PublishedImageResolver resolver;
    ImageIdentity identity;
    Image360Record row;
    SyncJob job;
    HospitalProfile profile;

    @BeforeEach void setUp() {
        catalog = mock(ImageIdentityMapper.class);
        images = mock(Image360Repository.class);
        locator = mock(RegisteredFileLocator.class);
        resolver = new PublishedImageResolver(catalog, images, locator);
        job = new SyncJob(); job.setHospitalCode("xxx1"); job.setStudyInstanceUid("study");
        profile = HospitalProfile.builder().hospitalCode("xxx1").domainId("domain").finalRoot(root.toString()).build();
        identity = new ImageIdentity(); identity.setPublished(true); identity.setStudyUid("study");
        identity.setSeriesUid("raw"); identity.setRecordSeriesUid("legacy"); identity.setSopUid("sop");
        identity.setFinalPath(root.resolve("sop").toString()); identity.setFtpCode("OLD");
        identity.setStorageId(141); identity.setSourceDocumentPath("/old/sop");
        row = Image360Record.builder().seriesInstanceUid("legacy").sopInstanceUid("sop")
                .transportStatus(1).parseStatus(1).fileType("201").ftpCode("OLD")
                .sourceDocumentPath("/old/sop").storageId(141).build();
        when(catalog.findSeries("xxx1", "raw")).thenReturn(Collections.singletonList(identity));
        when(images.findByDomainAndSeries("domain", "legacy")).thenReturn(Collections.singletonList(row));
        when(locator.locate(eq(profile), any())).thenReturn(root.resolve("sop"));
    }

    @Test void excludesUnpublishedAttachmentsOtherStudiesAndUnprovenRows() {
        Image360Record extra = row.toBuilder().sopInstanceUid("another").build();
        when(images.findByDomainAndSeries("domain", "legacy")).thenReturn(Arrays.asList(row, extra));
        assertEquals(Collections.singletonList(row), resolver.resolve(job, profile, "raw"));
        identity.setPublished(false);
        assertTrue(resolver.resolve(job, profile, "raw").isEmpty());
        identity.setPublished(true); identity.setSopUid(null);
        assertTrue(resolver.resolve(job, profile, "raw").isEmpty());
        identity.setSopUid("sop"); identity.setStudyUid("other");
        assertTrue(resolver.resolve(job, profile, "raw").isEmpty());
    }

    @Test void missingFailedOrAmbiguousPublishedRecordIsARegistrationConflict() {
        for (java.util.List<Image360Record> rows : Arrays.asList(Collections.<Image360Record>emptyList(),
                Collections.singletonList(row.toBuilder().parseStatus(-1).build()), Arrays.asList(row, row))) {
            when(images.findByDomainAndSeries("domain", "legacy")).thenReturn(rows);
            assertThrows(ContractViolationException.class, () -> resolver.resolve(job, profile, "raw"));
        }
    }

    @Test void changedOriginStorageOrFormalPathCannotReuseProof() {
        for (Image360Record changed : Arrays.asList(row.toBuilder().ftpCode("NEW").build(),
                row.toBuilder().sourceDocumentPath("/other/sop").build(), row.toBuilder().storageId(142).build())) {
            when(images.findByDomainAndSeries("domain", "legacy")).thenReturn(Collections.singletonList(changed));
            assertThrows(ContractViolationException.class, () -> resolver.resolve(job, profile, "raw"));
        }
        when(images.findByDomainAndSeries("domain", "legacy")).thenReturn(Collections.singletonList(row));
        when(locator.locate(profile, row)).thenReturn(root.resolve("different"));
        assertThrows(ContractViolationException.class, () -> resolver.resolve(job, profile, "raw"));
    }

    @Test void establishedIdentitiesOutliveRetiringTheLastAdditionalSource() {
        HospitalProfile multiSource = profile.toBuilder().additionalSources(Collections.singletonList(
                HospitalProfile.DiscoverySettings.builder().sourceId("archive").build())).build();
        assertTrue(resolver.appliesTo(multiSource), "多源在配恒适用，不探库");
        verify(catalog, never()).existsForHospital(anyString());

        when(catalog.existsForHospital("xxx1")).thenReturn(1);
        assertTrue(resolver.appliesTo(profile), "已建立身份的单源院（退役最后附加源）仍适用");
        when(catalog.existsForHospital("xxx1")).thenReturn(0);
        assertTrue(resolver.appliesTo(profile), "存在性按院记忆，不因后续读数回摆");

        when(catalog.existsForHospital("other")).thenReturn(0);
        HospitalProfile never = profile.toBuilder().hospitalCode("other").build();
        assertFalse(resolver.appliesTo(never), "从未建立身份的院不适用");
        verify(catalog, times(1)).existsForHospital("xxx1");
    }
}
