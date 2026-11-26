package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.entity.*;
import com.ykys.dicomparser.port.OracleRegistrationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.util.*;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ExistingOracleRegistrationTest {
    private final OracleRegistrationRepository db = mock(OracleRegistrationRepository.class);
    private final List<Study> studies = new ArrayList<>();
    private final List<Series> series = new ArrayList<>();
    private final List<Image> images = new ArrayList<>();
    private int sequence = 100;
    private OracleRegistrationTransaction registration;
    private PlatformTransactionManager tx;

    @BeforeEach void setup() {
        when(db.findImagesBySopInstanceUids(anyList())).thenAnswer(i -> {
            List<String> keys = i.getArgument(0);
            return images.stream().filter(row -> keys.contains(row.getSopInstanceUid())).collect(Collectors.toList());
        });
        when(db.findSeriesByInstanceUids(anyList())).thenAnswer(i -> {
            List<String> keys = i.getArgument(0);
            return series.stream().filter(row -> keys.contains(row.getSeriesInstanceUid())).collect(Collectors.toList());
        });
        when(db.findStudiesByInstanceUids(anyList())).thenAnswer(i -> {
            List<String> keys = i.getArgument(0);
            return studies.stream().filter(row -> keys.contains(row.getStudyInstanceUid())).collect(Collectors.toList());
        });
        when(db.findStudiesByInstanceUid(anyString())).thenAnswer(i -> studies.stream()
                .filter(row -> Objects.equals(row.getStudyInstanceUid(), i.getArgument(0))).collect(Collectors.toList()));
        when(db.insertStudy(any())).thenAnswer(i -> { Study row = i.getArgument(0);
            row.setCommonStudyId(++sequence); studies.add(row); return 1; });
        when(db.insertSeries(any())).thenAnswer(i -> { Series row = i.getArgument(0);
            row.setCommonSeriesId(++sequence); series.add(row); return 1; });
        when(db.nextImageIds(anyInt())).thenAnswer(i -> {
            List<Integer> ids = new ArrayList<>();
            for (int n = 0; n < (int)i.getArgument(0); n++) ids.add(++sequence);
            return ids;
        });
        when(db.insertImages(anyList())).thenAnswer(i -> { List<Image> rows = i.getArgument(0);
            images.addAll(rows); return rows.size(); });
        tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ProxyFactory proxy = new ProxyFactory(new OracleRegistrationTransaction(db));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(tx, new AnnotationTransactionAttributeSource()));
        registration = (OracleRegistrationTransaction) proxy.getProxy();
    }

    @Test void allRegisteredUnderDifferentHistoricalSeriesAndPathsNeedsNoOracleWrites() {
        existing("one", "historical.series", "old.study", 1, 11);
        existing("two", "another.series", "other.study", 2, 22);
        RegistrationResult result = registration.register(plan(image("one", "plan.series"), image("two", "plan.series")));
        assertTrue(result.isComplete());
        assertEquals(new HashSet<>(Arrays.asList("one", "two")), new HashSet<>(result.getClaimedSopInstanceUids()));
        verify(db, never()).insertStudy(any()); verify(db, never()).insertSeries(any());
        verify(db, never()).insertImages(anyList()); verify(tx).commit(any());
        assertEquals("old/path", images.get(0).getDocumentPath());
    }

    @Test void fullyRegisteredSopsCanDisambiguateDuplicateSeriesUidByForeignKey() {
        existing("one", "same.series", "old.study", 1, 11);
        Series extra = new Series(); extra.setSeriesInstanceUid("same.series"); extra.setCommonSeriesId(999);
        series.add(extra);
        assertTrue(registration.register(plan(image("one", "plan.series"))).isComplete());
        verify(db, never()).insertImages(anyList());
    }

    @Test void oldSeriesConflictDoesNotBlockAnUnrelatedNewSeriesInSameBatch() {
        existing("old", "historic.series", "historic.study", 1, 11);
        RegistrationPlan plan = plan(image("old", "old.plan.series"), image("new", "new.series"));
        RegistrationResult result = registration.register(plan);
        assertEquals(Collections.singletonList("old"), result.getClaimedSopInstanceUids());
        assertEquals(2, images.size());
        Image inserted = images.stream().filter(row -> "new".equals(row.getSopInstanceUid())).findFirst().get();
        Series owner = series.stream().filter(row -> row.getCommonSeriesId().equals(inserted.getCommonSeriesId())).findFirst().get();
        assertEquals("plan.study", owner.getStudyInstanceUid());
        assertEquals("historic.study", series.get(0).getStudyInstanceUid());
        assertNull(plan.getStudy().getCommonStudyId(), "重试用的原计划不得残留已回填的实体 ID");
    }

    @Test void partialSeriesUsesExistingSopOwnerAndInsertsMissingImage() {
        existing("old", "real.series", "plan.study", 1, 11);
        RegistrationResult result = registration.register(plan(image("old", "plan.series"), image("new", "plan.series")));
        assertEquals(Collections.singletonList("old"), result.getClaimedSopInstanceUids());
        assertEquals(2, images.size());
        assertEquals(Integer.valueOf(11), images.get(1).getCommonSeriesId());
        assertEquals("real.series", images.get(1).getSeriesInstanceUid());
        verify(db, never()).insertStudy(any()); verify(db, never()).insertSeries(any());
    }

    @Test void completelyNewExamReallyInsertsAllThreeTables() {
        RegistrationResult result = registration.register(plan(image("new", "new.series")));
        assertTrue(result.getClaimedSopInstanceUids().isEmpty());
        assertEquals(1, studies.size()); assertEquals(1, series.size()); assertEquals(1, images.size());
        verify(tx).commit(any());
    }

    @Test void missingSopCannotBeHiddenByAnExistingStudyAndSeries() {
        existing("old", "plan.series", "plan.study", 1, 11);
        registration.register(plan(image("old", "plan.series"), image("missing", "plan.series")));
        verify(db).insertImages(argThat(rows -> rows.size() == 1 && "missing".equals(rows.get(0).getSopInstanceUid())));
    }

    @Test void concurrentRegistrationClaimIsRetainedForAuditAndVerification() {
        existing("unrelated", "plan.series", "plan.study", 1, 11);
        existing("race", "other.series", "other.study", 2, 22);
        Image raced = images.get(1);
        when(db.findImagesBySopInstanceUids(Collections.singletonList("race")))
                .thenReturn(Collections.emptyList(), Collections.singletonList(raced), Collections.singletonList(raced));
        RegistrationResult result = registration.register(plan(image("race", "plan.series")));
        assertEquals(Collections.singletonList("race"), result.getClaimedSopInstanceUids());
        verify(db, never()).insertImages(anyList());
        verify(tx).commit(any());
    }

    @Test void shortInsertRollsBackAndNeverReportsCompleted() {
        existing("old", "plan.series", "plan.study", 1, 11);
        when(db.insertImages(anyList())).thenReturn(0);
        assertThrows(ContractViolationException.class,
                () -> registration.register(plan(image("old", "plan.series"), image("new", "plan.series"))));
        verify(tx).rollback(any()); verify(tx, never()).commit(any());
    }

    @Test void claimedInsertCountWithoutActualRowFailsFinalProof() {
        when(db.insertImages(anyList())).thenReturn(1);
        assertThrows(ContractViolationException.class, () -> registration.register(plan(image("new", "new.series"))));
        verify(tx).rollback(any()); verify(tx, never()).commit(any());
    }

    @Test void sqlFailureForNewRegistrationIsNotSwallowed() {
        when(db.insertImages(anyList())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("offline"));
        assertThrows(org.springframework.dao.DataAccessResourceFailureException.class,
                () -> registration.register(plan(image("new", "new.series"))));
        verify(tx).rollback(any()); verify(tx, never()).commit(any());
    }

    @Test void orphanImageCannotCountAsRegistered() {
        existing("one", "old.series", "old.study", 1, 11); series.clear();
        assertThrows(ContractViolationException.class, () -> registration.register(plan(image("one", "plan.series"))));
        verify(tx).rollback(any());
    }

    @Test void studyUidPresentWithWrongParentIdCannotCountAsRegistered() {
        existing("one", "old.series", "old.study", 1, 11); studies.get(0).setCommonStudyId(999);
        assertThrows(ContractViolationException.class, () -> registration.register(plan(image("one", "plan.series"))));
    }

    @Test void otherHospitalOrPatientIsNotAReusableRegistration() {
        existing("one", "old.series", "old.study", 1, 11);
        studies.get(0).setHospitalId(999);
        assertThrows(ContractViolationException.class, () -> registration.register(plan(image("one", "plan.series"))));
        studies.get(0).setHospitalId(0); studies.get(0).setPatientId("another");
        assertThrows(ContractViolationException.class, () -> registration.register(plan(image("one", "plan.series"))));
    }

    @Test void duplicateSopOrMissingFileReferenceIsNotCompletionEvidence() {
        existing("one", "old.series", "old.study", 1, 11);
        images.add(images.get(0));
        assertThrows(ContractViolationException.class, () -> registration.register(plan(image("one", "plan.series"))));
        images.remove(1); images.get(0).setDocumentPath(null);
        assertThrows(ContractViolationException.class, () -> registration.register(plan(image("one", "plan.series"))));
    }

    @Test void conflictingPartialSeriesDoesNotAssignNewImageToFirstHistoricalEntity() {
        existing("one", "old.series.a", "plan.study", 1, 11);
        existing("two", "old.series.b", "plan.study", 1, 22);
        for (boolean reverse : new boolean[] {false, true}) {
            Image[] batch = {image("one", "plan.series"), image("two", "plan.series"), image("new", "plan.series")};
            if (reverse) Collections.reverse(Arrays.asList(batch));
            assertThrows(ContractViolationException.class, () -> registration.register(plan(batch)));
        }
        verify(db, never()).insertImages(anyList());
    }

    private RegistrationPlan plan(Image... batch) {
        Study study = new Study(); study.setStudyInstanceUid("plan.study"); study.setHospitalId(0); study.setPatientId("patient");
        Map<String, Series> byUid = new LinkedHashMap<>();
        for (Image image : batch) { Series row = new Series(); row.setSeriesInstanceUid(image.getSeriesInstanceUid());
            byUid.putIfAbsent(row.getSeriesInstanceUid(), row); }
        return new RegistrationPlan(study, new ArrayList<>(byUid.values()), Arrays.asList(batch), byUid.size(), batch.length,
                new StudyJobKey("xxx5_ct", "root", 1L), null, Collections.emptyMap(), Collections.emptyMap(),
                Collections.emptySet(), true);
    }

    private Image image(String sop, String uid) {
        Image image = new Image(); image.setSopInstanceUid(sop); image.setSeriesInstanceUid(uid);
        image.setStorageId(141); image.setDocumentPath("new/path"); image.setDocumentName(sop + ".dcm"); return image;
    }

    private void existing(String sop, String seriesUid, String studyUid, int studyId, int seriesId) {
        if (studies.stream().noneMatch(row -> row.getCommonStudyId().equals(studyId))) {
            Study study = new Study(); study.setCommonStudyId(studyId); study.setStudyInstanceUid(studyUid);
            study.setHospitalId(0); study.setPatientId("patient"); studies.add(study);
        }
        if (series.stream().noneMatch(row -> row.getCommonSeriesId().equals(seriesId))) {
            Series row = new Series(); row.setCommonSeriesId(seriesId); row.setCommonStudyId(studyId);
            row.setStudyInstanceUid(studyUid); row.setSeriesInstanceUid(seriesUid); series.add(row);
        }
        Image image = image(sop, seriesUid); image.setCommonImageId(++sequence);
        image.setCommonSeriesId(seriesId); image.setDocumentPath("old/path"); images.add(image);
    }
}
