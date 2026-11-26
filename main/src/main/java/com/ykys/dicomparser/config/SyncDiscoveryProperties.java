package com.ykys.dicomparser.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * FTP 直扫发现层配置（代码设计 4.4 / 11.2，PR-V2）。
 * 默认全关零行为启动——影子期逐院在 sync.hospitals.<code>.discovery 开闸。
 * cron 占位在 ScanScheduler 的 @Scheduled（缺省每 5 分钟错峰分钟位）。
 */
@Component
@ConfigurationProperties(prefix = "sync.discovery")
public class SyncDiscoveryProperties {

    /** 发现层总开关（false = 调度器直接返回，逐院 discovery 配置不生效） */
    private boolean enabled = false;

    /** 调度开关（总开关开着时可单独停调度，排空/维护用） */
    private boolean schedulerEnabled = true;

    /** 扫描线程池大小（core=max）：每院一轮一个任务，多院共享小池时院间排队
     *  饿死存量走树（9-15 九院全开首夜 xxx1 一夜仅 +2 块）。缺省 2；配 ≈ 院数
     *  即院间不再互相排队；每院单连接礼貌不变（同院在途守卫不经过线程池）；
     *  <=0 回落缺省 */
    private int scanPoolSize = 2;

    /** 单块扫描条目上限（v6.1）：超限自动 SPLIT 劈子目录块，最深到检查层 */
    private int chunkEntryLimit = 200_000;

    private int studyEntryCeiling = 2_000_000;

    /** 单轮块处理预算（秒）：只在块间检查，单块必跑完——保证每轮有进展 */
    private int roundBudgetSeconds = 90;

    /** 单块扫描卡死看门狗（秒）：波执行等待单个块完成的上限。10-15 xxx1 实证
     *  控制通道 readLine 可无超时永卡（服务端半开不发完成响应），take() 无限等
     *  → 医院在途守卫永不释放（扫描面停摆）＋块池泄漏（896/1078 池残留实证）。
     *  超时即放行本轮：停补块、shutdownNow 回收池、走医院级失败退避下轮重试；
     *  正常大块 LIST 为分钟级，缺省 900s 不误伤；<=0 回落缺省（不设"配 0 关
     *  看门狗"通道——关掉即扣留复活） */
    private int chunkStallTimeoutSeconds = 900;

    /** 轮异常收场后块池有界回收窗（秒，外审 R3）：shutdownNow 中断＋连接
     *  soTimeout（缺省 60s）双保险下，卡在读上的工作线程应在此窗内炸出退出，
     *  窗后仍未退的已被轮取消写栅栏禁止落账（池泄漏留痕观察），不再无限等。
     *  缺省 90；<=0 回落缺省（测试可压到秒级节奏） */
    private int chunkPoolReapSeconds = 90;

    /** 块连续失败劈分阈值：非检查层块 fail_count 达此值时，本轮失败不再无脑
     *  重试，改走劈分（子目录逐个成新块、本块退役 SPLIT）。10-16 xxx10 实证：
     *  条目上限（20 万）内的大日块（111k~183k 条）在 XXX10FTP 列举速度下看门狗
     *  帽内跑不完——每轮必杀 fc++ 永无成（西西弗斯环），劈成检查级子块后
     *  每块秒级、波内并行消化。缺省 6；<=0 回落缺省（不设"配 0 关劈分"通道
     *  ——关掉即死循环复活）。检查层块劈无可劈不受此阈值影响，照旧失败路径 */
    private int chunkSplitAfterFailures = 6;

    /** 医院级扫描失败退避初始值（秒）：避免端点/凭据故障每个 cron 刻度热重试。 */
    private int scanFailureBackoffInitialSeconds = 120;

    /** 医院级扫描失败退避上限（秒）：故障恢复后仍会周期探测，不会永久跳过。 */
    private int scanFailureBackoffMaxSeconds = 900;

    /** 块重扫守卫窗（秒）：窗内刚扫过/刚失败的块不再入选（防热循环，D15-0002）。
     *  生产缺省 600；黑盒测试集 1s 级节奏可调小恢复秒级二次发现（<=0 回落缺省，
     *  不设"配 0 关守卫"通道——关掉即热循环复活） */
    private int chunkRetryGuardSeconds = 600;

    /** 枚举缓存短 TTL（秒）：根、含当年年份段的路径（新鲜数据落点）。
     *  生产缺省 600；测试集每例新建目录需秒级进枚举可调小（<=0 回落缺省） */
    private int enumerationShortTtlSeconds = 600;

