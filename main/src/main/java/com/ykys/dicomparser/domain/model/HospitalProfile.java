package com.ykys.dicomparser.domain.model;

import lombok.Builder;
import lombok.Value;

import java.time.Duration;
import java.time.ZoneId;
import java.util.List;

/**
 * 医院策略 Profile：各等待/观察窗口与业务时区（数值来自 sync.hospitals.<code> 配置）。
 * 确认次数与最小跨度是全局 retry 配置，不在本类（见 SyncRetryProperties）。
 * 文件策略与医院特殊规则字段（6.5/6.6）：默认值即现网兼容基线，显式配置可覆盖。
 */
@Value
@Builder(toBuilder = true)
public class HospitalProfile {

    String hospitalCode;
    String domainId;

    @Builder.Default
    ZoneId businessZone = ZoneId.of("Asia/Shanghai");

    /**
     * 可见性验证等级（12 章 / 18.8）：该医院当前最高可执行等级。
     * 默认 FILE（一期无医院提供 VIEWER 探针，见 12 章分级表）；
     * 验证开关本身在 sync.verification（默认全关，零行为启动）。
     */
    @Builder.Default
    VerificationLevel verificationLevel = VerificationLevel.FILE;

    /** 源端空目录等待窗口：持续无文件超过该窗口才终态 EMPTY_SOURCE（v6 无 -41 负码） */
    @Builder.Default
    Duration emptySourceWaitWindow = Duration.ofHours(24);

    // ==================== 注册段（v6 7.2，PR-V4）====================

    /**
     * 注册静默窗口（旧 5.11.1 两策略审批溶解为逐院旋钮）：锚点为台账
     * stable_since（发现层最后一次确认源端无新增文件的时间），窗口内
     * 不领取不写消息（9.2 矩阵）。迟到文件走 APPENDING 追加链，窗口顺延。
     * 显式配 0s/负值 = 关闭窗口立即注册（QuietWindowPolicy 判 EXPIRED）；
     * 缺省 1 分钟（2026-08-31 收敛，与源端静默观察窗同尺度；追加频次影子期实证回调）。
     */
    @Builder.Default
    Duration quietWindow = Duration.ofMinutes(1);

    /** 按 SOP 和完整 Oracle 三表关联复用已登记影像；未登记影像必须实际补写。 */
    @Builder.Default
    boolean reuseExistingOracleRegistration = false;

    /** 同院同患者的同一 Study 可由多个 FTP 目录分别提供系列。 */
    @Builder.Default
    boolean allowSharedStudyDirectories = false;

    /** 同患者同检查号且日期齐备、相差至多七天时允许目录 Study UID 漂移。 */
    @Builder.Default
    boolean allowDirectoryStudyUidDrift = false;

    Integer oracleHospitalId;

    /** oracle-hospital-id 是否在 yml 显式配置（数值或空串均 true）；区分"未配"与"配了空" */
    @Builder.Default
    boolean oracleHospitalIdConfigured = false;

    /** 前后快照持续不一致达到该窗口后升级人工关注（仍保持 0，绝不写 -41） */
    @Builder.Default
    Duration sourceUnstableAlertWindow = Duration.ofHours(24);

    /** FTP 持续故障确认窗口（防火墙/路由/端点不可达类） */
    @Builder.Default
    Duration ftpOutageWindow = Duration.ofHours(24);

    /** 源端静默窗口（代码设计 6.2 下载前硬门禁）：可信 mtime 或跨调度双快照判据均使用。
     * 固定 1 分钟、不提供逐院配置：正确性主防线是下载完成后的双扫描二次比对，
     * 本窗口只做省流量预过滤，不值得为它增加配置面。 */
    @Builder.Default
    Duration sourceQuiescenceWindow = Duration.ofMinutes(1);

    // ==================== 调度与容量（6.1 / 6.7）====================

    /** 单轮单院最大领取检查数（调度按容量与该上限取小） */
    @Builder.Default
    int batchLimit = 50;

