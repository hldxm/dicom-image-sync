package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.ScanCursor;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 每院扫描水位端口（代码设计 4.4/8.2）。水位只条件推进：
 * 新路径字典序严格大于现水位才写入，乱序回退一律拒绝（返回 false，绝不回退水位）。
 * 水位只是新目录发现的优化；REGISTERED 目录新文件靠快照比对兜底，不依赖水位。
 */
public interface ScanCursorRepository {
    default ScanCursorRepository forSource(String sourceId) {
        if (sourceId == null || sourceId.isEmpty()) return this;
        throw new UnsupportedOperationException("Source-scoped repository required");
    }


    /** 幂等建行（逐院首扫/配置装载时）；已存在则不动 */
    void ensureHospitalRow(String hospitalCode, String scanMode);

    Optional<ScanCursor> findByHospital(String hospitalCode);

    /**
     * 条件推进（严格大于）。false = 乱序回退或相等，绝不落库。
     *
     * @return true 表示水位前进
     */
    boolean advanceWatermark(String hospitalCode, String watermarkPath,
                             LocalDateTime watermarkMtime);

    /** 记一次扫描动作（无论成败），水位不动 */
    void markScanAttempted(String hospitalCode);

    /** 记一次成功扫描（last_success_at 是水位滞后告警的口径） */
    void markScanSuccess(String hospitalCode);

    /** 切换扫描模式（INCREMENTAL|FULL，新医院 bootstrap 与运维操作） */
    boolean updateScanMode(String hospitalCode, String scanMode);
}
