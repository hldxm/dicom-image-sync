package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.domain.model.SyncJobState;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 9.1 终态自动复活契约：证据口径（FTP_BLOCKED=扫描可达、
 * EMPTY_SOURCE/UNPARSEABLE=出现新文件）与人工态永不自动复活。
 */
class RevivalPolicyTest {

    private final RevivalPolicy policy = new RevivalPolicy();

    @Test
    void ftpBlockedRevivesOnlyWhenReachable() {
        Optional<RevivalPolicy.RevivalDecision> revived =
                policy.evaluateAutoRevival(SyncJobState.FTP_BLOCKED, true, false);
        assertTrue(revived.isPresent());
        assertEquals(SyncJobState.OBSERVING, revived.get().getTargetState());

        assertFalse(policy.evaluateAutoRevival(SyncJobState.FTP_BLOCKED, false, true).isPresent(),
                "FTP 仍不可达：无证据不复活，新文件不算 FTP 恢复证据");
    }

    @Test
    void emptySourceAndUnparseableReviveOnNewFiles() {
        for (SyncJobState terminal : new SyncJobState[]{
                SyncJobState.EMPTY_SOURCE, SyncJobState.UNPARSEABLE}) {
            Optional<RevivalPolicy.RevivalDecision> revived =
                    policy.evaluateAutoRevival(terminal, false, true);
            assertTrue(revived.isPresent(), terminal + " 出现新文件应复活");
            assertEquals(SyncJobState.OBSERVING, revived.get().getTargetState());

            assertFalse(policy.evaluateAutoRevival(terminal, true, false).isPresent(),
                    terminal + " 无新文件：仅 FTP 可达不足以复活");
        }
    }

    @Test
    void manualOnlyTerminalsNeverAutoRevive() {
        for (SyncJobState terminal : new SyncJobState[]{
                SyncJobState.QUARANTINED, SyncJobState.CANCELLED}) {
            assertFalse(policy.evaluateAutoRevival(terminal, true, true).isPresent(),
                    terminal + " 必须人工解除，证据再足也不自动复活");
            assertFalse(policy.isAutoRevivable(terminal));
        }
    }

    @Test
    void nonTerminalStatesAreNotRevivalCandidates() {
        for (SyncJobState state : SyncJobState.values()) {
            if (!state.isTerminal()) {
                assertFalse(policy.evaluateAutoRevival(state, true, true).isPresent(),
                        "复活只针对终态: " + state);
            }
        }
    }

    @Test
    void nullInputsAreSafe() {
        assertFalse(policy.isAutoRevivable(null));
        assertFalse(policy.evaluateAutoRevival(null, true, true).isPresent());
    }
}
