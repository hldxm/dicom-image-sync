package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.config.MonitorProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.sql.DataSource;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty(prefix = "sync-monitor", name = "mode", havingValue = "live")
public class TrendSampler {

    private static final Logger log = LoggerFactory.getLogger(TrendSampler.class);

    /** artifact_daily_v2 / artifact_total_v2 里全局行的 hospital_code（按院行为展示 code） */
    private static final String GLOBAL_ROW = "";

    /** 书签追赶单批 id 跨度上限：正常 1 小时增量（数千行）单批即完成、零行为差异；
     *  停摆/回灌后的大区间拆批推进——单条 SQL 的扫描范围有界，批间暂停让出业务库连接 */
    private static final long CATCHUP_BATCH_IDS = 2_000_000L;

    /** 批间暂停：不在一个 tick 内连发大查询，给业务库喘息 */
    private static final long CATCHUP_BATCH_PAUSE_MS = 500L;

    /** 窗口加算式 UPSERT：同窗重跑会计两遍，靠 last_id 前移保证单窗只跑一次；
     *  书签 GREATEST 单调只进不退——缺口补账先补旧段再收尾段时旧段右沿可能低于
     *  当前书签，书签一旦回退，下一窗口会重算已入账段（双计） */
    private static final String UPSERT_ADDITIVE =
            "INSERT INTO artifact_daily_v2 (day, hospital_code, files, bytes, last_id) "
                    + "VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE files = files + VALUES(files), "
                    + "bytes = bytes + VALUES(bytes), last_id = GREATEST(last_id, VALUES(last_id))";

    /** 基线分批进度累加 UPSERT：批值加算，last_id 直写——每批事务里全部 code
     *  （含全局行）同步推进到同一右沿，批间天然单调，取最大即断点；fmt 固定 2
     *  （原始 code 记账，重入格式甄别的落库依据；ODKU 不回写 fmt——混入的旧
     *  格式行保持 1，由重入探针整面弃用重扫） */
    private static final String BASELINE_PROGRESS_ADDITIVE =
            "INSERT INTO artifact_baseline_progress "
                    + "(hospital_code, files, gross_bytes, excluded_bytes, last_id, fmt, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?, 2, NOW()) ON DUPLICATE KEY UPDATE "
                    + "files = files + VALUES(files), gross_bytes = gross_bytes + VALUES(gross_bytes), "
                    + "excluded_bytes = excluded_bytes + VALUES(excluded_bytes), "
                    + "last_id = VALUES(last_id), updated_at = NOW()";

    private final JdbcTemplate db360;
    private final JdbcTemplate dbMon;
    private final MonitorProperties properties;
    private final TransactionTemplate monitorTransaction;

    /** 基线执行器（2026-10-08 外审 R1）：工程无调度线程池、全部 @Scheduled 共用
     *  一条默认线程，小时级的历史扫描不得在一次 @Scheduled 调用里连批跑完——
     *  饿死快照/吞吐清洗/写探针与整点趋势。基线移交此单线程守护执行器，结算
     *  线程交发即返回（也不再持有 TrendSampler 监视器）；测试可注入直跑执行器 */
    private volatile java.util.concurrent.Executor baselineExecutor;
    private final java.util.concurrent.atomic.AtomicBoolean baselineInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public TrendSampler(@Qualifier("db360DataSource") DataSource ds360,
                        @Qualifier("dbMonitorDataSource") DataSource dsMon,
                        MonitorProperties properties) {
        this.db360 = new JdbcTemplate(ds360);
        this.dbMon = new JdbcTemplate(dsMon);
        // 批处理查询预算（页面查询上限的放宽版）：书签追赶/基线类长查询允许分钟级，
        // 但不得无限挂死占用共享连接池（与 LiveCollector 同一 DataSource 池）
        this.db360.setQueryTimeout(600);
        this.dbMon.setQueryTimeout(600);
        this.properties = properties;
        this.monitorTransaction = new TransactionTemplate(new DataSourceTransactionManager(dsMon));
    }

