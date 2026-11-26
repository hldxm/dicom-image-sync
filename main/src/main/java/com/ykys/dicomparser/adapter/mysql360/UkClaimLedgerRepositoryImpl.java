package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.domain.model.UkClaimRecord;
import com.ykys.dicomparser.mapper.SyncUkClaimMapper;
import com.ykys.dicomparser.port.UkClaimLedgerRepository;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

/**
 * uk 认领台账 360 数据源实现（v3.68 uk 认领证据批）。
 */
@Component
public class UkClaimLedgerRepositoryImpl implements UkClaimLedgerRepository {

    private final SyncUkClaimMapper mapper;

    public UkClaimLedgerRepositoryImpl(SyncUkClaimMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void insertClaims(List<UkClaimRecord> claims) {
        if (claims == null || claims.isEmpty()) {
            return;
        }
        mapper.insertClaims(claims);
    }

    @Override
    public List<UkClaimRecord> findByJob(Long jobId) {
        List<UkClaimRecord> rows = mapper.selectByJob(jobId);
        return rows == null ? Collections.<UkClaimRecord>emptyList() : rows;
    }
}
