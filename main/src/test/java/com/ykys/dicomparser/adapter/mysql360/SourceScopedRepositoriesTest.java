package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.domain.policy.LedgerTransitionPolicy;
import com.ykys.dicomparser.mapper.*;
import com.ykys.dicomparser.port.*;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.Collections;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

class SourceScopedRepositoriesTest {
    @Test void sameHospitalAndRootAreIndependentAcrossSourcesIncludingRecovery() {
        SyncJobMapper mapper = mock(SyncJobMapper.class);
        SyncJobRepository root = new SyncJobRepositoryImpl(mapper, new LedgerTransitionPolicy(), Clock.systemUTC());
        SyncJobRepository archive = root.forSource("archive");
        SyncJob found = new SyncJob(); found.setId(9L); found.setSourceId("archive");
        when(mapper.selectByHospitalRootForSource("xxx1", "same/root", "archive")).thenReturn(found);
        assertFalse(root.findByHospitalRoot("xxx1", "same/root").isPresent());
        assertEquals(9L, archive.findByHospitalRoot("xxx1", "same/root").get().getId());
        archive.selectClaimable("xxx1", Collections.singletonList(SyncJobState.FTP_BLOCKED), 100);
        root.forSource("").selectClaimable("xxx1", Collections.singletonList(SyncJobState.FTP_BLOCKED), 100);
        verify(mapper).selectClaimableForSource("xxx1", Collections.singletonList("FTP_BLOCKED"), 100, "archive");
        verify(mapper).selectClaimableForSource("xxx1", Collections.singletonList("FTP_BLOCKED"), 100, "");
        verify(mapper, never()).selectClaimable(any(), any(), anyInt());
    }

    @Test void sourceInsertPersistsItsIdAndPrimaryKeepsEmptyId() {
        SyncJobMapper mapper = mock(SyncJobMapper.class);
        SyncJobRepository root = new SyncJobRepositoryImpl(mapper, new LedgerTransitionPolicy(), Clock.systemUTC());
        root.insertDiscovered("xxx1", "same/root");
        root.forSource("archive").insertDiscovered("xxx1", "same/root");
        org.mockito.ArgumentCaptor<SyncJob> rows = org.mockito.ArgumentCaptor.forClass(SyncJob.class);
        verify(mapper, times(2)).insertDiscovered(rows.capture());
        assertEquals("", rows.getAllValues().get(0).getSourceId());
        assertEquals("archive", rows.getAllValues().get(1).getSourceId());
    }

    @Test void cursorAndChunkUpdatesCarrySourceScope() {
        ScanCursorMapper cursors = mock(ScanCursorMapper.class);
        ScanChunkMapper chunks = mock(ScanChunkMapper.class);
        ScanCursorRepository cursor = new ScanCursorRepositoryImpl(cursors).forSource("archive");
        ScanChunkRepository chunk = new ScanChunkRepositoryImpl(chunks).forSource("archive");
        cursor.ensureHospitalRow("xxx1", "INCREMENTAL"); cursor.markScanSuccess("xxx1");
        chunk.ensureChunk("xxx1", "2026/09", 2); chunk.markScanFailure("xxx1", "2026/09");
        verify(cursors).ensureHospitalRowForSource("xxx1", "INCREMENTAL", "archive");
        verify(cursors).markScanSuccessForSource("xxx1", "archive");
        verify(chunks).ensureChunkForSource("xxx1", "2026/09", 2, "archive");
        verify(chunks).markScanFailureForSource("xxx1", "2026/09", "archive");
        verify(cursors, never()).markScanSuccess(anyString());
    }
}
