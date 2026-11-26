package com.ykys.dicomparser.domain.model;

/**
 * sync_event 事件字典（代码设计 13.1 推荐事件中进台账时间线的子集）。
 * 只追加不更新；detail 为脱敏摘要（计数/水位/UID 哈希），禁入患者数据与文件清单全文。
 * 进程级细粒度事件（ftp.list.completed 等）属于结构化日志，不进 sync_event。
 */
public final class SyncEventTypes {

    /** 一轮扫描完成（医院级，job_id 为空） */
    public static final String SCAN_COMPLETED = "scan.completed";

    /** 一轮扫描零发现——连续空发现是发现层自身故障信号（医院级） */
    public static final String SCAN_EMPTY_DISCOVERY = "scan.empty-discovery";

    /** 水位条件推进成功（医院级） */
    public static final String WATERMARK_ADVANCED = "watermark.advanced";

    /** 块条目超限自动劈分：子目录成新块继续消化（v6.1，医院级） */
    public static final String CHUNK_SPLIT = "chunk.split";

    /** 检查层块条目超常规上限、按检查层天花板放行（医院级）：全文件口径下
     *  超限检查不再整体挡在台账外；留痕供巡检统计特大检查（xxx3 帧序列形态） */
    public static final String CHUNK_OVERLIMIT_SCANNED = "chunk.scan-overlimit";

    /** 块扫描失败（重试计数进块表；检查层单块仍超限的终态也走此事件，医院级） */
    public static final String CHUNK_SCAN_FAILED = "chunk.scan-failed";

    /**
     * 块连续失败达到阈值（医院级，每块只打一次）：fail_count 由块成功清零，
     * 连续 10 次（守卫 600s × 10 ≈ 100 分钟）说明是确定性故障形态——典型如
     * 块内出现符号链接/未知类型条目被整批拒绝，块永远失败但无终态可升
     * （FAILED 终态仅检查层超限一个入口）。人工介入信号：巡检见此事件
     * 先查块路径下的异常条目（runbook §7 有配套 SQL）。
     */
    public static final String CHUNK_SCAN_STALLED = "chunk.scan-stalled";

    /**
     * 块卡死看门狗触发（10-15 xxx1 扣留族根治批）：波执行等待单块完成超过
     * chunk-stall-timeout-seconds（缺省 900s）——典型形态为控制通道 readLine
     * 无超时永卡（服务端不发完成响应的半开连接）。看门狗放行本轮：停补块、
     * 回收块池、走医院级失败退避下轮重试；守卫位释放，扫描面不再被单块
     * 无限扣留。卡住线程由连接 soTimeout 在读超时内自行炸出（双保险）。
     */
    public static final String CHUNK_SCAN_WATCHDOG = "chunk.scan-watchdog";

    /**
     * 和解块捞到新证据（v6.1，医院级）：last_success 超 7 天的块重扫时发现
     * 新目录/已知目录新文件/已注册追加——实时层（新鲜窗/水位）漏网的显形信号。
     * 首扫归优先级 2 不打标；新目录入账后即已知，天然不会重复打标，无需节流。
     */
    public static final String RECONCILE_NEW_EVIDENCE = "discovery.reconcile.new-evidence";

    /**
     * 目录 mtime 插队车道触发（v6.1.1，医院级）：枚举 LIST 自带的目录 mtime
     * 晚于块表 last_scan_at = 上次扫描后目录内容变过（新子目录/直接落文件），
     * 当轮优先级 1 整块重扫，扫完 last_scan_at 更新自然解除。逐院
     * discovery.trusted-mtime 开关（缺省关）；只做加速器——正确性仍由
     * 30 天新鲜窗与和解重扫兜底（往已有检查里补文件不进父目录 mtime）。
     */
    public static final String CHUNK_MTIME_FASTLANE = "discovery.chunk.mtime-fastlane";

    /** 新检查目录入账 DISCOVERED */
    public static final String JOB_DISCOVERED = "job.discovered";

    /** 已注册检查目录发现新文件，转 APPENDING */
    public static final String JOB_APPENDING = "job.appending";

    /** 任务被领取（换令牌/同态接管） */
    public static final String JOB_CLAIMED = "job.claimed";

    /** 状态转移（diff 摘要：from→to） */
    public static final String JOB_STATE_CHANGED = "job.state.changed";

    /** 终态自动复活（取代人工改 0 重抽，9.1） */
    public static final String JOB_REVIVED = "job.revived";

