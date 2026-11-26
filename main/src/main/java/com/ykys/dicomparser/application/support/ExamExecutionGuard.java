package com.ykys.dicomparser.application.support;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 进程内检查执行防重（代码设计 10.3）：下载/注册两个命名空间，
 * 键形如 DOWNLOAD:&lt;domainId&gt;:&lt;pk&gt;。进入失败=同 JVM 已在处理，直接跳过；
 * 释放只能放在最外层 finally。不能解决两个 JVM 同时写的问题——
 * 部署必须保证"同一家医院、同一角色、同一时刻只有一个生产写者"。
 *
 * <p>租约强占（挂死加固，2026-09 旧链 8 月事故教训）：带租约重载下，同键持有
 * 超过租约时长（对齐 sync.retry.claim-lease）视为持有者已挂死——挂死线程
 * 永不返回 finally，进程内防线若永不放行，DB 租约到期后的接管永远被挡，
 * 检查将卡死到重启。正确性兜底=台账令牌 fencing：原持有者若苏醒，写库即撞
 * CLAIM_LOST 停写。租约必须由调用方在取得挂死证据（停滞看门狗零返回静默，
 * sync.retry.guard-preempt-quiet）后才传入；无证据时传 null=永不强占——
 * 占用时长本身区分不了健康长任务与挂死（2026-09-09 B08-0023 活锁教训），
 * 无租约重载（注册侧沿用）语义不变。
 */
@Component
public class ExamExecutionGuard {

    public enum Namespace {
        DOWNLOAD, REGISTER
    }

    /** 带租约进入结果：OCCUPIED=活持有未超租约；ENTERED=空位进入；PREEMPTED=持有超租约强占接管 */
    public enum EnterResult {
        ENTERED, OCCUPIED, PREEMPTED
    }

    private final Map<String, Slot> runningExamKeys = new ConcurrentHashMap<>();

    private static final class Slot {
        final String ownerToken;    // null=无租约重载进入（沿用无条件释放口径）
        final long enteredAtNanos;

        Slot(String ownerToken, long enteredAtNanos) {
            this.ownerToken = ownerToken;
            this.enteredAtNanos = enteredAtNanos;
        }
    }

    public boolean tryEnter(Namespace namespace, String domainId, Integer pk) {
        return enter(namespace + ":" + domainId + ":" + pk, null, null) == EnterResult.ENTERED;
    }

    public void exit(Namespace namespace, String domainId, Integer pk) {
        runningExamKeys.remove(namespace + ":" + domainId + ":" + pk);
    }

    public boolean isRunning(Namespace namespace, String domainId, Integer pk) {
        return runningExamKeys.containsKey(namespace + ":" + domainId + ":" + pk);
    }

    /** v6 台账作业键（6.1）：键形 DOWNLOAD:<hospitalCode>/<jobId>（scoped 形） */
    public boolean tryEnter(Namespace namespace, String jobScopedKey) {
        return enter(namespace + ":" + jobScopedKey, null, null) == EnterResult.ENTERED;
    }

    public void exit(Namespace namespace, String jobScopedKey) {
        runningExamKeys.remove(namespace + ":" + jobScopedKey);
    }

    public boolean isRunning(Namespace namespace, String jobScopedKey) {
        return runningExamKeys.containsKey(namespace + ":" + jobScopedKey);
    }

    /**
     * 带租约进入（挂死加固）：空位正常进入；活持有未超租约=OCCUPIED；
     * 持有超过租约=强占接管（PREEMPTED，新属主令牌替换旧条目）。
     * 配套释放必须用同令牌三参重载——挂死线程苏醒后旧令牌 exit 不会
     * 误删接管者条目。lease 为 null 时等价无租约口径（永不强占）。
     */
    public EnterResult tryEnterLeased(Namespace namespace, String jobScopedKey,
                                      String ownerToken, Duration lease) {
        return enter(namespace + ":" + jobScopedKey, ownerToken, lease);
    }

    /** 带属主令牌释放：仅当前条目属主匹配才删除（防挂死苏醒后误删接管者条目） */
    public void exit(Namespace namespace, String jobScopedKey, String ownerToken) {
        runningExamKeys.computeIfPresent(namespace + ":" + jobScopedKey, (k, slot) ->
                Objects.equals(slot.ownerToken, ownerToken) ? null : slot);
    }

    public int runningCount() {
        return runningExamKeys.size();
    }

    private EnterResult enter(String key, String ownerToken, Duration lease) {
        long now = System.nanoTime();
        Slot mine = new Slot(ownerToken, now);
        AtomicBoolean preempted = new AtomicBoolean(false);
        Slot stored = runningExamKeys.compute(key, (k, existing) -> {
            if (existing == null) {
                return mine;
            }
            if (lease != null && now - existing.enteredAtNanos >= lease.toNanos()) {
                preempted.set(true);
                return mine;
            }
            return existing;
        });
        if (stored != mine) {
            return EnterResult.OCCUPIED;
        }
        return preempted.get() ? EnterResult.PREEMPTED : EnterResult.ENTERED;
    }
}
