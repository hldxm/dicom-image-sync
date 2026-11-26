package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.ScanChunk;
import com.ykys.dicomparser.mapper.ScanChunkMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 块状态仓储实现：mapper 透传 + 空块路径契约拦截 + UPDATE 0 行不视为异常
 * （行由本轮 ensureChunk 保证存在；并发窗口内被手工清理时不炸扫描轮）。
 */
class ScanChunkRepositoryImplTest {

    private ScanChunkMapper mapper;
    private ScanChunkRepositoryImpl repository;

    @BeforeEach
    void setUp() {
        mapper = mock(ScanChunkMapper.class);
        repository = new ScanChunkRepositoryImpl(mapper);
    }

    @Test
    void findsChunksByHospital() {
        List<ScanChunk> rows = Collections.singletonList(new ScanChunk());
        when(mapper.selectByHospital("xxx12")).thenReturn(rows);
        assertEquals(rows, repository.findByHospital("xxx12"));
    }

    @Test
    void mutatingOperationsDelegateToMapper() {
        repository.ensureChunk("xxx12", "CC/2026/8", 3);
        repository.markScanSuccess("xxx12", "CC/2026/8", 12_345);
        repository.markScanFailure("xxx12", "CC/2026/8");
        repository.markSplit("xxx12", "CC/2026/8");
        repository.markFailed("xxx12", "CC/2026/8");

        verify(mapper).ensureChunk("xxx12", "CC/2026/8", 3);
        verify(mapper).markScanSuccess("xxx12", "CC/2026/8", 12_345);
        verify(mapper).markScanFailure("xxx12", "CC/2026/8");
        verify(mapper).markSplit("xxx12", "CC/2026/8");
        verify(mapper).markFailed("xxx12", "CC/2026/8");
    }

    @Test
    void blankChunkPathOrHospitalIsContractViolation() {
        assertThrows(ContractViolationException.class,
                () -> repository.ensureChunk("xxx12", " ", 1));
        assertThrows(ContractViolationException.class,
                () -> repository.markScanSuccess(null, "CC/2026/8", 1));
        assertThrows(ContractViolationException.class,
                () -> repository.markScanFailure("xxx12", null));
        assertThrows(ContractViolationException.class,
                () -> repository.markSplit("", "CC/2026/8"));
        verify(mapper, times(0)).ensureChunk(anyString(), anyString(), anyInt());
    }

    @Test
    void zeroRowUpdateIsNotAnError() {
        // markScanSuccess 返回 0（行刚被手工清掉）：不抛——下一轮 ensureChunk 会补
        when(mapper.markScanSuccess(anyString(), anyString(), anyInt())).thenReturn(0);
        repository.markScanSuccess("xxx12", "GONE", 5);
        verify(mapper).markScanSuccess("xxx12", "GONE", 5);
    }
}