    /** 追加文件完成注册（Oracle 端只见行集增长） */
    public static final String APPEND_REGISTERED = "append.registered";

    /** Oracle 全批已登记（已有影像经三表证据复用，缺失影像已补齐）；与完成 CAS 同事务。 */
    public static final String REGISTRATION_EXISTING_REUSED = "registration.existing-reused";

    /** 同患者、同 Study 的多个物理目录关联至已有主检查，各目录继续独立下载。 */
    public static final String STUDY_DIRECTORY_LINKED = "download.study-directory-linked";

    /** 显式宽松策略：同患者同检查号的目录 Study UID 漂移，旧登记沿用原绑定。 */
    public static final String DOWNLOAD_STUDY_UID_DRIFT_ACCEPTED = "download.study-uid-drift-accepted";

    /** 注册后可见性验证未通过（同步写 verify_remark，12 章） */
    public static final String AVAILABILITY_VERIFY_FAILED = "availability.verify.failed";

    /**
     * 下载分发停滞（2026-09 挂死加固，系统级：job_id 为空、hospital_code=SYSTEM）：
     * 在途作业存在且超过静默阈值（sync.retry.download-stalled-quiet，默认 30 分钟
     * =claim-lease）无任何 worker 返回——挂死特征（失败/异常/领取未命中都会返回，
     * 唯有写盘陷入 D 状态等内核级挂死永不返回）。单次触发不刷屏，任一 worker
     * 返回即复位。人工介入信号：先查落盘路径/存储健康，修复后重启进程
     * （挂死线程无法回收，重启是唯一处置）。
     */
    public static final String DOWNLOAD_DISPATCH_STALLED = "download.dispatch-stalled";

    /**
     * 进程内防重位按租约强占（2026-09 挂死加固，作业级）：同键持有超过
     * claim-lease 视为持有者疑似挂死，新领取者接管——与台账租约对齐（DB 到期
     * 可接管，进程内防线不得更严，否则接管永远被二级防线挡住）。正确性兜底
     * =台账令牌 fencing：原持有者若苏醒，写库即撞 CLAIM_LOST 停写。
     * 看见此事件=本 JVM 出现过一次挂死/超长持有，值得核查根因。
     */
    public static final String JOB_GUARD_PREEMPTED = "job.guard-preempted";

    /**
     * 发现断供（2026-09 断供看门狗，医院级，job_id 为空）：过去 24h 新入账
     * 检查目录数跌破该院地板（sync.hospitals.<code>.starvation.discovered-floor）。
     * 与挂死看门狗互补——断供时在途恒零，"在途>0 且零返回"的判据永不触发；
     * 既有告警全是"失败了才响"，断供是安静地没有失败（8-10 教训：整链死
     * 一个月无人察觉）。单次触发不刷屏，计数回上地板即复位（可再触发）。
     * 人工介入信号：先查医院推送与 FTP 连通性（runbook §7 有配套 SQL）。
     */
    public static final String DISCOVERY_STARVED = "discovery.starved";

    /**
     * 注册断供（2026-09 断供看门狗，医院级，job_id 为空）：过去 24h 注册
     * 完成检查数跌破该院地板（starvation.registered-floor）而发现计数正常
     * ——我方链停摆特征（8-10 存储故障型：下载写盘全 EIO，发现层照常入账
     * 但注册数趋零）。仅注册角色覆盖的院巡检，影子模式不触发。
     */
    public static final String REGISTRATION_STARVED = "registration.starved";

    /**
     * 一轮扫描失败（医院级，状态变化节流）：本轮以异常收场——枚举/游标/
     * 端点级故障。失败首轮打一次，扫描成功后复位（可再触发）；与
     * discovery.starved（24h 慢信号）互补：这是即时院级信号，轮内单块/
     * 单目录失败不在此列（各有独立事件）。
     */
    public static final String SCAN_FAILED = "scan.failed";

    /**
     * 目录枚举失败（目录级隔离，医院级）：中间层单目录 LIST 失败跳过该
     * 子树、本轮其余块照常，下轮重试（失败不进缓存）。首 1 次+每 50 次
     * 节流对齐块级口径，成功即清零；根层失败仍医院级上抛（走 scan.failed）。
     */
    public static final String ENUMERATION_DIR_FAILED = "discovery.enumeration-dir-failed";

