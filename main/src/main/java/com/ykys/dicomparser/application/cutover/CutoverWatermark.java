package com.ykys.dicomparser.application.cutover;

import lombok.Data;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 切换水印（代码设计 10.4 冻结字段，v6 台账口径）：审计截面而非领取点——
 * 回滚必须读取同一附件并重新核对台账状态与在途任务，不能只凭时间串恢复。
 * 只由一次性只读工具生成，落发布记录附件，绝不写业务表。
 *
 * <p>v6（PR-V5）：截面数据源由 hsd_exam 单表改为自有台账 sync_job——
 * maxJobId/maxRegisteredAt 锚点、14 态全量计数、REGISTERING 在途核对
 * Oracle 已提交行。旧日期窗口上界（业务日 + lag-days）随 lag-days 退役
 * 删除：FTP 直扫是全量行集，截面即生成时刻本身。artifactVersion=2
 * 标记口径变更，回滚流程按版本识别读取方式。
 *
 * <p>旧介质表排空核对（10.4 切换序"排空旧 jar 该院状态 0/2"）不走代码：
 * 新链路不读介质表（设计约束），由切换流程手工执行只读 SQL（交付脚本
 * cutover-watermark-queries.sql W6）并把结果归档进发布记录——工具侧
 * 只落自有事实（台账锚点/状态截面/扫描水位），不重新耦合退役表。
 */
@Data
public class CutoverWatermark {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private String hospitalCode;
    private String domainId;
    private String generatedAt;
    /** FTP 扫描水位（sync_scan_cursor：path + mtime 双高水位，回滚后旧链路的接管边界参考） */
    private String watermarkPath;
    private String watermarkMtime;
    private Long maxJobId;
    private String maxRegisteredAt;
    private String artifactVersion = "2";
    private String configurationSha256;
    private Set<String> legacyDownloadHospitals;
    private Set<String> legacyRegistrationHospitals;
    private Set<String> newDownloadHospitals;
    private Set<String> newRegistrationHospitals;
    /** 台账状态（14 态）→ count + 最老 first_seen_at，全量 */
    private Map<String, StateSnapshot> stateCountsAndOldestTimes = new LinkedHashMap<String, StateSnapshot>();
    private InFlightSnapshot downloadInFlight;
    private InFlightSnapshot registrationInFlight;
    private ReconciliationSnapshot oracleCommittedButRegistering;

    /** 单状态截面 */
    @Data
    public static class StateSnapshot {
        private long count;
        private String oldestFirstSeenAt;

        public static StateSnapshot of(long count, LocalDateTime oldest) {
            StateSnapshot snapshot = new StateSnapshot();
            snapshot.setCount(count);
            snapshot.setOldestFirstSeenAt(oldest == null ? null : oldest.format(ISO));
            return snapshot;
        }
    }

    /** 在途（按状态段截面表达：领取中尚未迁移的存量） */
    @Data
    public static class InFlightSnapshot {
        private long count;
        private String oldestFirstSeenAt;

        public static InFlightSnapshot of(long count, LocalDateTime oldest) {
            InFlightSnapshot snapshot = new InFlightSnapshot();
            snapshot.setCount(count);
            snapshot.setOldestFirstSeenAt(oldest == null ? null : oldest.format(ISO));
            return snapshot;
        }
    }

    /** Oracle 已提交但台账仍 REGISTERING 的核对结果（抽样，崩溃恢复候选） */
    @Data
    public static class ReconciliationSnapshot {
        private int checkedJobs;
        private int committedButRegistering;
        private List<Long> committedJobIdSamples = new LinkedList<Long>();
    }
}