    @PostConstruct
    public void ensureTables() {
        try {
            dbMon.execute("CREATE TABLE IF NOT EXISTS backlog_sample ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + "ts DATETIME NOT NULL,"
                    + "hospital_code VARCHAR(32) NOT NULL,"
                    + "pending INT NOT NULL,"
                    + "KEY idx_hosp_ts (hospital_code, ts)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            dbMon.execute("CREATE TABLE IF NOT EXISTS fs_sample ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + "ts DATETIME NOT NULL,"
                    + "mount VARCHAR(255) NOT NULL,"
                    + "total_gb DOUBLE NOT NULL,"
                    + "used_gb DOUBLE NOT NULL,"
                    + "KEY idx_mount_ts (mount, ts)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            dbMon.execute("CREATE TABLE IF NOT EXISTS artifact_daily_v2 ("
                    + "day DATE NOT NULL,"
                    + "hospital_code VARCHAR(32) NOT NULL DEFAULT '',"
                    + "files BIGINT NOT NULL,"
                    + "bytes BIGINT NOT NULL,"
                    + "last_id BIGINT NOT NULL,"
                    + "first_id BIGINT NULL,"
                    + "PRIMARY KEY (day, hospital_code)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            dbMon.execute("CREATE TABLE IF NOT EXISTS artifact_total_v2 ("
                    + "hospital_code VARCHAR(32) NOT NULL PRIMARY KEY,"
                    + "files BIGINT NOT NULL,"
                    + "bytes BIGINT NOT NULL,"
                    + "settled_through DATE NOT NULL,"
                    + "KEY idx_settled (settled_through)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            dbMon.execute("CREATE TABLE IF NOT EXISTS artifact_byte_window ("
                    + "day DATE NOT NULL, kind CHAR(1) NOT NULL, hospital_code VARCHAR(32) NOT NULL,"
                    + "first_id BIGINT NOT NULL, last_id BIGINT NOT NULL, excluded_bytes BIGINT NOT NULL,"
                    + "PRIMARY KEY (hospital_code, kind, day, first_id),"
                    + "KEY idx_window_end (hospital_code, kind, day, last_id)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            // 基线分批聚合的进度/断点表：批值按原始台账 code 加算、批批落库（与
            // 监控配置解耦，续跑换配置不丢前段）；fmt=格式标记（2=原始 code 记账，
            // 缺省 1=旧版按展示 code 记账→重入弃用重扫）；发布事务同批清空
            dbMon.execute("CREATE TABLE IF NOT EXISTS artifact_baseline_progress ("
                    + "hospital_code VARCHAR(32) NOT NULL PRIMARY KEY,"
                    + "files BIGINT NOT NULL,"
                    + "gross_bytes BIGINT NOT NULL,"
                    + "excluded_bytes BIGINT NOT NULL,"
                    + "last_id BIGINT NOT NULL,"
                    + "fmt TINYINT NOT NULL DEFAULT 1,"
                    + "updated_at DATETIME NOT NULL"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            // 升级旧表补格式标记列：存量行落默认 1（无法证明新版格式，保守弃用重扫）
            try {
                dbMon.execute("ALTER TABLE artifact_baseline_progress "
                        + "ADD COLUMN fmt TINYINT NOT NULL DEFAULT 1");
            } catch (org.springframework.dao.DataAccessException e) {
                Throwable cause = e.getMostSpecificCause();
                if (!(cause instanceof java.sql.SQLException)
                        || ((java.sql.SQLException) cause).getErrorCode() != 1060) { throw e; }
            }
            // 今日下载量（覆盖式重算，无书签列）：全局行 hospital_code=''，按院行为展示 code
            dbMon.execute("CREATE TABLE IF NOT EXISTS download_daily ("
                    + "day DATE NOT NULL,"
                    + "hospital_code VARCHAR(32) NOT NULL DEFAULT '',"
                    + "files BIGINT NOT NULL,"
                    + "bytes BIGINT NOT NULL,"
                    + "PRIMARY KEY (day, hospital_code)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            // 监控自身累计运行时长（单行 id=1，20260924）：first_boot_at 首次落行定格；
            // accumulated_seconds 每快照周期检查点回写（LiveCollector），跨重启/换包
            // 累加、停机不计
            dbMon.execute("CREATE TABLE IF NOT EXISTS monitor_runtime ("
                    + "id TINYINT UNSIGNED NOT NULL PRIMARY KEY,"
                    + "first_boot_at DATETIME NOT NULL,"
                    + "accumulated_seconds BIGINT NOT NULL,"
                    + "updated_at DATETIME NOT NULL"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            // 主服务累计运行时长（单行 id=1，20260930）：accumulated_seconds 不含当前
            // 跟踪中的这轮，current_run_start_ms 为该轮进程启动时刻（null=检查点时服务
            // 未运行），updated_at 兼作最后确认存活时刻——监控自身重启后据此结算上一轮
            dbMon.execute("CREATE TABLE IF NOT EXISTS service_runtime ("
                    + "id TINYINT UNSIGNED NOT NULL PRIMARY KEY,"
                    + "first_seen_at DATETIME NOT NULL,"
                    + "accumulated_seconds BIGINT NOT NULL,"
                    + "current_run_start_ms BIGINT NULL,"
                    + "current_run_identity VARCHAR(128) NULL,"
                    + "updated_at DATETIME NOT NULL"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            // 与锚点同一行保存稳定身份，兼容已有趋势库；不改历史累计值。
            try {
                dbMon.execute("ALTER TABLE service_runtime ADD COLUMN current_run_identity VARCHAR(128) NULL");
            } catch (org.springframework.dao.DataAccessException e) {
                Throwable cause = e.getMostSpecificCause();
                if (!(cause instanceof java.sql.SQLException)
                        || ((java.sql.SQLException) cause).getErrorCode() != 1060) { throw e; }
            }
            // 升级已有表：NULL 表示旧版本未保存日初锚点，不猜测历史值。
            try {
                dbMon.execute("ALTER TABLE artifact_daily_v2 ADD COLUMN first_id BIGINT NULL");
            } catch (org.springframework.dao.DataAccessException e) {
                Throwable cause = e.getMostSpecificCause();
                if (!(cause instanceof java.sql.SQLException)
                        || ((java.sql.SQLException) cause).getErrorCode() != 1060) { throw e; }
            }
        } catch (RuntimeException e) {
            log.warn("趋势库建表失败（联调时检查 sync_monitor 库与账号权限）: {}", e.getMessage());
        }
    }

    @Scheduled(cron = "0 8 * * * ?")
    public synchronized void sampleHourly() {
        sampleBacklog();
        sampleFilesystem();
        accumulateTodayArtifacts();
        recomputeTodayDownloads();
        refreshReusedBytes();
    }

    private void sampleBacklog() {
        try {
            Map<String, Long> pending = new HashMap<String, Long>();
            db360.query("SELECT hospital_code, COUNT(*) FROM sync_job WHERE state IN "
                    + SyncStates.IN_FLIGHT + " GROUP BY hospital_code", rs -> {
                pending.put(rs.getString(1), rs.getLong(2));
            });
            java.sql.Timestamp sampledAt = new java.sql.Timestamp(System.currentTimeMillis());
            for (MonitorProperties.Hospital h : properties.getHospitals()) {
                // 多 ledger code 聚合到展示 code（医院11 系三码 → xxx11 一行）
                long value = 0;
                for (String lc : h.ledgerCodes()) {
                    Long v = pending.get(lc);
                    if (v != null) { value += v; }
                }
                // 查询成功的空集就是零积压；全院同一时间戳才能准确合并曲线。
                dbMon.update("INSERT INTO backlog_sample (ts, hospital_code, pending) "
                        + "VALUES (?, ?, ?)", sampledAt, h.getCode(), (int) Math.min(value, Integer.MAX_VALUE));
            }
        } catch (RuntimeException e) {
            log.warn("积压采样失败: {}", e.getMessage());
        }
    }

    private void sampleFilesystem() {
        try {
            FileStore store = FilesystemProbe.mountedStore(properties.getMountPoint());
            insertFsSample(properties.getMountPoint(), store);
        } catch (Exception e) {
            log.warn("挂载点采样失败（{}）: {}", properties.getMountPoint(), e.getMessage());
        }
    }

    private void insertFsSample(String mount, FileStore store) throws Exception {
        double totalGb = store.getTotalSpace() / 1_073_741_824.0;
        double usedGb = totalGb - store.getUsableSpace() / 1_073_741_824.0;
        dbMon.update("INSERT INTO fs_sample (ts, mount, total_gb, used_gb) "
                + "VALUES (NOW(), ?, ?, ?)", mount, totalGb, usedGb);
    }

    /**
     * 今日同步量小时级累加（全局行 + 按院行）：每整点过 8 分把书签窗口
     * (上次书签, 当前 max(id)] 的 count/sum 加算进当日行并前移书签——
     * 每次只碰约 1 小时的增量，卡片/详情读自建库（≤1h 滞后），不打大表。
     * 当日行不存在（部署首日 / 每日首个 tick）只立书签不回溯，
     * 自前一日起的窗口归 00:23 结算收尾，链不断、不双计。
     */
    private void accumulateTodayArtifacts() {
        try {
            Long nowMax = db360.queryForObject("SELECT MAX(id) FROM sync_artifact", Long.class);
            if (nowMax == null) { return; }
            java.sql.Date day = java.sql.Date.valueOf(LocalDate.now());
            advanceRow(day, GLOBAL_ROW, null, nowMax);
            for (MonitorProperties.Hospital h : properties.getHospitals()) {
                advanceRow(day, h.getCode(), h.ledgerCodes(), nowMax);
            }
        } catch (RuntimeException e) {
            log.warn("今日同步量累加失败: {}", e.getMessage());
        }
    }

    /** 行推进：已存在则窗口加算；不存在则立 nowMax 书签（不回溯铁律） */
    private void advanceRow(java.sql.Date day, String code, List<String> ledgerCodes, long nowMax) {
        LongHolder last = readBookmark(day, code);
        if (!last.found) {
            seedRow(day, code, nowMax);
            return;
        }
        accumulateWindow(day, null, code, ledgerCodes, last.value, nowMax);
    }

    /**
     * 窗口 (from, upper] 的 count/sum 加算进行行并前移书签；from >= upper 不动作。
     * 单批 id 跨度有界（{@link #CATCHUP_BATCH_IDS}）：正常小时增量一批完成（与拆批前
     * 行为一致）；停摆/回灌大区间拆批推进，每批独立查询 + 独立加算 UPSERT——中间书签
     * 批批落库，中断后从中间书签续追。整窗仍在本轮内追平（日结算"缺口整段归入昨日"
     * 的契约依赖整窗完成，不做轮次上限；单条 SQL 预算 600 秒 + 批间暂停构成节奏）。
     * 断点行两种：bookmarkDay=null 时断点=本行书签（UPSERT 的 GREATEST 书签即断点，
     * 自身可续追）；补账路径传 prevDay——断点在**前行**书签（本行书签不低于窗口上沿，
     * 加算推不动它），每批把窗口加算与前行书签推进放进同一监控库事务成对提交
     * （20261001 外审 P2-1：两写分离时，"加算已落而书签未推"的间隙中断会让重放把
     * 同窗再计一遍；成对提交后中断，书签停在已完成批右沿，重放只补剩余窗口）。
     */
    private void accumulateWindow(java.sql.Date day, java.sql.Date bookmarkDay, String code,
                                  List<String> ledgerCodes, long from, long upper) {
        while (from < upper) {
            long to = Math.min(upper, from + CATCHUP_BATCH_IDS);
            final long[] win = new long[3];
            if (ledgerCodes == null) {
                db360.query("SELECT COUNT(*), COALESCE(SUM(COALESCE(r.original_size, a.file_size)), 0), "
                                + "COALESCE(SUM(r.original_size), 0) FROM sync_artifact a "
                                + "LEFT JOIN sync_artifact_reuse r ON r.artifact_id = a.id "
                                + "WHERE a.id > ? AND a.id <= ?", rs -> {
                            win[0] = rs.getLong(1);
                            win[1] = rs.getLong(2);
                            win[2] = rs.getLong(3);
                        }, from, to);
            } else {
                Object[] args = new Object[ledgerCodes.size() + 2];
                args[0] = from;
                args[1] = to;
                for (int i = 0; i < ledgerCodes.size(); i++) { args[i + 2] = ledgerCodes.get(i); }
                db360.query("SELECT COUNT(*), COALESCE(SUM(COALESCE(r.original_size, a.file_size)), 0), "
                                + "COALESCE(SUM(r.original_size), 0) FROM sync_artifact a "
                                + "LEFT JOIN sync_artifact_reuse r ON r.artifact_id = a.id "
                                + "JOIN sync_job j ON j.id = a.job_id WHERE a.id > ? AND a.id <= ? "
                                + "AND j.hospital_code IN (" + placeholders(ledgerCodes.size()) + ")", rs -> {
                            win[0] = rs.getLong(1);
                            win[1] = rs.getLong(2);
                            win[2] = rs.getLong(3);
                        }, args);
            }
            final long rangeFrom = from;
            // 字节、覆盖区间与书签一同提交，后续状态变化按原区间扣回，不猜日界。
            monitorTransaction.execute(status -> {
                dbMon.update(UPSERT_ADDITIVE, day, code, win[0], win[1] - win[2], to);
                recordByteWindow(day, "D", code, rangeFrom, to, win[2]);
                if (bookmarkDay != null) { pushBookmark(bookmarkDay, code, to); }
                return null;
            });
            from = to;
            if (from < upper) {
                log.debug("书签追赶批次完成（{} {}，last_id={}，剩余至 {}）", day, code, to, upper);
                try { Thread.sleep(CATCHUP_BATCH_PAUSE_MS); }
                catch (InterruptedException ie) {
                    // 已入库批次不回滚：中间书签已落库，下个整点 tick 从断点续追
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** 书签推进到 to（单调只进，低于现值不动作）；补账路径与窗口加算同事务成对调用 */
    private void pushBookmark(java.sql.Date day, String code, long to) {
        dbMon.update("UPDATE artifact_daily_v2 SET last_id = ? "
                + "WHERE day = ? AND hospital_code = ? AND last_id < ?", to, day, code, to);
    }

    private void recomputeTodayDownloads() {
        try {
            LocalDate today = LocalDate.now();
            java.sql.Date windowFrom = java.sql.Date.valueOf(today.minusDays(1));
            Map<String, String> display = displayMap();
            // key = "yyyy-MM-dd|展示 code" → {files, bytes}；全局行由各院行求和，不再单发全表扫
            final Map<String, long[]> byDayCode = new HashMap<String, long[]>();
            db360.query("SELECT j.hospital_code, DATE(j.last_state_changed_at), COUNT(*), "
                    + "COALESCE(SUM(CASE WHEN a.state = 'REUSED' THEN 0 ELSE a.file_size END), 0) FROM sync_artifact a "
                    + "JOIN sync_job j ON j.id = a.job_id WHERE j.last_state_changed_at >= ? "
                    + "AND j.state IN " + SyncStates.DOWNLOADED
                    + " AND a.state <> 'FAILED'"
                    + " GROUP BY j.hospital_code, DATE(j.last_state_changed_at)", rs -> {
                String code = display.get(rs.getString(1));
                if (code == null) { return; }
                String key = rs.getDate(2) + "|" + code;
                long[] v = byDayCode.get(key);
                if (v == null) { v = new long[2]; byDayCode.put(key, v); }
                v[0] += rs.getLong(3);
                v[1] += rs.getLong(4);
            }, windowFrom);
            // 大表聚合在事务外，算完的整批结果经监控库单事务原子发布（含全局行）：
            // 任一行写失败整批回滚，库中保留上一批完整数据（卡片与 KPI 同批一致）
            monitorTransaction.execute(status -> {
                for (LocalDate d = today.minusDays(1); !d.isAfter(today); d = d.plusDays(1)) {
                    java.sql.Date day = java.sql.Date.valueOf(d);
                    long globalFiles = 0;
                    long globalBytes = 0;
                    for (MonitorProperties.Hospital h : properties.getHospitals()) {
                        long[] v = byDayCode.get(day + "|" + h.getCode());
                        long f = v == null ? 0L : v[0];
                        long b = v == null ? 0L : v[1];
                        upsertDownloadDaily(day, h.getCode(), f, b);
                        globalFiles += f;
                        globalBytes += b;
                    }
                    upsertDownloadDaily(day, GLOBAL_ROW, globalFiles, globalBytes);
                }
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("今日同步量重算失败: {}", e.getMessage());
        }
    }

    private void upsertDownloadDaily(java.sql.Date day, String code, long files, long bytes) {
        dbMon.update("INSERT INTO download_daily (day, hospital_code, files, bytes) "
                + "VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE files = VALUES(files), "
                + "bytes = VALUES(bytes)", day, code, files, bytes);
    }

    /**
     * 每日 00:23 结算：①昨日各行收尾到当日锚点（含停摆缺口——缺行则接各自链上
     * 前一行，缺口整段归入昨日，链不断、总量不丢）；②链缺口补账（错过的结算留下
     * 的窗口空档，20260930 审计修复，见 {@link #closeChainGaps}）；③昨日行并入
     * 累计量 artifact_total_v2（单条 INSERT..SELECT 原子并账，settled_through 幂等）；
     * ④累计量基线缺失时做一次性全量聚合（id ≤ 当日全局锚点；分批断点可续，
     * 见 {@link #bootstrapTotals}；移交独立执行器、结算线程交发即返回，夜间执行，仅此一次）。
     * 日界按书签链切分，结算点附近的分钟级归属偏差是口径约定。
     */
    @Scheduled(cron = "0 23 0 * * ?")
    public synchronized void settleDailyArtifacts() {
        try {
            LocalDate today = LocalDate.now();
            LocalDate yesterday = today.minusDays(1);
            Long nowMax = db360.queryForObject("SELECT MAX(id) FROM sync_artifact", Long.class);
            if (nowMax == null) { return; }

            // 当日锚点：00:08 首个累加 tick 已立；没立（监控刚起/昨夜停机）现在补立
            Map<String, List<String>> rows = new java.util.LinkedHashMap<String, List<String>>();
            rows.put(GLOBAL_ROW, null);
            for (MonitorProperties.Hospital h : properties.getHospitals()) {
                rows.put(h.getCode(), h.ledgerCodes());
            }
            Map<String, Long> anchors = new HashMap<String, Long>();
            for (Map.Entry<String, List<String>> e : rows.entrySet()) {
                anchors.put(e.getKey(),
                        ensureRow(java.sql.Date.valueOf(today), e.getKey(), nowMax));
            }

            for (Map.Entry<String, List<String>> e : rows.entrySet()) {
                finalizeRow(java.sql.Date.valueOf(yesterday), e.getKey(), e.getValue(),
                        anchors.get(e.getKey()));
            }
            closeChainGaps(java.sql.Date.valueOf(yesterday), rows);
            settleTotals(java.sql.Date.valueOf(yesterday), anchors.get(GLOBAL_ROW));
            refreshReusedBytes();
        } catch (RuntimeException e) {
            log.warn("每日结算失败: {}", e.getMessage());
        }
    }

    private void closeChainGaps(java.sql.Date yesterday, Map<String, List<String>> rows) {
        java.sql.Date through;
        try {
            through = dbMon.queryForObject(
                    "SELECT settled_through FROM artifact_total_v2 WHERE hospital_code = ?",
                    java.sql.Date.class, GLOBAL_ROW);
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return;   // 基线未建立：全历史由基线聚合覆盖，缺口补账无意义
        }
        if (through == null) { return; }
        for (Map.Entry<String, List<String>> e : rows.entrySet()) {
            final java.util.List<Object[]> chain = new java.util.ArrayList<Object[]>();
            dbMon.query("SELECT day, first_id, last_id FROM artifact_daily_v2 "
                            + "WHERE hospital_code = ? AND day <= ? ORDER BY day ASC", rs -> {
                        long first = rs.getLong(2);
                        chain.add(new Object[]{rs.getDate(1), rs.wasNull() ? null : first,
                                rs.getLong(3)});
                    }, e.getKey(), yesterday);
            java.sql.Date prevDay = null;
            long prevLast = 0L;
            for (Object[] row : chain) {
                java.sql.Date day = (java.sql.Date) row[0];
                Long firstId = (Long) row[1];
                long lastId = (Long) row[2];
                if (prevDay != null && firstId != null && prevLast < firstId) {
                    if (day.after(through)) {
                        log.info("artifact_daily_v2 链缺口补账（{} {}：书签 {} → 锚点 {}，归入本行）",
                                e.getKey(), day, prevLast, firstId);
                        // 断点行=prevDay：每批（加算+前行书签推进）同事务成对提交，
                        // 中断从已完成批右沿续补（见 accumulateWindow javadoc）
                        accumulateWindow(day, prevDay, e.getKey(), e.getValue(), prevLast, firstId);
                    } else {
                        log.warn("artifact_daily_v2 历史链缺口跳过补账（{} {}：书签 {} → 锚点 {}，"
                                + "已结算区间——基线晚于缺口已随基线并入，补则双计；基线早于缺口"
                                + "则不可安全重算）", e.getKey(), day, prevLast, firstId);
                        pushBookmark(prevDay, e.getKey(), firstId);
                    }
                }
                prevDay = day;
                prevLast = lastId;
            }
        }
    }

    /** 日初锚点不可随小时累加前移；旧行无锚点时拒绝猜测，避免跨日重复并账。 */
    private long ensureRow(java.sql.Date day, String code, long nowMax) {
        LongHolder last = readBookmark(day, code);
        if (last.found) {
            Long anchor = dbMon.queryForObject(
                    "SELECT first_id FROM artifact_daily_v2 WHERE day = ? AND hospital_code = ?",
                    Long.class, day, code);
            if (anchor == null) { throw new IllegalStateException("旧版本日行缺少日初锚点，需核对历史结算: " + day + "/" + code); }
            return anchor;
        }
        seedRow(day, code, nowMax);
        return nowMax;
    }

    /**
     * 昨日行收尾到当日锚点 upper：行已存在则窗口 = (昨日书签, upper]；
     * 缺行则接链上前一行书签建行（停摆缺口整段归入昨日）；链上首行只立锚不回溯。
     */
    private void finalizeRow(java.sql.Date day, String code, List<String> ledgerCodes, long upper) {
        LongHolder last = readBookmark(day, code);
        long from;
        if (last.found) {
            from = last.value;
        } else {
            LongHolder prev = new LongHolder();
            dbMon.query("SELECT last_id FROM artifact_daily_v2 WHERE hospital_code = ? AND day < ? "
                    + "ORDER BY day DESC LIMIT 1", rs -> {
                prev.value = rs.getLong(1);
                prev.found = true;
            }, code, day);
            if (!prev.found) {
                seedRow(day, code, upper);
                log.info("artifact_daily_v2 首行书签已建立（{} {}，last_id={}），自次日起逐日结算",
                        day, code, upper);
                return;
            }
            from = prev.value;
            seedRow(day, code, from);
        }
        accumulateWindow(day, null, code, ledgerCodes, from, upper);
    }

    /**
     * 累计量并账：基线缺失 → 一次性全量聚合（夜间执行仅此一次，此后逐日增量）；
     * 已有基线 → 昨日行单条 INSERT..SELECT 原子加算，settled_through 已覆盖则跳过（幂等）。
     */
    private void settleTotals(java.sql.Date yesterday, long todayAnchor) {
        Integer hasBaseline = dbMon.queryForObject(
                "SELECT COUNT(*) FROM artifact_total_v2 WHERE hospital_code = ?",
                Integer.class, GLOBAL_ROW);
        if (hasBaseline == null || hasBaseline == 0) {
            if (!properties.isTrendBaselineV2Enabled()) {
                log.info("累计量基线未开启（sync-monitor.trend-baseline-v2-enabled=false），跳过首次全量聚合，累计量保持为空");
                return;
            }
            submitBaseline(yesterday, todayAnchor);
            return;
        }
        java.sql.Date through = dbMon.queryForObject(
                "SELECT settled_through FROM artifact_total_v2 WHERE hospital_code = ?",
                java.sql.Date.class, GLOBAL_ROW);
        if (through == null || !through.before(yesterday)) { return; }
        dbMon.update("INSERT INTO artifact_total_v2 (hospital_code, files, bytes, settled_through) "
                + "SELECT d.hospital_code, SUM(d.files), SUM(d.bytes), ? FROM artifact_daily_v2 d "
                + "LEFT JOIN artifact_total_v2 t ON t.hospital_code = d.hospital_code "
                + "WHERE d.day <= ? AND (t.settled_through IS NULL OR d.day > t.settled_through) "
                + "GROUP BY d.hospital_code "
                + "ON DUPLICATE KEY UPDATE files = files + VALUES(files), "
                + "bytes = bytes + VALUES(bytes), settled_through = VALUES(settled_through)",
                yesterday, yesterday);
        log.info("artifact_total_v2 昨日并账完成（{}）", yesterday);
    }

    private void bootstrapTotals(java.sql.Date yesterday, long upTo) {
        try {
            if (hasLegacyProgress()) {
                // 旧版进度按展示 code 记账，无法无损拆回原始 code：弃用全部进度
                // 从 0 重扫（基线是绝对值发布，重扫只费时不失正确性）。格式以落库
                // 标记为准、不看键名——展示 code 改名会漏检、原始 code 与展示
                // code 同名会误判整面重扫（2026-10-09 外审）
                log.warn("检出旧格式（按展示 code 记账）的基线进度，弃用并从 0 全量重扫");
                dbMon.update("DELETE FROM artifact_baseline_progress");
            }
            long from = 0;
            for (long[] p : readBaselineProgress().values()) {
                from = Math.max(from, p[3]);
            }
            if (from < upTo) {
                log.info("artifact_total_v2 基线分批聚合{}（sync_artifact id ({}, {}]，单批 {} id、批间 {}ms）",
                        from == 0 ? "启动" : "断点续跑", from, upTo, CATCHUP_BATCH_IDS, CATCHUP_BATCH_PAUSE_MS);
            }
            while (from < upTo) {
                long to = Math.min(upTo, from + CATCHUP_BATCH_IDS);
                final long[] global = new long[3];
                final Map<String, long[]> batch = new HashMap<String, long[]>();
                db360.query("SELECT j.hospital_code, COUNT(*), COALESCE(SUM(COALESCE(r.original_size, a.file_size)), 0), "
                                + "COALESCE(SUM(r.original_size), 0) FROM sync_artifact a "
                                + "LEFT JOIN sync_artifact_reuse r ON r.artifact_id = a.id "
                                + "LEFT JOIN sync_job j ON j.id = a.job_id "
                                + "WHERE a.id > ? AND a.id <= ? GROUP BY j.hospital_code", rs -> {
                            long files = rs.getLong(2), gross = rs.getLong(3), excluded = rs.getLong(4);
                            global[0] += files;
                            global[1] += gross;
                            global[2] += excluded;
                            String raw = rs.getString(1);
                            if (raw == null) { return; }
                            long[] v = batch.get(raw);
                            if (v == null) { v = new long[3]; batch.put(raw, v); }
                            v[0] += files;
                            v[1] += gross;
                            v[2] += excluded;
                        }, from, to);
                final long batchTo = to;
                monitorTransaction.execute(status -> {
                    for (Map.Entry<String, long[]> e : batch.entrySet()) {
                        dbMon.update(BASELINE_PROGRESS_ADDITIVE, e.getKey(),
                                e.getValue()[0], e.getValue()[1], e.getValue()[2], batchTo);
                    }
                    dbMon.update(BASELINE_PROGRESS_ADDITIVE, GLOBAL_ROW,
                            global[0], global[1], global[2], batchTo);
                    return null;
                });
                from = to;
                if (from < upTo) {
                    log.debug("基线聚合批次完成（last_id={}，剩余至 {}）", batchTo, upTo);
                    try { Thread.sleep(CATCHUP_BATCH_PAUSE_MS); }
                    catch (InterruptedException ie) {
                        // 已入库批次的进度留存，下次结算从断点续扫
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            // 末段发布回 TrendSampler 监视器（2026-10-08 外审 R1）：小时/日结算的
            // 统计修正（refreshReusedBytes 先快照全部窗口再按 baseline==null 分流）
            // 与基线发布的 totals/T 窗必须互斥——否则扣回拿着无 T 窗的过期快照把
            // 发布已净扣的副本字节再扣一遍（永久低估、无自愈）。历史扫描仍在后台。
            synchronized (this) {
                publishBaseline(yesterday, upTo);
            }
        } catch (RuntimeException e) {
            log.warn("累计量基线聚合失败（进度已留存，下次结算断点续跑）: {}", e.getMessage());
        }
    }

    /** 基线进度读回：hospital_code → {files, gross, excluded, last_id}（空表=全新开始） */
    private Map<String, long[]> readBaselineProgress() {
        final Map<String, long[]> progress = new HashMap<String, long[]>();
        dbMon.query("SELECT hospital_code, files, gross_bytes, excluded_bytes, last_id "
                + "FROM artifact_baseline_progress", rs -> {
            progress.put(rs.getString(1),
                    new long[]{rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)});
        });
        return progress;
    }

    /** 旧格式（分批首版，按展示 code 记账）进度探针：以落库格式标记 fmt 为准
     *  （2=原始台账 code 记账），不看键名——展示 code 改名后旧键不在当前配置
     *  会漏检，原始 code 与展示 code 同名的新版行会被误判清表重扫。旧表无
     *  fmt 列由 ensureTables 补齐，存量行落默认 1=旧格式（无法证明新版格式，
     *  保守弃用重扫，绝对值发布不失正确性）。 */
    private boolean hasLegacyProgress() {
        Integer legacy = dbMon.queryForObject(
                "SELECT COUNT(*) FROM artifact_baseline_progress WHERE fmt <> 2", Integer.class);
        return legacy != null && legacy > 0;
    }

    /** 基线移交独立执行器（2026-10-08 外审 R1）：结算线程交发即返回，小时级的
     *  分批扫描在自有单线程上跑、不占公共调度线程也不持 TrendSampler 监视器；
     *  在途防重入（跨夜仍在跑/次晚结算重入直接让路）；任务先复核全局完成标记
     *  ——提交与执行之间已被发布的极端形态不重扫。进度留痕，未完成的基线由
     *  次晚结算再次提交续跑。 */
    private void submitBaseline(java.sql.Date yesterday, long upTo) {
        if (!baselineInFlight.compareAndSet(false, true)) {
            log.info("累计量基线聚合仍在进行，本次结算不再提交");
            return;
        }
        try {
            baselineExecutor().execute(() -> {
                try {
                    Integer done = dbMon.queryForObject(
                            "SELECT COUNT(*) FROM artifact_total_v2 WHERE hospital_code = ?",
                            Integer.class, GLOBAL_ROW);
                    if (done != null && done > 0) {
                        log.info("累计量基线已完成（提交与执行之间已发布），本次跳过");
                        return;
                    }
                    bootstrapTotals(yesterday, upTo);
                } finally {
                    baselineInFlight.set(false);
                }
            });
        } catch (RuntimeException e) {
            baselineInFlight.set(false);
            throw e;
        }
    }

    /** 惰性单线程守护执行器（守护=不挡停机；shutdownNow 中断批间 sleep，进度留存续跑） */
    private java.util.concurrent.Executor baselineExecutor() {
        java.util.concurrent.Executor executor = baselineExecutor;
        if (executor == null) {
            synchronized (this) {
                if (baselineExecutor == null) {
                    baselineExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                        Thread thread = new Thread(r, "trend-baseline-bootstrap");
                        thread.setDaemon(true);
                        return thread;
                    });
                }
                executor = baselineExecutor;
            }
        }
        return executor;
    }

    @PreDestroy
    public void stopBaselineExecutor() {
        java.util.concurrent.Executor executor = baselineExecutor;
        if (executor instanceof java.util.concurrent.ExecutorService) {
            ((java.util.concurrent.ExecutorService) executor).shutdownNow();
        }
    }

    /** 末段发布：读回进度（含此前夜次的累计，按原始台账 code 记账），监控库单事务
     *  原子发布绝对值 totals、整段 T 窗 (0, 右沿] 与全局行（存在性=完成标记），
     *  同事务清空进度；任何一写失败整体回滚，进度留存下次重试。窗口右沿取进度
     *  实值——断点已越过当日锚点的极端形态下如实反映已扫区间。分院值=该院
     *  ledgerCodes 各原始 code 进度之和，按发布时的当前配置归并（2026-10-08
     *  外审 R2：续跑期间新增/改并医院不丢前段）。 */
    private void publishBaseline(java.sql.Date yesterday, long upTo) {
        Map<String, long[]> progress = readBaselineProgress();
        long[] globalRow = progress.get(GLOBAL_ROW);
        long covered = globalRow == null ? upTo : Math.max(upTo, globalRow[3]);
        long globalFiles = globalRow == null ? 0 : globalRow[0];
        long globalNetBytes = globalRow == null ? 0 : globalRow[1] - globalRow[2];
        monitorTransaction.execute(status -> {
            for (MonitorProperties.Hospital h : properties.getHospitals()) {
                long files = 0, gross = 0, excluded = 0;
                for (String ledgerCode : h.ledgerCodes()) {
                    long[] v = progress.get(ledgerCode);
                    if (v == null) { continue; }
                    files += v[0];
                    gross += v[1];
                    excluded += v[2];
                }
                upsertTotal(h.getCode(), files, gross - excluded, yesterday);
                recordByteWindow(yesterday, "T", h.getCode(), 0, covered, excluded);
            }
            upsertTotal(GLOBAL_ROW, globalFiles, globalNetBytes, yesterday);
            recordByteWindow(yesterday, "T", GLOBAL_ROW, 0, covered, globalRow == null ? 0 : globalRow[2]);
            dbMon.update("DELETE FROM artifact_baseline_progress");
            return null;
        });
        log.info("artifact_total_v2 基线建立完成（id <= {}，全局 {} 文件）", covered, globalFiles);
    }

    /** 基线绝对值写入（基线行不存在，非加算） */
    private void upsertTotal(String code, long files, long bytes, java.sql.Date through) {
        dbMon.update("INSERT INTO artifact_total_v2 (hospital_code, files, bytes, settled_through) "
                + "VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE files = VALUES(files), "
                + "bytes = VALUES(bytes), settled_through = VALUES(settled_through)",
                code, files, bytes, through);
    }

    /** 相邻小时窗口合并；缺口补账保留独立区间，不能由日书签反推历史归属。 */
    private void recordByteWindow(java.sql.Date day, String kind, String code,
                                  long from, long to, long excluded) {
        int merged = dbMon.update("UPDATE artifact_byte_window SET last_id = ?, "
                + "excluded_bytes = excluded_bytes + ? WHERE hospital_code = ? AND kind = ? "
                + "AND day = ? AND last_id = ?", to, excluded, code, kind, day, from);
        if (merged == 0) {
            dbMon.update("INSERT INTO artifact_byte_window "
                    + "(day, kind, hospital_code, first_id, last_id, excluded_bytes) VALUES (?, ?, ?, ?, ?, ?)",
                    day, kind, code, from, to, excluded);
        }
    }

    /**
     * REUSED 可以晚于日结算：只汇总副本窄表，按已记录的实际入账区间修正历史日行/累计。
     * 不以自增事件水位推进，避免并发事务乱序提交漏账。单实例定时任务串行执行。
     */
    private void refreshReusedBytes() {
        try {
            java.util.List<Object[]> windows = new java.util.ArrayList<>();
            dbMon.query("SELECT day, kind, hospital_code, first_id, last_id, excluded_bytes "
                    + "FROM artifact_byte_window ORDER BY hospital_code, kind, day, first_id", rs -> {
                        windows.add(new Object[]{rs.getDate(1), rs.getString(2), rs.getString(3),
                                rs.getLong(4), rs.getLong(5), rs.getLong(6)});
                    });
            Map<String, java.sql.Date> baselineDays = new HashMap<>();
            Map<String, List<String>> codes = new HashMap<>();
            for (MonitorProperties.Hospital h : properties.getHospitals()) { codes.put(h.getCode(), h.ledgerCodes()); }
            for (Object[] w : windows) {
                if ("T".equals(w[1])) { baselineDays.put((String) w[2], (java.sql.Date) w[0]); }
            }
            for (Object[] w : windows) {
                java.sql.Date day = (java.sql.Date) w[0];
                String kind = (String) w[1], code = (String) w[2];
                List<String> ledgerCodes = codes.get(code);
                if (!GLOBAL_ROW.equals(code) && ledgerCodes == null) { continue; }
                java.util.List<Object> args = new java.util.ArrayList<>();
                args.add(w[3]); args.add(w[4]);
                String sql = "SELECT COALESCE(SUM(original_size), 0) FROM sync_artifact_reuse "
                        + "WHERE artifact_id > ? AND artifact_id <= ?";
                if (ledgerCodes != null) {
                    sql += " AND hospital_code IN (" + placeholders(ledgerCodes.size()) + ")";
                    args.addAll(ledgerCodes);
                }
                Long excluded = db360.queryForObject(sql, Long.class, args.toArray());
                if (excluded == null) { throw new IllegalStateException("副本字节聚合缺少结果"); }
                long delta = (Long) w[5] - excluded;
                if (delta == 0) { continue; }
                if (delta > 0) { throw new IllegalStateException("副本事实减少，需核对台账，不能自动增加存储字节"); }
                java.sql.Date baseline = baselineDays.get(code);
                monitorTransaction.execute(status -> {
                    if ("D".equals(kind)) {
                        dbMon.update("UPDATE artifact_daily_v2 SET bytes = bytes + ? WHERE day = ? AND hospital_code = ?",
                                delta, day, code);
                    }
                    // 基线已包含的日行只改趋势，由 T 窗口修正累计，不能重复扣。
                    if ("T".equals(kind) || baseline == null || day.after(baseline)) {
                        dbMon.update("UPDATE artifact_total_v2 SET bytes = bytes + ? "
                                + "WHERE hospital_code = ? AND settled_through >= ?", delta, code, day);
                    }
                    dbMon.update("UPDATE artifact_byte_window SET excluded_bytes = ? "
                            + "WHERE hospital_code = ? AND kind = ? AND day = ? AND first_id = ?",
                            excluded, code, kind, day, w[3]);
                    return null;
                });
            }
        } catch (RuntimeException e) {
            log.warn("副本字节修正失败（保留检查点，下轮重试）: {}", e.getMessage());
        }
    }

    private LongHolder readBookmark(java.sql.Date day, String code) {
        LongHolder last = new LongHolder();
        dbMon.query("SELECT last_id FROM artifact_daily_v2 WHERE day = ? AND hospital_code = ?",
                rs -> {
                    last.value = rs.getLong(1);
                    last.found = true;
                }, day, code);
        return last;
    }

    private void seedRow(java.sql.Date day, String code, long anchor) {
        dbMon.update("INSERT IGNORE INTO artifact_daily_v2 (day, hospital_code, files, bytes, last_id, first_id) "
                + "VALUES (?, ?, 0, 0, ?, ?)", day, code, anchor, anchor);
    }

    /** 台账 code → 展示 code（医院11 系三码归 xxx11） */
    private Map<String, String> displayMap() {
        Map<String, String> display = new HashMap<String, String>();
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            for (String lc : h.ledgerCodes()) { display.put(lc, h.getCode()); }
        }
        return display;
    }

    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) { if (i > 0) { sb.append(','); } sb.append('?'); }
        return sb.toString();
    }

    /** 单值持有器（JdbcTemplate 回调取值用） */
    private static final class LongHolder {
        long value;
        boolean found;
    }
}