    /**
     * 混合批部分发布（作业级，2026-09-10 审核批 1 缺陷 1）：单 Study 批内
     * 混入解析类坏文件时不再整批短路——干净子集照常发布注册，坏文件子集
     * 记 image360 失败边界行 + sync_artifact 标 FAILED（error_class=失败类）。
     * detail 带失败数与发布数。看见此事件=该目录有坏文件但主体数据已入库，
     * 人工只需处置失败文件（对齐旧链逐文件语义与 C07 合格子集先例）。
     */
    public static final String DOWNLOAD_PARTIAL_PUBLISH = "download.partial-publish";

    /**
     * 停放镜像失真摘牌（作业级，外审 R5 停放证据完整性，2026-10-16 审核批）：
     * 追加轮回查发现停放落款行的镜像文件缺失/长度与快照不符——摘除落款、
     * 文件重回下载视图本轮重下补齐（下载零容忍）。看见此事件=曾有停放文件
     * 的镜像失真（外审 R7 删除链的事后形态之一），按 detail 个数核对补齐结果。
     */
    public static final String DOWNLOAD_PARKED_MIRROR_MISSING = "download.parked-mirror-missing";

    /**
     * 存量接管（作业级，2026-09-20 xxx5 切换批）：领取时查 image360 发现该
     * 检查全部有效文件（同 6.5 忽略清单口径）都已有 transport=1 行——旧链
     * 已完成该检查（文件在最终介质、行集齐备），零下载零暂存直接 REGISTERED。
     * 依据=切换日实证旧链与新链对同一源文件的重写成品跨链字节不一致、归属
     * 行口径不同，重下重写必撞内容冲突计数终局 QUARANTINED；接管按行集口径
     * 认旧链成品（与 no-replace 门禁一致），detail 带文件数与入口态。
     */
    public static final String DOWNLOAD_STOCK_ADOPTED = "download.stock-adopted";

    /**
     * 存量接管降级留痕（作业级，2026-09-21 观测面补强）：接管尝试成立但
     * 未能走到底、回原链的路径——介质门禁不过（证据文件不可读，
     * reason=gate，detail 带定位路径）/ 证据行缺 Series UID
     * （reason=missing-series-uid）/ 本地解析全部失败（reason=parse-failed，
     * 混装形态且余文件无解析类时带 mode=partial——降级行会把无 Study
     * 身份的 job 推进注册形成永久等待，回原链重做）/ Study UID 首绑冲突
     * （reason=bind-conflict，仅整检查形态——冲突文件未被过滤，段 5
     * 终局照旧显形；混装形态冲突文件已被剔出处理视图，改零写入直接
     * QUARANTINED 终局，走 job.state.changed 事件不走本事件）。这些
     * 路径此前只有日志无事件，存量期排查只能 grep——事件面补齐后按
     * reason 计数即降级形态主视图。正常接管不出现本事件。
     */
    public static final String DOWNLOAD_STOCK_ADOPT_FALLBACK = "download.stock-adopt-fallback";

    /**
     * 源删悬行除名（作业级，2026-09-23 源删对称批）：追加轮连续确认源端
     * 快照均无该 PENDING 文件（未进 image360 的悬行）后落 FAILED
     * （error_class=SOURCE_VANISHED）。医院侧删文件是正常业务（少传/多传/
     * 删错），除名=检查内该文件的处理到此为止，其余文件照常走完——
     * countPending 不再计入，完成判据放行。detail 带文件数与连续确认次数。
     * 同名文件日后重现在源端时由追加轮复位回 PENDING（无事件，工件状态
     * 可查）。看见此事件=该检查少了 N 份文件且已过防抖确认，非故障。
     */
    public static final String ARTIFACT_SOURCE_VANISHED = "artifact.source-vanished";

    /**
     * 下载吞吐小时采样（2026-09 限速批，医院级，job_id 为空）：限速端点
     * 令牌桶自上次采样以来放行的字节数（清零式取数，窗口=两次采样真实
     * 间隔，detail 带端点/字节/均值/档位）。补的洞：sync_artifact 无完成
     * 时刻（发布成功恒 PENDING、updated_at 是死钟），job 时间线只有领取
     * 与状态转移，带宽口径此前只能事后考古——本事件把有效下载吞吐变成
     * 常态可观测。空闲窗口（零字节）不打。
     */
    public static final String DOWNLOAD_THROUGHPUT = "download.throughput";

    private SyncEventTypes() {
    }
}
