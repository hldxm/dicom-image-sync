package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.SyncJobState;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 台账合法转移表（代码设计 9.1 状态图 + 9.2 失败矩阵的"释放回"边）。
 * 冻结契约：任何写入方的状态转移都必须先过本策略；
 * 单元测试遍历 14×14 全组合证明不存在表外可写转移。
 *
 * <p>领取语义（9.1 领取与围栏）：
 * 移动式领取（tryClaim）= DISCOVERED→OBSERVING、READY→TRANSFERRING、
 * PARSED→REGISTERING；同态接管（acquireLease）= OBSERVING/TRANSFERRING/STAGED/
 * APPENDING/REGISTERING 崩溃后租约过期重新领取，不产生状态转移。
 * APPENDING 的下载工作在 APPENDING 状态内完成（同态租约），
 * 追加发布事务 CAS 直接 APPENDING→REGISTERING 交还注册队列——即状态图原边。
 */
@Component
public class LedgerTransitionPolicy {

    private static final Map<SyncJobState, Set<SyncJobState>> LEGAL = build();

    private static Map<SyncJobState, Set<SyncJobState>> build() {
        Map<SyncJobState, Set<SyncJobState>> map = new EnumMap<>(SyncJobState.class);
        // ===== 9.1 状态图主干 =====
        edge(map, SyncJobState.DISCOVERED, SyncJobState.OBSERVING);      // 下载段首次领取观察
        edge(map, SyncJobState.OBSERVING, SyncJobState.READY);           // 双扫描判稳放行
        edge(map, SyncJobState.READY, SyncJobState.TRANSFERRING);        // 领取下载
        edge(map, SyncJobState.TRANSFERRING, SyncJobState.STAGED);       // 暂存完成 + 二扫一致
        edge(map, SyncJobState.STAGED, SyncJobState.PARSED);             // 发布事务（image360 同事务）
        edge(map, SyncJobState.PARSED, SyncJobState.REGISTERING);        // 静默窗口到期领取
        edge(map, SyncJobState.REGISTERING, SyncJobState.REGISTERED);    // Oracle 提交
        edge(map, SyncJobState.REGISTERED, SyncJobState.APPENDING);      // 发现层 diff 出新文件
        edge(map, SyncJobState.APPENDING, SyncJobState.REGISTERING);     // 追加发布后回注册队列
        // ===== 终态入口 =====
        edge(map, SyncJobState.OBSERVING, SyncJobState.FTP_BLOCKED);     // 攒证据（缺省 6 次 / 2h）
        edge(map, SyncJobState.OBSERVING, SyncJobState.EMPTY_SOURCE);    // 空源持续确认
        edge(map, SyncJobState.APPENDING, SyncJobState.EMPTY_SOURCE);    // 追加源被清空持续确认（2026-09-11 灰度审查 P2-1）
        edge(map, SyncJobState.TRANSFERRING, SyncJobState.EMPTY_SOURCE); // 纯附件目录无可注册影像确认（2026-09-28 QUAR 裁决批；外审 FOUR-3 补录 2026-09-29：写侧先建、本表漏列致真实仓储 assertLegal 必炸）
        edge(map, SyncJobState.TRANSFERRING, SyncJobState.UNPARSEABLE);  // SOP_EMPTY / SERIES_UID_INVALID / CORRUPT
        edge(map, SyncJobState.TRANSFERRING, SyncJobState.QUARANTINED);  // 内容冲突等需人工
        edge(map, SyncJobState.REGISTERING, SyncJobState.QUARANTINED);   // 注册防御终局（PR-V6c：已发布但判确定性非法）
        edge(map, SyncJobState.APPENDING, SyncJobState.QUARANTINED);     // 追加批确定性冲突终局（混装外源/UID 冲突/确定性非法）
        edge(map, SyncJobState.STAGED, SyncJobState.QUARANTINED);        // 批内多 Study 证据终局（2026-09-20 存量接管复审 F1：STAGED 入口接管/复处理同判，段 4.5 的 job.stateEnum() 出发点此前无此边）
        edge(map, SyncJobState.TRANSFERRING, SyncJobState.REGISTERED);   // 存量接管：整检查行集齐备但无 DICOM 证据行（纯附件/其他现网文件，注册链无可注册对象）直接完成（2026-09-20 xxx5 切换批）
        edge(map, SyncJobState.STAGED, SyncJobState.REGISTERED);         // 存量接管：STAGED 接管形态同口径（旧链行集在、本链暂存无增量价值）
        edge(map, SyncJobState.APPENDING, SyncJobState.REGISTERED);      // 存量接管：追加轮全部文件已有行集（F-06 注记的不可达分支收口）
        edge(map, SyncJobState.TRANSFERRING, SyncJobState.PARSED);       // 存量接管二期：整检查 DICOM 行集齐备，重建台账后交注册链核/补 Oracle（2026-09-20，设计 v3.20）
        edge(map, SyncJobState.APPENDING, SyncJobState.PARSED);          // 存量接管二期：追加轮行集齐备同交注册链
        edge(map, SyncJobState.DISCOVERED, SyncJobState.CANCELLED);      // 人工取消
        // ===== 9.2 失败矩阵的释放回边（状态图省略未画） =====
        edge(map, SyncJobState.TRANSFERRING, SyncJobState.READY);        // 下载/暂时解析失败释放
        edge(map, SyncJobState.TRANSFERRING, SyncJobState.OBSERVING);    // 在途持续空源回落观察（2026-09-12 复审 P3：READY↔TRANSFERRING 循环重置跨度锚，终局判据循环内不可达）
        edge(map, SyncJobState.STAGED, SyncJobState.OBSERVING);          // STAGED 接管遇持续空源同回落（终局门禁不含 STAGED，原地循环无界）
        edge(map, SyncJobState.REGISTERING, SyncJobState.PARSED);        // Oracle 失败释放回
        // ===== 终态自动复活 =====
        edge(map, SyncJobState.FTP_BLOCKED, SyncJobState.OBSERVING);
        edge(map, SyncJobState.EMPTY_SOURCE, SyncJobState.OBSERVING);
        edge(map, SyncJobState.UNPARSEABLE, SyncJobState.OBSERVING);
        // ===== 登记面隔离的新文件追加通道（2026-10-13 外审 F1）=====
        // 注册侧裁决（Oracle 契约冲突/uk 认领/注册防御终局）卡的是登记不是
        // 文件同步：指纹命中 QuarantineFacePolicy 且源端有新文件才走
        // （发现层 diff 筛证据、落账侧 CAS），RevivalPolicy 自动复活面仍不含 QUAR
        edge(map, SyncJobState.QUARANTINED, SyncJobState.APPENDING);
        return Collections.unmodifiableMap(map);
    }

    private static void edge(Map<SyncJobState, Set<SyncJobState>> map,
                             SyncJobState from, SyncJobState to) {
        map.computeIfAbsent(from, k -> EnumSet.noneOf(SyncJobState.class)).add(to);
    }

    public boolean isLegal(SyncJobState from, SyncJobState to) {
        Set<SyncJobState> targets = LEGAL.get(from);
        return targets != null && targets.contains(to);
    }

    /** 非法转移直接炸（契约违规），调用方不需要再兜底判断 */
    public void assertLegal(SyncJobState from, SyncJobState to) {
        if (!isLegal(from, to)) {
            throw new ContractViolationException(
                    "非法台账状态转移: " + from + " -> " + to);
        }
    }

    public Set<SyncJobState> legalTargets(SyncJobState from) {
        Set<SyncJobState> targets = LEGAL.get(from);
        return targets == null
                ? Collections.emptySet()
                : Collections.unmodifiableSet(targets);
    }
}
