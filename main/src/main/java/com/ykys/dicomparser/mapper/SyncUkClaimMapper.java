package com.ykys.dicomparser.mapper;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.domain.model.UkClaimRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * uk 认领台账 sync_uk_claim 表 SQL 面（v3.68 uk 认领证据批）。
 * 只增不改：发布认领（发布事务内，与工件 FAILED+UK_CLAIMED 同进退）与
 * 事务 claimed-elsewhere（注册 complete 后由编排补记）两类写入；
 * no-op 出口与验证面按 job 读取。
 */
@DS("360")
@Mapper
public interface SyncUkClaimMapper {

    /** 批量落认领行：uk(job_id, sop) 撞键幂等（重试/复活重走不产生重复行） */
    int insertClaims(@Param("rows") List<UkClaimRecord> rows);

    /** 按 job 取全部认领行（no-op 出口验证、验证面认领感知） */
    List<UkClaimRecord> selectByJob(@Param("jobId") Long jobId);
}
