package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.mapper.ScanCursorMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 水位仓储：模式值域拦截与条件推进透传（严格大于守卫在 SQL，契约测试把守）。
 */
class ScanCursorRepositoryImplTest {

    private ScanCursorMapper mapper;
    private ScanCursorRepositoryImpl repository;

    @BeforeEach
    void setUp() {
        mapper = Mockito.mock(ScanCursorMapper.class);
        repository = new ScanCursorRepositoryImpl(mapper);
    }

    @Test
    void advanceWatermarkPassesThroughAndMapsRows() {
        when(mapper.advanceWatermark("H1", "/2026/08/28/EXAM1",
                LocalDateTime.of(2026, 8, 28, 10, 0))).thenReturn(1);
        assertTrue(repository.advanceWatermark("H1", "/2026/08/28/EXAM1",
                LocalDateTime.of(2026, 8, 28, 10, 0)));

        when(mapper.advanceWatermark(eq("H1"), anyString(), any())).thenReturn(0);
        assertFalse(repository.advanceWatermark("H1", "/2026/08/01/OLD",
                LocalDateTime.of(2026, 8, 1, 10, 0)),
                "0 行 = 乱序回退被 SQL 拒绝");
    }

    @Test
    void advanceWatermarkRejectsBlankPath() {
        assertThrows(ContractViolationException.class,
                () -> repository.advanceWatermark("H1", " ", null));
        assertThrows(ContractViolationException.class,
                () -> repository.advanceWatermark("H1", null, null));
        verify(mapper, never()).advanceWatermark(anyString(), anyString(), any());
    }

    @Test
    void scanModeValueDomainIsGuarded() {
        assertThrows(ContractViolationException.class,
                () -> repository.ensureHospitalRow("H1", "full"),
                "模式大小写冻结为 INCREMENTAL|FULL");
        assertThrows(ContractViolationException.class,
                () -> repository.updateScanMode("H1", "DELTA"));
        repository.ensureHospitalRow("H1", "FULL");
        verify(mapper).ensureHospitalRow("H1", "FULL");
    }
}
