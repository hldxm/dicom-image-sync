package com.ykys.dicomparser.domain.policy;

/**
 * QUARANTINED 隔离面判别（2026-10-13 外审 F1）：终局消息指纹分「登记面」
 * 「下载面」两族。登记面=文件本体已发布（image360 行集在库）、卡点只在
 * Oracle 登记/注册防御裁决——三表弃用口径下登记属下游环节，注册侧裁决
 * 不得阻断文件同步（下载零容忍）：该族作业源端新增文件时发现层送
 * changed、落账侧 CAS QUARANTINED→APPENDING 走既有追加机器继续同步
 * （新文件处理与已发布件跳过由存量接管/REUSE 机器承载，注册重试撞同一
 * 裁决回 QUAR 有界——无新文件即不再触发）。下载面=文件本体未入库
 * （目录归属冲突/确定性解析非法/数据冲突连击等），无在库证据、追加只会
 * 撞同一冲突，维持人工扣押（manuallyHeld）。
 *
 * <p>指纹=sync_job.message 稳定前缀，产点一一对应：RegistrationExamService
 * 三处（Oracle 契约冲突、uk 认领台账缺失、uk 认领 Oracle 证据不足）＋
 * RegistrationPlanFactory 防御终局三处（台账未绑 Study UID 而行集已发布、
 * series_instance_uid 长度非法、认领工件存在但登记计划为空）。改动这些
 * 文案必须同步本表。正向白名单口径：不在表内=下载面，保守扣押。
 *
 * <p>与 monitor 侧 QuarClassification 的「数据冲突连续」在库证据二分
 * （细节带 image360 唯一索引冲突 / outside the configured storage root
 * 归登记面计成功）刻意不互相看齐（2026-10-16 外审 R9 勘误）：本表的
 * 复活通道前提是「已发布件由存量接管/复用机器跳过」——两族的文件从未
 * 经本链发布成（无 replica 行可跳过，reusableReplicas 只认本作业已验证
 * 副本；身份机器活跃院又整段旁路存量接管），prepare/publish 对根外规范
 * 路径与同 SOP 在库行按确定性冲突硬终局，贸然入表只会把静态扣押变成
 * 「整目录重下→再撞同一冲突→回 QUAR」的烧流量空转，新文件仍永不成。
 * 两族目录的新文件在人工处置前不同步是已知缺口（下载零容忍红线），
 * 由 SnapshotDiffService 扣押分支逐轮聚合 WARN 留痕；根治须按外审 R9
 * 持久化逐文件在库证据并让 prepare/publish 放行在库件，届时才可入表。
 */
public final class QuarantineFacePolicy {

    private static final String[] REGISTRATION_FACE_PREFIXES = {
            "Oracle 契约冲突，转人工裁决",
            "uk 认领台账缺失",
            "uk 认领 Oracle 证据不足",
            "台账未绑定Study UID而行集已发布",
            "series_instance_uid 长度非法",
            "认领工件存在但登记计划为空",
    };

    private QuarantineFacePolicy() {
    }

    /** 登记面隔离判别：消息命中任一注册侧指纹前缀即登记面；null/空/未命中=下载面保守扣押 */
    public static boolean isRegistrationFace(String quarantineMessage) {
        if (quarantineMessage == null || quarantineMessage.isEmpty()) {
            return false;
        }
        for (String prefix : REGISTRATION_FACE_PREFIXES) {
            if (quarantineMessage.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
