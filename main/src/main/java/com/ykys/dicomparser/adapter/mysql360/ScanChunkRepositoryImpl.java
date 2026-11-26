package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.ScanChunk;
import com.ykys.dicomparser.mapper.ScanChunkMapper;
import com.ykys.dicomparser.port.ScanChunkRepository;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 块状态仓储实现。空块路径属契约违规直接拦下；UPDATE 0 行不视为异常
 * （行由本轮 ensureChunk 保证存在，并发窗口内的手工清理以日志可查为准）。
 */
@Component
public class ScanChunkRepositoryImpl implements ScanChunkRepository {

    private final ScanChunkMapper mapper;
    private String sourceId = "";

    @Override
    public ScanChunkRepository forSource(String id) {
        ScanChunkRepositoryImpl scoped = new ScanChunkRepositoryImpl(mapper);
        scoped.sourceId = id == null ? "" : id;
        return scoped;
    }


    public ScanChunkRepositoryImpl(ScanChunkMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public List<ScanChunk> findByHospital(String hospitalCode) {
        return (sourceId.isEmpty() ? mapper.selectByHospital(hospitalCode) : mapper.selectByHospitalForSource(hospitalCode, sourceId));
    }

    @Override
    public void ensureChunk(String hospitalCode, String chunkPath, int chunkDepth) {
        assertChunkPath(hospitalCode, chunkPath);
        if (sourceId.isEmpty()) {
            mapper.ensureChunk(hospitalCode, chunkPath, chunkDepth);
        } else {
            mapper.ensureChunkForSource(hospitalCode, chunkPath, chunkDepth, sourceId);
        }
    }

    @Override
    public void markScanSuccess(String hospitalCode, String chunkPath, int entryCount) {
        assertChunkPath(hospitalCode, chunkPath);
        if (sourceId.isEmpty()) {
            mapper.markScanSuccess(hospitalCode, chunkPath, entryCount);
        } else {
            mapper.markScanSuccessForSource(hospitalCode, chunkPath, entryCount, sourceId);
        }
    }

    @Override
    public void markScanFailure(String hospitalCode, String chunkPath) {
        assertChunkPath(hospitalCode, chunkPath);
        if (sourceId.isEmpty()) {
            mapper.markScanFailure(hospitalCode, chunkPath);
        } else {
            mapper.markScanFailureForSource(hospitalCode, chunkPath, sourceId);
        }
    }

    @Override
    public void markSplit(String hospitalCode, String chunkPath) {
        assertChunkPath(hospitalCode, chunkPath);
        if (sourceId.isEmpty()) {
            mapper.markSplit(hospitalCode, chunkPath);
        } else {
            mapper.markSplitForSource(hospitalCode, chunkPath, sourceId);
        }
    }

    @Override
    public void markFailed(String hospitalCode, String chunkPath) {
        assertChunkPath(hospitalCode, chunkPath);
        if (sourceId.isEmpty()) {
            mapper.markFailed(hospitalCode, chunkPath);
        } else {
            mapper.markFailedForSource(hospitalCode, chunkPath, sourceId);
        }
    }

    private static void assertChunkPath(String hospitalCode, String chunkPath) {
        if (hospitalCode == null || hospitalCode.trim().isEmpty()
                || chunkPath == null || chunkPath.trim().isEmpty()) {
            throw new ContractViolationException("块路径与医院编码不得为空: "
                    + hospitalCode + " / " + chunkPath);
        }
    }
}
