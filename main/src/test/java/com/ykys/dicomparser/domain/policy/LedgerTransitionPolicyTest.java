package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.SyncJobState;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 9.1 合法转移表契约：以文档状态图为独立预期源，
 * 遍历 14×14 全组合证明策略不存在表外可写转移；
 * 释放回边（9.2 失败矩阵）与复活边单列核对。
 */
class LedgerTransitionPolicyTest {

    private final LedgerTransitionPolicy policy = new LedgerTransitionPolicy();

    /** 9.1 状态图 + 9.2 释放回边的冻结边集（与文档逐边对应，任何增删都必须先改文档） */
    private static Map<SyncJobState, Set<SyncJobState>> frozenEdges() {
        Map<SyncJobState, Set<SyncJobState>> edges = new HashMap<>();
        put(edges, SyncJobState.DISCOVERED, SyncJobState.OBSERVING);
        put(edges, SyncJobState.DISCOVERED, SyncJobState.CANCELLED);
        put(edges, SyncJobState.OBSERVING, SyncJobState.READY);
        put(edges, SyncJobState.OBSERVING, SyncJobState.FTP_BLOCKED);
        put(edges, SyncJobState.OBSERVING, SyncJobState.EMPTY_SOURCE);
        put(edges, SyncJobState.READY, SyncJobState.TRANSFERRING);
        put(edges, SyncJobState.TRANSFERRING, SyncJobState.STAGED);
        put(edges, SyncJobState.TRANSFERRING, SyncJobState.READY);
        put(edges, SyncJobState.TRANSFERRING, SyncJobState.OBSERVING); // 在途持续空源回落观察（2026-09-12 复审 P3）
        put(edges, SyncJobState.TRANSFERRING, SyncJobState.UNPARSEABLE);
        put(edges, SyncJobState.TRANSFERRING, SyncJobState.QUARANTINED);
        put(edges, SyncJobState.TRANSFERRING, SyncJobState.REGISTERED); // 存量接管：无 DICOM 证据行（纯附件/其他现网文件）直接完成（2026-09-20 xxx5 切换批）
        put(edges, SyncJobState.STAGED, SyncJobState.REGISTERED); // 存量接管：STAGED 接管形态同口径
        put(edges, SyncJobState.APPENDING, SyncJobState.REGISTERED); // 存量接管：追加轮全部文件已有行集
        put(edges, SyncJobState.TRANSFERRING, SyncJobState.PARSED); // 存量接管二期：DICOM 行集齐备重建台账交注册链（2026-09-20，设计 v3.20）
        put(edges, SyncJobState.APPENDING, SyncJobState.PARSED); // 存量接管二期：追加轮行集齐备同交注册链
        put(edges, SyncJobState.STAGED, SyncJobState.PARSED);
        put(edges, SyncJobState.STAGED, SyncJobState.OBSERVING); // STAGED 接管遇持续空源同回落（2026-09-12 复审 P3）
        put(edges, SyncJobState.PARSED, SyncJobState.REGISTERING);
        put(edges, SyncJobState.REGISTERING, SyncJobState.REGISTERED);
        put(edges, SyncJobState.REGISTERING, SyncJobState.PARSED);
        put(edges, SyncJobState.REGISTERING, SyncJobState.QUARANTINED); // 注册防御终局（PR-V6c）
        put(edges, SyncJobState.REGISTERED, SyncJobState.APPENDING);
        put(edges, SyncJobState.APPENDING, SyncJobState.REGISTERING);
        put(edges, SyncJobState.APPENDING, SyncJobState.QUARANTINED); // 追加批确定性冲突终局（2026-09-10 审核）
        put(edges, SyncJobState.STAGED, SyncJobState.QUARANTINED); // 批内多 Study 证据终局（2026-09-20 存量接管复审 F1：STAGED 入口接管/复处理同判，段 4.5 的出发态此前无此边）
        put(edges, SyncJobState.APPENDING, SyncJobState.EMPTY_SOURCE); // 追加源被清空持续确认（2026-09-11 灰度审查）
        put(edges, SyncJobState.TRANSFERRING, SyncJobState.EMPTY_SOURCE); // 纯附件无可注册影像确认（2026-09-28 QUAR 裁决批；外审 FOUR-3 补录 2026-09-29，边集 30→31）
        put(edges, SyncJobState.FTP_BLOCKED, SyncJobState.OBSERVING);
        put(edges, SyncJobState.EMPTY_SOURCE, SyncJobState.OBSERVING);
        put(edges, SyncJobState.UNPARSEABLE, SyncJobState.OBSERVING);
        put(edges, SyncJobState.QUARANTINED, SyncJobState.APPENDING); // 登记面隔离的新文件追加通道（2026-10-13 外审 F1：注册侧裁决不阻断文件同步，指纹判别 QuarantineFacePolicy）
        return edges;
    }