    /** 每院并发检查数上限（0/负数按 1 处理，宁慢不过载） */
    @Builder.Default
    int maxConcurrentExams = 2;

    /**
     * 单检查内文件传输并行数（2026-09-28 提速，下载/解析流水分离）：
     * 传输阶段（分类/复用探测后，下载+大小复核+转 .ready）按该数并发——
     * 缺省 1 = 单会话顺序传输（一批一会话，零行为变化）；&gt;1 = 开该数
     * 条下载会话并发取文件（每工作线程独占会话，会话池借还），解析/
     * 校验/注册仍主线程顺序（归属索引首见保留的确定性不受并发影响；
     * 失败行归属由批终复判统一，传输提前不改变行结果）。0/负数按 1 处理。
     * 空批/全复用批零会话（惰性建连契约保持）。开大即推翻单连接礼貌：
     * 需确认医院侧 FTP 并发会话余量与带宽配额，并配套会话池
     * max-per-endpoint 桶深（5.3）。
     */
    @Builder.Default
    int fileDownloadParallelism = 1;

    // ==================== 发现层（v6 4.4 / 11.2，PR-V2）====================

    /**
     * FTP 直扫发现配置。null = 该院未开发现层（影子期逐院灰度）；
     * ftpCode 未配置而开扫描属部署错误，扫描轮按院失败并告警，不影响其他院。
     */
    DiscoverySettings discovery;

    /** Additional physical sources for the same hospital. The original source keeps id="". */
    @Builder.Default
    List<DiscoverySettings> additionalSources = java.util.Collections.emptyList();

    public boolean isMultiSource() {
        return additionalSources != null && !additionalSources.isEmpty();
    }

    public HospitalProfile forSource(String sourceId) {
        String id = sourceId == null ? "" : sourceId;
        if ((discovery == null && id.isEmpty()) || (discovery != null && id.equals(discovery.getSourceId()))) {
            return this;
        }
        if (additionalSources != null) {
            for (DiscoverySettings source : additionalSources) {
                if (id.equals(source.getSourceId())) {
                    java.util.List<DiscoverySettings> others = new java.util.ArrayList<>(additionalSources);
                    others.remove(source);
                    others.add(discovery);
                    return toBuilder().discovery(source)
                            .additionalSources(java.util.Collections.unmodifiableList(others)).build();
                }
            }
        }
        throw new IllegalStateException("FTP source is no longer configured: " + hospitalCode + "/" + id);
    }

    @Value
    @Builder(toBuilder = true)
    public static class DiscoverySettings {

        @Builder.Default
        String sourceId = "";

        /** ftp-config.ftps 中的端点编码（医院 → 端点映射在配置冻结，不再依赖 DWD FTPCODE） */
        String ftpCode;

        /** 发现根（相对端点根的路径，无前后斜杠；如 "incoming/pacs"）；null = 端点根整体 */
        String discoveryRoot;

        /**
         * 发现根下一级目录白名单（模态口径旋钮，如 [CT, MR]）：空 = 全部下钻
         * （现网缺省）；配置后只下钻白名单内一级目录，白名单外子树不枚举、
         * 不进列举缓存（报告目录与静态残堆从根上挡在树外）。匹配为目录名
         * 精确等值、区分大小写。运行期收窄只停新枚举：既有块行停刷新，
         * 台账与在途作业按各自生命周期自然收敛，不自动清理。
         */
        @Builder.Default
        List<String> topDirInclude = java.util.Collections.emptyList();

        /** INCREMENTAL | FULL（bootstrap 回填），缺省 INCREMENTAL */
        @Builder.Default
        ScanMode scanMode = ScanMode.INCREMENTAL;

        /**
         * 检查目录在发现根下的路径深度（§21 #24 逐院盘点后冻结）：
         * 1 = 发现根下第一级目录即检查目录，更深的文件都归它；缺省 1。
         */
        @Builder.Default
        int studyDirDepth = 1;

        @Builder.Default
        int chunkDepth = 1;

