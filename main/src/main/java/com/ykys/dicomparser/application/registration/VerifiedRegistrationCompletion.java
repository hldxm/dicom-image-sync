package com.ykys.dicomparser.application.registration;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.port.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

/** Oracle 注册已提交后，360 完成状态、复用台账及完成审计在同一事务落库。 */
@Service
@DS("360")
public class VerifiedRegistrationCompletion {
    private final SyncJobRepository jobs;
    private final SyncEventRepository events;
    private final UkClaimLedgerRepository claims;

    public VerifiedRegistrationCompletion(SyncJobRepository jobs, SyncEventRepository events,
                                          UkClaimLedgerRepository claims) {
        this.jobs = jobs;
        this.events = events;
        this.claims = claims;
    }

    @Transactional(rollbackFor = Exception.class)
    public String complete(SyncJob job, RegistrationPlan plan, RegistrationResult result) {
        Set<String> reused = new LinkedHashSet<>(result.getClaimedSopInstanceUids());
        Map<String, Image> expected = new LinkedHashMap<>();
        for (Image image : plan.getImages()) expected.put(image.getSopInstanceUid(), image);
        if (!result.isComplete() || expected.isEmpty() || !expected.keySet().containsAll(reused)
                || expected.size() != plan.getImages().size()
                || expected.size() != plan.getExpectedImageCount()
                || result.getExpectedImageCount() != expected.size()
                || result.getConfirmedImageCount() != expected.size()
                || result.getExpectedSeriesCount() != plan.getExpectedSeriesCount()
                || result.getConfirmedSeriesCount() != plan.getExpectedSeriesCount()) {
            throw new IllegalStateException("Oracle 登记结果与计划不完整，不得完成任务");
        }
        String message = "注册完成（已登记复用 " + reused.size() + "，本轮补齐 "
                + (expected.size() - reused.size()) + "）";
        StateTransitionResult moved = jobs.compareAndSetState(job.getId(), SyncJobState.REGISTERING,
                SyncJobState.REGISTERED, job.getClaimToken(), message, true);
        if (moved != StateTransitionResult.SUCCEEDED) {
            throw new ClaimLostException(moved == StateTransitionResult.ALREADY_SAME
                    ? StateTransitionResult.STATUS_CHANGED : moved, "登记完成 CAS 未取得本轮转移");
        }
        List<UkClaimRecord> records = new ArrayList<>();
        for (String sop : reused) {
            records.add(new UkClaimRecord(job.getId(), expected.get(sop).getDocumentPath(), sop, null));
        }
        if (!records.isEmpty()) {
            claims.insertClaims(records);
            events.record(job.getId(), job.getHospitalCode(), SyncEventTypes.REGISTRATION_EXISTING_REUSED,
                    "outcome=completed reused=" + reused.size() + " registered=" + expected.size()
                            + " filled=" + (expected.size() - reused.size()));
        }
        return message;
    }
}
