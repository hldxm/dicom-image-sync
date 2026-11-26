package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.entity.*;
import com.ykys.dicomparser.port.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VerifiedRegistrationCompletionTest {
    private final SyncJobRepository jobs = mock(SyncJobRepository.class);
    private final SyncEventRepository events = mock(SyncEventRepository.class);
    private final UkClaimLedgerRepository claims = mock(UkClaimLedgerRepository.class);
    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private VerifiedRegistrationCompletion completion;
    private SyncJob job;
    private RegistrationPlan plan;
    private final RegistrationResult result = RegistrationResult.complete(1, 2, 1, 2, Collections.singletonList("old"));

    @BeforeEach void setup() {
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ProxyFactory proxy = new ProxyFactory(new VerifiedRegistrationCompletion(jobs, events, claims));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(tx, new AnnotationTransactionAttributeSource()));
        completion = (VerifiedRegistrationCompletion) proxy.getProxy();
        job = new SyncJob(); job.setId(1L); job.setHospitalCode("xxx5_ct");
        job.setState("REGISTERING"); job.setClaimToken("token");
        when(jobs.compareAndSetState(anyLong(), any(), any(), any(), any(), eq(true)))
                .thenReturn(StateTransitionResult.SUCCEEDED);
        Image old = new Image(); old.setSopInstanceUid("old"); old.setDocumentPath("old/path");
        Image fresh = new Image(); fresh.setSopInstanceUid("new"); fresh.setDocumentPath("new/path");
        plan = new RegistrationPlan(new Study(), Collections.singletonList(new Series()), Arrays.asList(old, fresh),
                1, 2, new StudyJobKey("xxx5_ct", "root", 1L));
    }

    @Test void claimsAuditAndStateCommitTogether() {
        String message = completion.complete(job, plan, result);
        org.mockito.InOrder order = inOrder(jobs, claims, events, tx);
        order.verify(tx).getTransaction(any());
        order.verify(jobs).compareAndSetState(1L, SyncJobState.REGISTERING, SyncJobState.REGISTERED, "token", message, true);
        order.verify(claims).insertClaims(argThat(rows -> rows.size() == 1 && "old".equals(rows.get(0).getSopInstanceUid())));
        order.verify(events).record(1L, "xxx5_ct", SyncEventTypes.REGISTRATION_EXISTING_REUSED,
                "outcome=completed reused=1 registered=2 filled=1");
        order.verify(tx).commit(any());
        assertEquals("REGISTERING", job.getState()); assertEquals("token", job.getClaimToken());
    }

    @Test void claimWriteFailureRollsBackCompletion() {
        doThrow(new IllegalStateException("claim insert failed")).when(claims).insertClaims(anyList());
        assertThrows(IllegalStateException.class, () -> completion.complete(job, plan, result));
        verify(tx).rollback(any()); verify(tx, never()).commit(any()); verifyNoInteractions(events);
    }

    @Test void auditFailureRollsBackCompletion() {
        doThrow(new IllegalStateException("event insert failed")).when(events).record(any(), any(), any(), any());
        assertThrows(IllegalStateException.class, () -> completion.complete(job, plan, result));
        verify(tx).rollback(any()); verify(tx, never()).commit(any());
    }

    @Test void lostOrAlreadyCompletedCasDoesNotCreateCompletionAudit() {
        for (StateTransitionResult moved : Arrays.asList(StateTransitionResult.CLAIM_LOST, StateTransitionResult.ALREADY_SAME)) {
            when(jobs.compareAndSetState(anyLong(), any(), any(), any(), any(), eq(true))).thenReturn(moved);
            assertThrows(ClaimLostException.class, () -> completion.complete(job, plan, result));
        }
        verifyNoInteractions(claims, events); verify(tx, times(2)).rollback(any());
    }

    @Test void incompleteOracleResultCannotChangeState() {
        assertThrows(IllegalStateException.class, () -> completion.complete(job, plan,
                RegistrationResult.complete(1, 2, 1, 1, Collections.singletonList("old"))));
        verifyNoInteractions(jobs, claims, events); verify(tx).rollback(any());
    }
}