        /**
         * 日历块新鲜窗覆盖（天）：窗内块整块重扫不做水位过滤；
         * null = 用全局缺省（sync.discovery.fresh-window-days）。
         */
        Integer freshWindowDays;

        /**
         * 该院单轮扫描的块处理并发数（2026-09-28 提速激活，此前无消费者）：
         * 缺省 1 = 逐块串行（零行为变化）；&gt;1 = 按该数分波并发执行块
         * （每并发一条 FTP 会话，经会话池借还）。波间仍受轮预算约束、
         * 首扫/和解保底块豁免与串行同口径；水位语义不受影响（轮内读
         * 轮首游标快照、轮末合并推进）。0/负数按 1 处理。
         * 单连接礼貌的既有约束由此旋钮显式推翻：仅在 Serv-U 并发 LIST
         * 探针（20260928 提速方案三-2②）通过后逐院灰度开大（xxx3 ×2→×4）。
         */
        @Builder.Default
        int scanConcurrency = 1;

        /**
         * 目录 mtime 插队车道开关（v6.1.1，缺省关）：枚举 LIST 自带的目录
         * mtime 晚于 sync_scan_chunk.last_scan_at 时该块当轮优先级 1 整块重扫。
         * 与顶层 trusted-modified-time（文件级静默判据）语义独立互不联动——
         * 本开关只加速发现，不参与任何正确性判据；9-8 双院勘察 mtime 与
         * 内容变化分钟级联动（xxx2 nlink 同步联动）后才给院开。
         */
        @Builder.Default
        boolean trustedMtime = false;
    }

    // ==================== 吞吐地板（断供看门狗，2026-09）====================

    /**
     * 日吞吐地板：过去 24h 台账计数跌破地板打独立断供事件
     * （discovery.starved / registration.starved）。null = 未配置，
     * 该院不巡检——新医院接入等待期的缺省形态（等待期无地板基线，不误报）。
     * 地板值应设在观测最低日产量之下（建议 ≤ 观测日最小值的一半）：
     * 滚动 24h 窗口的报警延迟 ≈ 24h × (1 - 地板/日均量)。
     */
    StarvationSettings starvation;

    @Value
    @Builder
    public static class StarvationSettings {

        /**
         * 过去 24h 新入账检查目录数地板（sync_job.first_seen_at 口径）：
         * 跌破 = 医院停推或 FTP 整体死亡（断供时在途恒零，挂死看门狗
         * "在途>0 且零返回"的判据永不触发，必须单独设防）。
         * 不挂注册角色门禁——影子模式（发现开、写角色关）也要能告警。
         */
        @Builder.Default
        int discoveredFloor = 0;

        /**
         * 过去 24h 注册完成检查数地板（sync_job.registered_at 口径）：
         * 跌破而发现计数正常 = 我方链停摆（8-10 存储故障型：下载写盘
         * 全 EIO，发现层照常入账但注册数趋零）。仅注册角色覆盖的院巡检
         * （影子/未开注册的院注册数恒零，巡检必然误报）。
         */
        @Builder.Default
        int registeredFloor = 0;
    }

    // ==================== 下载限速（白天/夜间分档，2026-09）====================

    /**
     * 下载吞吐上限（令牌桶）。桶键 = 端点 host:port——同院多通道
     * （xxx5 四码）共享同一台 FTP 服务器与出口链路，一桶管四通道，
     * 限速对象是医院侧带宽而非单条流。null = 未配置不限速（缺省，
     * 零行为变化，opt-in）。档位懒切换：桶不存档位状态、无定时器，
     * 每次补账看钟按夜间窗现算档位，跨界打一条 INFO。
     */
    ThrottleSettings throttle;

    @Value
    @Builder
    public static class ThrottleSettings {

        /** 白天速率上限（字节/秒；非夜间窗时段） */
        long dayBytesPerSecond;

        /** 夜间速率上限（字节/秒；夜间窗时段，夜窗=医院空闲期/中台配额更高） */
        long nightBytesPerSecond;

