package com.ykys.dicomparser.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 全局重试确认参数（代码设计 13 章配置结构 sync.retry.*）。
 * 数值为代码设计示例值，生产值须按现网配置与容量基线确定。
 * 各医院窗口（series-wait-window 等）在 HospitalProfile，不在本类。
 */
@Data
@Component
@ConfigurationProperties(prefix = "sync.retry")
public class SyncRetryProperties {

    /** 确定性坏文件初始退避 */
    private Duration deterministicFailureInitialBackoff = Duration.ofMinutes(30);

    /** 确定性坏文件退避上限（源端持续变化升级时也用此上限） */
    private Duration deterministicFailureMaxBackoff = Duration.ofHours(24);

    /** 确定性失败连续达到该次数后持续告警 */
    private int deterministicFailureAlertAfter = 3;

    /**
     * 确定性失败连续达到该次数后转 QUARANTINED 人工裁决（PR-V6c，测试集 D 族：
     * 内容冲突/损坏/多候选重试永无成功，只退避会无限振荡——D05 实测 35 次不停）。
     * 间歇成功会清零计数（clearCounter），不误杀"还在传"的目录。
     */
    private int deterministicFailureQuarantineAfter = 5;

    /** DWD Series 缺失连续确认次数 */
    private int missingSeriesConfirmations = 3;

    private Duration missingSeriesConfirmationMinSpan = Duration.ofMinutes(30);

    /** DWD Study 缺失连续确认次数 */
    private int missingStudyConfirmations = 3;

    private Duration missingStudyConfirmationMinSpan = Duration.ofMinutes(30);

    /** 源端空目录连续确认次数 */
    private int emptySourceConfirmations = 3;

    /**
     * 源删悬行除名确认次数：追加轮连续 N 次成功快照均无该 PENDING 文件才落
     * FAILED（SOURCE_VANISHED），且须同时满足最小跨度（见下方 MinSpan）。
     * FTP 列目录失败不算观察证据（段 1 已先行返回）。医院侧删错回放的窗口
     * 由次数×跨度覆盖，期间悬行照常占住完成判据（不除名不落终态）。
     */
    private int sourceVanishConfirmations = 3;

    /**
     * 源删悬行除名最小时间跨度（2026-09-28 防抖解耦）：次数足够但跨度不足
     * 时继续等。完成即补位/到期参与调度令追加轮可高频重入，纯次数判据的
     * 防抖窗随调度节奏伸缩（原 3×2min≈4min 可缩到秒级）；跨度下限把窗口
     * 钉住，不依赖调度节奏。缺省 5min 对齐原节奏略保守；进程内首见计时，
     * 重启即重新累计（保守方向，不误放行）。
     */
    private Duration sourceVanishConfirmationMinSpan = Duration.ofMinutes(5);

    private Duration emptySourceConfirmationMinSpan = Duration.ofMinutes(30);

    /** FTP 端点持续故障连续确认次数 */
    private int ftpOutageConfirmations = 6;

    private Duration ftpOutageConfirmationMinSpan = Duration.ofHours(2);

    /** 部分 Series 缺图连续确认次数（单次确认：时间维度由等待窗口负责，查询异常不计数已挡脏读） */
    private int partialSeriesConfirmations = 1;

    /** 单次确认下跨度恒为 0，保留键位兼容显式配置 */
    private Duration partialSeriesConfirmationMinSpan = Duration.ZERO;

    /**
     * 源端持续变化终局次数门（2026-10-19 xxx1 领取窗饿死批）：前后快照持续
     * 不一致的连续观察达到该次数且跨度达 sourceChurnQuarantineMinSpan，
     * 终态 QUARANTINED 转人工裁决——只升级告警+退避封顶 24h 会让作业
     * READY↔TRANSFERRING 无限振荡（xxx1 801 行 9-08 老池打转 41 天、
     * 堵死深取窗致 185 万 DISCOVERED 零下载实证）。任一稳定观察清零重计；
     * 医院恢复稳定后 SQL 复位可重开。进程内计数，重启重新累计（保守方向）。
     */
    private int sourceChurnQuarantineAfter = 8;

    /**
     * 源端持续变化终局最小跨度：次数足够但跨度不足继续等（防调度节奏抖动
     * 凑次数）。缺省 12h 远大于健康上传窗（大检查整目录连传数小时的两扫
     * 差异属正常），不及此跨度的持续变化只升级不终局。
     */
    private Duration sourceChurnQuarantineMinSpan = Duration.ofHours(12);

    /**
     * 进程内观察台账保留时长（小时）：须为最长确认跨度与源端持续变化终局
     * 累计窗（次数门 × 退避帽 24h，跨度可达数日）的安全倍数——24h 保留会
     * 恰好掐断 24h 退避帽节奏下的 SOURCE_UNSTABLE 计数累计（2026-10-19 批）。
     */
    private int observationRetentionHours = 72;

    /** 台账工作段租约时长：到期未完成即允许同态接管（崩溃恢复，6.1） */
    private Duration claimLease = Duration.ofMinutes(30);

    /**
     * 下载停滞看门狗静默阈值（挂死加固）：在途>0 且无任何 worker 返回超过
     * 此时长 → download.dispatch-stalled 独立事件。默认对齐 claim-lease
     * （系统认定的最长无进展刻度）；失败/异常/领取未命中都算"活着"，
     * 零返回才是挂死特征，正常负载不会触及。
     */
    private Duration downloadStalledQuiet = Duration.ofMinutes(30);

    /**
     * 防重位/院并发强占门禁静默阈值（挂死加固 P0 修复，2026-09-09 B08-0023
     * 活锁教训）：仅当在途>0 且自上次任一 worker 返回起超过此时长（零返回
     * 证据）才允许按 claim-lease 强占回收；未超时传 null 租约=永不强占的
     * 旧语义。健康长任务（单检查传输超 claim-lease）不因占用时长被误判。
     * 缺省远大于 download-stalled-quiet：强占是兜底不是主疗法（主疗法=按
     * 告警重启进程），2h 覆盖任何健康单检查。
     */
    private Duration guardPreemptQuiet = Duration.ofHours(2);

    /**
     * 最终路径锁单路径等待上限（FinalPathGuard.acquireAll tryLock 超时）：
     * 发布期持锁通常毫秒级，等待超时=持锁线程疑似停滞，抛异常整批退避让路
     * ——不设上限时一个停滞线程会把同池等待方全部无限串行化。缺省 60s
     * 远大于正常发布窗口，正常负载不触及。
     */
    private Duration finalPathLockTimeout = Duration.ofSeconds(60);
}
