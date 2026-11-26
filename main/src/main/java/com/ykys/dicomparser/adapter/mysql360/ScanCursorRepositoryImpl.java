package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.ScanCursor;
import com.ykys.dicomparser.mapper.ScanCursorMapper;
import com.ykys.dicomparser.port.ScanCursorRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 扫描水位实现。条件推进守卫在 SQL（严格大于）；仓储层只拦空路径与非法模式。
 */
@Component
public class ScanCursorRepositoryImpl implements ScanCursorRepository {

    private final ScanCursorMapper mapper;
    private String sourceId = "";

    @Override
    public ScanCursorRepository forSource(String id) {
        ScanCursorRepositoryImpl scoped = new ScanCursorRepositoryImpl(mapper);
        scoped.sourceId = id == null ? "" : id;
        return scoped;
    }


    public ScanCursorRepositoryImpl(ScanCursorMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void ensureHospitalRow(String hospitalCode, String scanMode) {
        assertMode(scanMode);
        if (sourceId.isEmpty()) {
            mapper.ensureHospitalRow(hospitalCode, scanMode);
        } else {
            mapper.ensureHospitalRowForSource(hospitalCode, scanMode, sourceId);
        }
    }

    @Override
    public Optional<ScanCursor> findByHospital(String hospitalCode) {
        return Optional.ofNullable((sourceId.isEmpty()
                ? mapper.selectByHospital(hospitalCode)
                : mapper.selectByHospitalForSource(hospitalCode, sourceId)));
    }

    @Override
    public boolean advanceWatermark(String hospitalCode, String watermarkPath,
                                    LocalDateTime watermarkMtime) {
        if (watermarkPath == null || watermarkPath.trim().isEmpty()) {
            throw new ContractViolationException("advanceWatermark 不接受空路径");
        }
        return (sourceId.isEmpty()
                ? mapper.advanceWatermark(hospitalCode, watermarkPath, watermarkMtime)
                : mapper.advanceWatermarkForSource(hospitalCode, watermarkPath, watermarkMtime, sourceId)) == 1;
    }

    @Override
    public void markScanAttempted(String hospitalCode) {
        if (sourceId.isEmpty()) {
            mapper.markScanAttempted(hospitalCode);
        } else {
            mapper.markScanAttemptedForSource(hospitalCode, sourceId);
        }
    }

    @Override
    public void markScanSuccess(String hospitalCode) {
        if (sourceId.isEmpty()) {
            mapper.markScanSuccess(hospitalCode);
        } else {
            mapper.markScanSuccessForSource(hospitalCode, sourceId);
        }
    }

    @Override
    public boolean updateScanMode(String hospitalCode, String scanMode) {
        assertMode(scanMode);
        return (sourceId.isEmpty()
                ? mapper.updateScanMode(hospitalCode, scanMode)
                : mapper.updateScanModeForSource(hospitalCode, scanMode, sourceId)) == 1;
    }

    private static void assertMode(String scanMode) {
        if (!"INCREMENTAL".equals(scanMode) && !"FULL".equals(scanMode)) {
            throw new ContractViolationException("scan_mode 只允许 INCREMENTAL|FULL: " + scanMode);
        }
    }
}