    private static void put(Map<SyncJobState, Set<SyncJobState>> edges,
                            SyncJobState from, SyncJobState to) {
        edges.computeIfAbsent(from, k -> new HashSet<>()).add(to);
    }

    @Test
    void exactlyFourteenStates() {
        assertEquals(14, SyncJobState.values().length, "14 态是冻结值域");
    }

    @Test
    void exhaustiveMatrixMatchesFrozenEdges() {
        for (SyncJobState from : SyncJobState.values()) {
            for (SyncJobState to : SyncJobState.values()) {
                boolean expected = frozenEdges()
                        .getOrDefault(from, new HashSet<>()).contains(to);
                boolean actual = policy.isLegal(from, to);
                assertEquals(expected, actual,
                        () -> "转移 " + from + "->" + to + " 合法性与冻结边集不一致");
            }
        }
    }

    @Test
    void noSelfTransitionAnywhere() {
        for (SyncJobState state : SyncJobState.values()) {
            assertFalse(policy.isLegal(state, state),
                    "自转移非法（同态接管走 acquireLease，不产生状态转移）: " + state);
        }
    }

    @Test
    void assertLegalThrowsOnIllegalTransition() {
        assertThrows(ContractViolationException.class,
                () -> policy.assertLegal(SyncJobState.REGISTERED, SyncJobState.TRANSFERRING));
        assertThrows(ContractViolationException.class,
                () -> policy.assertLegal(SyncJobState.PARSED, SyncJobState.READY));
    }

    @Test
    void mainChainTransitionsAreLegal() {
        assertTrue(policy.isLegal(SyncJobState.DISCOVERED, SyncJobState.OBSERVING));
        assertTrue(policy.isLegal(SyncJobState.OBSERVING, SyncJobState.READY));
        assertTrue(policy.isLegal(SyncJobState.READY, SyncJobState.TRANSFERRING));
        assertTrue(policy.isLegal(SyncJobState.TRANSFERRING, SyncJobState.STAGED));
        assertTrue(policy.isLegal(SyncJobState.STAGED, SyncJobState.PARSED));
        assertTrue(policy.isLegal(SyncJobState.PARSED, SyncJobState.REGISTERING));
        assertTrue(policy.isLegal(SyncJobState.REGISTERING, SyncJobState.REGISTERED));
    }

