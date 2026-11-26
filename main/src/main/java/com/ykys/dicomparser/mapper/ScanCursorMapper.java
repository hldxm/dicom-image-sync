package com.ykys.dicomparser.mapper;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.domain.model.ScanCursor;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

/**
 * 每院扫描水位（代码设计 4.4/8.2，PR-V1）。条件推进语义在 SQL：
 * 新路径字典序严格大于现水位才更新，乱序回退/相等 0 行。
 */
@DS("360")
@Mapper
public interface ScanCursorMapper {

    /** 幂等建行：已存在则不动（ON DUPLICATE KEY no-op） */
    default int ensureHospitalRow(String hospitalCode,
                          String scanMode) {
        return ensureHospitalRowForSource(hospitalCode, scanMode, "");
    }

    int ensureHospitalRowForSource(@Param("hospitalCode") String hospitalCode,
                          @Param("scanMode") String scanMode, @Param("sourceId") String sourceId);

    default ScanCursor selectByHospital(String hospitalCode) {
        return selectByHospitalForSource(hospitalCode, "");
    }

    ScanCursor selectByHospitalForSource(@Param("hospitalCode") String hospitalCode, @Param("sourceId") String sourceId);

    default int advanceWatermark(String hospitalCode,
                         String watermarkPath,
                         LocalDateTime watermarkMtime) {
        return advanceWatermarkForSource(hospitalCode, watermarkPath, watermarkMtime, "");
    }

    int advanceWatermarkForSource(@Param("hospitalCode") String hospitalCode,
                         @Param("watermarkPath") String watermarkPath,
                         @Param("watermarkMtime") LocalDateTime watermarkMtime, @Param("sourceId") String sourceId);

    default int markScanAttempted(String hospitalCode) {
        return markScanAttemptedForSource(hospitalCode, "");
    }

    int markScanAttemptedForSource(@Param("hospitalCode") String hospitalCode, @Param("sourceId") String sourceId);

    default int markScanSuccess(String hospitalCode) {
        return markScanSuccessForSource(hospitalCode, "");
    }

    int markScanSuccessForSource(@Param("hospitalCode") String hospitalCode, @Param("sourceId") String sourceId);

    default int updateScanMode(String hospitalCode,
                       String scanMode) {
        return updateScanModeForSource(hospitalCode, scanMode, "");
    }

    int updateScanModeForSource(@Param("hospitalCode") String hospitalCode,
                       @Param("scanMode") String scanMode, @Param("sourceId") String sourceId);
}
