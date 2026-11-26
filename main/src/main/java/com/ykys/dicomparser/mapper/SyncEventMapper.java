package com.ykys.dicomparser.mapper;

import com.baomidou.dynamic.datasource.annotation.DS;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 台账事件时间线（代码设计 8.2，PR-V1）。只追加：本 Mapper 不提供任何 UPDATE/DELETE。
 */
@DS("360")
@Mapper
public interface SyncEventMapper {

    /** 医院级事件 jobId 传 null；detail 已由仓储层截断脱敏 */
    int insert(@Param("jobId") Long jobId,
               @Param("hospitalCode") String hospitalCode,
               @Param("eventType") String eventType,
               @Param("detail") String detail);
}
