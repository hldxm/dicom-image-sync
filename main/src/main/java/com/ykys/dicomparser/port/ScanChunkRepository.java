package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.ScanChunk;

import java.util.List;

/**
 * 分块扫描块状态仓储（sync_scan_chunk，v6.1）。
 * 行生命周期：选中处理前 ensureChunk 建行 → 成功/失败/劈分标记；
 * 无删除——源端目录消失的孤儿行无害（枚举不产出即不选中）。
 */
public interface ScanChunkRepository {
    default ScanChunkRepository forSource(String sourceId) {
        if (sourceId == null || sourceId.isEmpty()) return this;
        throw new UnsupportedOperationException("Source-scoped repository required");
    }


    List<ScanChunk> findByHospital(String hospitalCode);

    void ensureChunk(String hospitalCode, String chunkPath, int chunkDepth);

    void markScanSuccess(String hospitalCode, String chunkPath, int entryCount);

    void markScanFailure(String hospitalCode, String chunkPath);

    void markSplit(String hospitalCode, String chunkPath);

    void markFailed(String hospitalCode, String chunkPath);
}