        /**
         * 夜间窗（HH:mm-HH:mm 跨午夜）；缺省 20:00-07:00。
         * 桶容量 = 当前档位 1 秒速率：整平亚秒突发、长闲置不攒令牌洪水，
         * 跨界那一拍的补账误差被容量钳在秒级内。
         */
        @Builder.Default
        NightWindow nightWindow = NightWindow.parse("20:00-07:00");
    }

    // ==================== Oracle 写侧变换（2026-09-24 写侧转化批）====================

    /**
     * Oracle 写侧 UID/患者字段变换（对齐中台工具A归一口径）。null = 未配置
     * 不变换（缺省，零行为变化，opt-in）——台账恒存文件真值，变换只在
     * Oracle 注册事务写边界应用（sync.hospitals.<code>.transform.*）。
     * 同域多码（xxx5 四码）必须同配：写入同一张 Oracle 表的同一归属空间，
     * 异档会让同域两套 UID 空间并存（启动校验拒绝）。
     */
    TransformSettings transform;

    @Value
    @Builder
    public static class TransformSettings {

        /** PATIENTID 前缀字母（医院5=C；已带前缀不重复加） */
        String patientIdPrefix;

        /** ACCESSIONNUMBER 前缀字母（&lt;16 位加前缀、=16 位首字符换前缀） */
        String accessionPrefix;

        /** StudyInstanceUID 第 3 段字面量（医院5=936；纯数字真值包 1.2.&lt;seg3&gt;.&lt;原值&gt;） */
        String studyUidSegment3;

        /** SeriesInstanceUID 第 3 段字面量（医院5=933）；不得含 '.' */
        String seriesUidSegment3;

        /** PATIENTAGE 尾字母换算整数岁（Y 直取、M÷12、D÷365）；缺省 true */
        @Builder.Default
        boolean patientAgeNormalize = true;
    }

    // ==================== 源端指纹可信性（4.2 / 6.2）====================

    /** FTP mtime 是否可信（静默/稳定判据参与开关，默认不可信走摘要判据） */
    @Builder.Default
    boolean trustedModifiedTime = false;

    /** 远端摘要是否可信（快照比较参与开关；一期无医院提供，默认关） */
    @Builder.Default
    boolean trustedRemoteDigest = false;

    // ==================== 文件与路径契约（6.5 / 6.6）====================

    /** 本地最终根目录（现网 transportPath.<code> 同一落点，零迁移） */
    String finalRoot;

    /**
     * 是否把解析成功的 DICOM 重写为规范化成品（现网“转换服务器上的文件”名单：
     * 医院3/医院5/医院11三院 = true，其余 = false）。压缩 DICOM 一律
     * 解压重写（6.5 冻结契约），本开关只作用于标准/数字后缀 DICOM。
     */
    @Builder.Default
    boolean rewriteDicomOutput = false;

    /**
     * 数据单缺失 (0008,0005) 时的本地默认字符集（6.8：禁止 System.setProperty
     * 全局注入，只允许单次解析上下文局部处理）。空 = 不补。
     */
    String defaultDicomCharset;

    /**
     * image360.document_path 的锚段：最终绝对路径 indexOf(锚) 截断起算。
     * 空 = 用医院 code；医院11三院共用 .../xxx11/ 根，锚为 "xxx11"（现网行为）。
     */
    String databasePathAnchor;

    /** 图片附件扩展名（6.5：.jpg 为默认，其他格式待现场确认后增补） */
    @Builder.Default
    List<String> attachmentExtensions = java.util.Collections.singletonList("jpg");

    /** 明确忽略的扩展名（小写、不含点）；命中则不下载不记录 */
    @Builder.Default
    List<String> ignoredExtensions = java.util.Collections.emptyList();

    /**
     * image360.storage_id 取值（现网全局配置 sourceFileStorageId=141，
     * DicomParseTaskV3Async:96/631）。null = 未配置，由装配层拒绝使用。
     */
    @Builder.Default
    Integer storageId = null;
}