    /** 枚举缓存长 TTL（秒）：历史路径（新内容只可能由和解重扫发现）。
     *  生产缺省 14400；不设"配 0 关缓存"通道——深树医院退化为每轮全量枚举 */
    private int enumerationLongTtlSeconds = 14_400;

    /** 和解窗（天）：整块重扫兜底（防漏 + 存量接管，bootstrap 后的历史块慢消化） */
    private int reconcileWindowDays = 7;

    /** 每轮和解块数上限（0 = 关闭和解队列）。9-15 起配额即保底：饱和轮
     *  （估算被巨块顶穿）配额内的块预算外仍取——SLA 兜底不因巨块常驻失效 */
    private int reconcileChunksPerRound = 2;

    /** 每轮插队块数上限：插队候选绕过预算竞争置顶轮首，超出部分回落优先级 1
     *  轮转——FTP 时钟偏快等病理形态下整院块集体满足插队条件时的束流。
     *  缺省 4（真实迟到写入每次 1-3 块）；<=0 回落缺省（关闭车道=逐院
     *  trusted-mtime: false，不设全局关闭通道） */
    private int fastlaneChunksPerRound = 4;

    /** 每轮首扫块保底槽位：估算顶穿轮预算后轮转取块即失效，新鲜巨块常驻的院
     *  首扫队列（SPLIT 子块等）整轮零入选结构性饿死（9-15 xxx3 实测
     *  children_done=0）；保底槽位预算外仍取、估算如实计入，且选择/执行两面
     *  同时豁免（前序巨块真实耗时顶穿预算时执行面 break 不拦配额内块）。
     *  缺省 4；<=0 回落缺省（不设"配 0 关保底"通道——关掉即饿死复活） */
    private int firstScanMinChunksPerRound = 4;

    /** 日历块新鲜窗缺省（天）：窗内日历块整块重扫（逐院可覆盖） */
    private int freshWindowDays = 30;

    /** 每轮锚定候选上限（有界写入；候选 = DISCOVERED/OBSERVING 且锚点为空） */
    private int anchorBatchSize = 500;

    /**
     * 存量持续补位（2026-09-28 提速）：首扫积压的院在 cron 刻度间由调度线程
     * 连跑补位轮（原 5 分钟刻度只在首轮干活、余下 ~70% 时间空闲——短轮医院
     * 存量清完一个刻度只推进 4 块保底）。无积压/空转/预算尽即让位；
     * false 回到纯 cron 节奏
     */
    private boolean stockBackfillEnabled = true;

    /** 单次 cron 刻度内存量补位的时长预算（秒）：补位不独占扫描池——共享小池
     *  （缺省 2）长期占线程会饿死其他院，预算限住补位占用让 cron 轮重新分池。
     *  缺省 240s 覆盖 5 分钟刻度大半；<=0 回落缺省 */
    private int stockBackfillBudgetSeconds = 240;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isSchedulerEnabled() {
        return schedulerEnabled;
    }

    public void setSchedulerEnabled(boolean schedulerEnabled) {
        this.schedulerEnabled = schedulerEnabled;
    }

    public int getScanPoolSize() {
        return scanPoolSize <= 0 ? 2 : scanPoolSize;
    }

    public void setScanPoolSize(int scanPoolSize) {
        this.scanPoolSize = scanPoolSize;
    }

    public int getChunkEntryLimit() {
        return chunkEntryLimit <= 0 ? 200_000 : chunkEntryLimit;
    }

    public void setChunkEntryLimit(int chunkEntryLimit) {
        this.chunkEntryLimit = chunkEntryLimit;
    }

    public int getStudyEntryCeiling() {
        return studyEntryCeiling <= 0 ? 2_000_000 : studyEntryCeiling;
    }

    public void setStudyEntryCeiling(int studyEntryCeiling) {
        this.studyEntryCeiling = studyEntryCeiling;
    }

    public int getRoundBudgetSeconds() {
        return roundBudgetSeconds <= 0 ? 90 : roundBudgetSeconds;
    }

    public void setRoundBudgetSeconds(int roundBudgetSeconds) {
        this.roundBudgetSeconds = roundBudgetSeconds;
    }

    public int getChunkStallTimeoutSeconds() {
        return chunkStallTimeoutSeconds <= 0 ? 900 : chunkStallTimeoutSeconds;
    }

    public void setChunkStallTimeoutSeconds(int chunkStallTimeoutSeconds) {
        this.chunkStallTimeoutSeconds = chunkStallTimeoutSeconds;
    }

    public int getChunkPoolReapSeconds() {
        return chunkPoolReapSeconds <= 0 ? 90 : chunkPoolReapSeconds;
    }

