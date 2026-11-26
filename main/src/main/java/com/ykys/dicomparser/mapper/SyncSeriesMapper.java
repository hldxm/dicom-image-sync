package com.ykys.dicomparser.mapper;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 台账 sync_series 表 SQL 面（代码设计 4.7/8.2，PR-V4）。
 * 只增不改：uk(job_id, series_instance_uid) 冲突时整行跳过
 * （同 UID 字段一致性已在解析段 SeriesCandidateIndex 把关，首写即终值）。
 */
@DS("360")
@Mapper
public interface SyncSeriesMapper {

    /** 批量落归属行（发布事务内）；ON DUPLICATE KEY 全列 no-op */
    int upsertBatch(@Param("jobId") Long jobId,
                    @Param("rows") List<ParsedSeriesMetadata> rows);

    /** 该检查的全部 Series 归属行，按 series_instance_uid 排序（计划行集顺序稳定） */
    List<ParsedSeriesMetadata> selectByJobId(@Param("jobId") Long jobId);
}