    @Test
    void appendAndReleaseEdgesAreLegal() {
        // 追加链：REGISTERED→APPENDING→（同态租约完成下载发布）→REGISTERING
        assertTrue(policy.isLegal(SyncJobState.REGISTERED, SyncJobState.APPENDING));
        assertTrue(policy.isLegal(SyncJobState.APPENDING, SyncJobState.REGISTERING));
        // 追加批确定性冲突终局（混装外源/UID 冲突/确定性非法，2026-09-10 审核）
        assertTrue(policy.isLegal(SyncJobState.APPENDING, SyncJobState.QUARANTINED));
        // 追加源被清空持续确认（2026-09-11 灰度审查 P2-1）
        assertTrue(policy.isLegal(SyncJobState.APPENDING, SyncJobState.EMPTY_SOURCE));
        // 9.2 释放回边
        assertTrue(policy.isLegal(SyncJobState.TRANSFERRING, SyncJobState.READY));
        assertTrue(policy.isLegal(SyncJobState.REGISTERING, SyncJobState.PARSED));
        // 在途持续空源回落观察（2026-09-12 复审 P3）
        assertTrue(policy.isLegal(SyncJobState.TRANSFERRING, SyncJobState.OBSERVING));
        assertTrue(policy.isLegal(SyncJobState.STAGED, SyncJobState.OBSERVING));
        // 存量接管（2026-09-20 xxx5 切换批）：无 DICOM 证据行的整检查行集免重下直接完成
        assertTrue(policy.isLegal(SyncJobState.TRANSFERRING, SyncJobState.REGISTERED));
        assertTrue(policy.isLegal(SyncJobState.STAGED, SyncJobState.REGISTERED));
        assertTrue(policy.isLegal(SyncJobState.APPENDING, SyncJobState.REGISTERED));
        // 存量接管二期（设计 v3.20）：DICOM 行集齐备，重建台账后落 PARSED 交注册链核/补 Oracle
        assertTrue(policy.isLegal(SyncJobState.TRANSFERRING, SyncJobState.PARSED));
        assertTrue(policy.isLegal(SyncJobState.APPENDING, SyncJobState.PARSED));
    }

    @Test
    void revivalEdgesOnlyFromAutoRevivableTerminals() {
        assertTrue(policy.isLegal(SyncJobState.FTP_BLOCKED, SyncJobState.OBSERVING));
        assertTrue(policy.isLegal(SyncJobState.EMPTY_SOURCE, SyncJobState.OBSERVING));
        assertTrue(policy.isLegal(SyncJobState.UNPARSEABLE, SyncJobState.OBSERVING));
        // 人工态出边收紧（2026-10-13 外审 F1）：QUARANTINED 仅登记面指纹＋新文件
        // 证据才走 QUARANTINED→APPENDING（转移表只保边合法性，证据判别在
        // SnapshotDiffService/LedgerUpsertService）；CANCELLED 仍只能人工 reviveTerminal
        assertEquals(java.util.Collections.singleton(SyncJobState.APPENDING),
                policy.legalTargets(SyncJobState.QUARANTINED));
        assertTrue(policy.legalTargets(SyncJobState.CANCELLED).isEmpty());
    }

    @Test
    void stateClassificationMatchesNineDotOne() {
        // 终态五枚
        Set<SyncJobState> terminals = new HashSet<>();
        for (SyncJobState state : SyncJobState.values()) {
            if (state.isTerminal()) {
                terminals.add(state);
            }
        }
        assertEquals(new HashSet<>(java.util.Arrays.asList(
                SyncJobState.FTP_BLOCKED, SyncJobState.EMPTY_SOURCE,
                SyncJobState.UNPARSEABLE, SyncJobState.QUARANTINED,
                SyncJobState.CANCELLED)), terminals);
        // REGISTERED 不是终态（仍可 APPENDING）；可自动复活 = 终态 - 人工两枚
        assertFalse(SyncJobState.REGISTERED.isTerminal());
        assertFalse(SyncJobState.QUARANTINED.isAutoRevivable());
        assertFalse(SyncJobState.CANCELLED.isAutoRevivable());
        assertTrue(SyncJobState.FTP_BLOCKED.isAutoRevivable());
        // 停靠态五枚（同态接管范围）
        Set<SyncJobState> parked = new HashSet<>();
        for (SyncJobState state : SyncJobState.values()) {
            if (state.isParkedWorkState()) {
                parked.add(state);
            }
        }
        assertEquals(new HashSet<>(java.util.Arrays.asList(
                SyncJobState.OBSERVING, SyncJobState.TRANSFERRING, SyncJobState.STAGED,
                SyncJobState.APPENDING, SyncJobState.REGISTERING)), parked);
    }

    @Test
    void chineseLabelsAreNonEmpty() {
        for (SyncJobState state : SyncJobState.values()) {
            assertFalse(state.chineseLabel().isEmpty(),
                    "运维口径要求固定中文: " + state);
        }
    }
}