    public void setChunkPoolReapSeconds(int chunkPoolReapSeconds) {
        this.chunkPoolReapSeconds = chunkPoolReapSeconds;
    }

    public int getChunkSplitAfterFailures() {
        return chunkSplitAfterFailures <= 0 ? 6 : chunkSplitAfterFailures;
    }

    public void setChunkSplitAfterFailures(int chunkSplitAfterFailures) {
        this.chunkSplitAfterFailures = chunkSplitAfterFailures;
    }

    public int getScanFailureBackoffInitialSeconds() {
        return scanFailureBackoffInitialSeconds <= 0 ? 120 : scanFailureBackoffInitialSeconds;
    }

    public void setScanFailureBackoffInitialSeconds(int scanFailureBackoffInitialSeconds) {
        this.scanFailureBackoffInitialSeconds = scanFailureBackoffInitialSeconds;
    }

    public int getScanFailureBackoffMaxSeconds() {
        return scanFailureBackoffMaxSeconds <= 0 ? 900 : scanFailureBackoffMaxSeconds;
    }

    public void setScanFailureBackoffMaxSeconds(int scanFailureBackoffMaxSeconds) {
        this.scanFailureBackoffMaxSeconds = scanFailureBackoffMaxSeconds;
    }

    public int getChunkRetryGuardSeconds() {
        return chunkRetryGuardSeconds <= 0 ? 600 : chunkRetryGuardSeconds;
    }

    public void setChunkRetryGuardSeconds(int chunkRetryGuardSeconds) {
        this.chunkRetryGuardSeconds = chunkRetryGuardSeconds;
    }

    public int getEnumerationShortTtlSeconds() {
        return enumerationShortTtlSeconds <= 0 ? 600 : enumerationShortTtlSeconds;
    }

    public void setEnumerationShortTtlSeconds(int enumerationShortTtlSeconds) {
        this.enumerationShortTtlSeconds = enumerationShortTtlSeconds;
    }

    public int getEnumerationLongTtlSeconds() {
        return enumerationLongTtlSeconds <= 0 ? 14_400 : enumerationLongTtlSeconds;
    }

    public void setEnumerationLongTtlSeconds(int enumerationLongTtlSeconds) {
        this.enumerationLongTtlSeconds = enumerationLongTtlSeconds;
    }

    public int getReconcileWindowDays() {
        return reconcileWindowDays < 0 ? 7 : reconcileWindowDays;
    }

    public void setReconcileWindowDays(int reconcileWindowDays) {
        this.reconcileWindowDays = reconcileWindowDays;
    }

    public int getReconcileChunksPerRound() {
        return reconcileChunksPerRound < 0 ? 0 : reconcileChunksPerRound;
    }

    public void setReconcileChunksPerRound(int reconcileChunksPerRound) {
        this.reconcileChunksPerRound = reconcileChunksPerRound;
    }

    public int getFastlaneChunksPerRound() {
        return fastlaneChunksPerRound <= 0 ? 4 : fastlaneChunksPerRound;
    }

    public void setFastlaneChunksPerRound(int fastlaneChunksPerRound) {
        this.fastlaneChunksPerRound = fastlaneChunksPerRound;
    }

    public int getFirstScanMinChunksPerRound() {
        return firstScanMinChunksPerRound <= 0 ? 4 : firstScanMinChunksPerRound;
    }

    public void setFirstScanMinChunksPerRound(int firstScanMinChunksPerRound) {
        this.firstScanMinChunksPerRound = firstScanMinChunksPerRound;
    }

    public int getFreshWindowDays() {
        return freshWindowDays < 0 ? 30 : freshWindowDays;
    }

    public void setFreshWindowDays(int freshWindowDays) {
        this.freshWindowDays = freshWindowDays;
    }

    public int getAnchorBatchSize() {
        return anchorBatchSize;
    }

    public void setAnchorBatchSize(int anchorBatchSize) {
        this.anchorBatchSize = anchorBatchSize;
    }

    public boolean isStockBackfillEnabled() {
        return stockBackfillEnabled;
    }

    public void setStockBackfillEnabled(boolean stockBackfillEnabled) {
        this.stockBackfillEnabled = stockBackfillEnabled;
    }

    public int getStockBackfillBudgetSeconds() {
        return stockBackfillBudgetSeconds <= 0 ? 240 : stockBackfillBudgetSeconds;
    }

    public void setStockBackfillBudgetSeconds(int stockBackfillBudgetSeconds) {
        this.stockBackfillBudgetSeconds = stockBackfillBudgetSeconds;
    }
}
