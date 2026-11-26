package com.ykys.dicomparser.mapper;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.domain.model.ScanChunk;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 分块扫描块状态（sync_scan_chunk，v6.1）。块级跳过/和解/劈分以本表为准；
 * 行由 ensureChunk 幂等建出后只 UPDATE 不 DELETE（账号无删除权限）。
 */
@DS("360")
@Mapper
public interface ScanChunkMapper {

    default List<ScanChunk> selectByHospital(String hospitalCode) {
        return selectByHospitalForSource(hospitalCode, "");
    }

    List<ScanChunk> selectByHospitalForSource(@Param("hospitalCode") String hospitalCode, @Param("sourceId") String sourceId);

    /** 幂等建块：已存在则不动（ON DUPLICATE no-op） */
    default int ensureChunk(String hospitalCode,
                    String chunkPath,
                    int chunkDepth) {
        return ensureChunkForSource(hospitalCode, chunkPath, chunkDepth, "");
    }

    int ensureChunkForSource(@Param("hospitalCode") String hospitalCode,
                    @Param("chunkPath") String chunkPath,
                    @Param("chunkDepth") int chunkDepth, @Param("sourceId") String sourceId);

    /** 成功：成功水位+条目数入账，失败计数清零（对称退避语义） */
    default int markScanSuccess(String hospitalCode,
                        String chunkPath,
                        int entryCount) {
        return markScanSuccessForSource(hospitalCode, chunkPath, entryCount, "");
    }

    int markScanSuccessForSource(@Param("hospitalCode") String hospitalCode,
                        @Param("chunkPath") String chunkPath,
                        @Param("entryCount") int entryCount, @Param("sourceId") String sourceId);

    /** 失败：last_scan_at 推进 + fail_count 加一（状态保持 PENDING，和解队列自然限流重试）；
     *  含 status != 'SPLIT' 防御——退役块计数写回永无清零路径（2026-09-23 外审 P2） */
    default int markScanFailure(String hospitalCode,
                        String chunkPath) {
        return markScanFailureForSource(hospitalCode, chunkPath, "");
    }

    int markScanFailureForSource(@Param("hospitalCode") String hospitalCode,
                        @Param("chunkPath") String chunkPath, @Param("sourceId") String sourceId);

    /** 劈分：本块退役（枚举见 SPLIT 即下钻子目录），子块由调用方 ensure；
     *  退役同时清零失败计数——SPLIT 为终态、成功清零路径不会再命中父块 */
    default int markSplit(String hospitalCode,
                  String chunkPath) {
        return markSplitForSource(hospitalCode, chunkPath, "");
    }

    int markSplitForSource(@Param("hospitalCode") String hospitalCode,
                  @Param("chunkPath") String chunkPath, @Param("sourceId") String sourceId);

    /** 终态失败：检查层单块仍超限，等人工复位（UPDATE status='PENDING'） */
    default int markFailed(String hospitalCode,
                   String chunkPath) {
        return markFailedForSource(hospitalCode, chunkPath, "");
    }

    int markFailedForSource(@Param("hospitalCode") String hospitalCode,
                   @Param("chunkPath") String chunkPath, @Param("sourceId") String sourceId);
}
