package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.UkClaimRecord;

import java.util.List;

/**
 * uk 认领台账 port（v3.68 uk 认领证据批）：认领映射的持久化面。
 * 写点两处——发布事务内（与工件 FAILED+UK_CLAIMED 同进退）＋注册编排
 * （事务 claimed-elsewhere 结果补记）；读点两处——no-op 出口的 Oracle
 * 对手资产在场验证＋验证面认领感知（即时/周期复核共用）。
 */
public interface UkClaimLedgerRepository {

    void insertClaims(List<UkClaimRecord> claims);

    List<UkClaimRecord> findByJob(Long jobId);
}
