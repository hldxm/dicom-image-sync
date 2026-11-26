package com.ykys.syncmonitor.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 监控服务配置（前缀 sync-monitor）。
 *
 * <p>mode=mock：不连任何数据库，返回内置演示数据（本机前端开发用）；
 * mode=live：只读连接 360_db（台账六表）+ sync_monitor（自身趋势库）。
 * 凭据一律走环境变量占位，缺省值仅供本地 mock。
 */
@ConfigurationProperties(prefix = "sync-monitor")
public class MonitorProperties {

    /** mock | live */
    private String mode = "mock";
    /** 快照采集周期（分钟）：每周期在周期尾前 2 分钟预热、整点统一发布，页面只读现成快照 */
    private int snapshotMinutes = 5;
    /** 下载门禁同口径的停摆红线 */
    private int redlinePercent = 95;
    /** 黄色预警线 */
    private int warnPercent = 85;
    /** 页面查询 SQL 执行上限（秒）：超限抛错走既有降级（零值+黄条），慢查询不再
     *  无限占用生产库连接——前端超时只断浏览器等待，这里才断数据库工作 */
    private int queryTimeoutSeconds = 10;
    /** 累计量首次基线（全历史 COUNT/SUM，生产大表分钟级扫描）默认关闭：只允许
     *  显式开启做受控初始化，禁止新部署监控在夜间结算时自动触发 */
    private boolean trendBaselineEnabled = false; // 旧配置保留绑定，不授权新版重建。
    private boolean trendBaselineV2Enabled = false;
    /** 共享挂载点：存储水位（df 口径）的探测锚点，影子期院级目录未建时依然可探测 */
    private String mountPoint = "/home/xxxSoftware/mount";

    private Db db360 = new Db();
    private Db monitorDb = new Db();
    private List<Hospital> hospitals = new ArrayList<>();
    private Seaweed seaweed = new Seaweed();
    private Service service = new Service();
    private WriteProbe writeProbe = new WriteProbe();
    private Throughput throughput = new Throughput();

    public static class Db {
        private String url;
        private String username;
        private String password;
        private int maximumPoolSize = 4;

        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public int getMaximumPoolSize() { return maximumPoolSize; }
        public void setMaximumPoolSize(int maximumPoolSize) { this.maximumPoolSize = maximumPoolSize; }
    }

    public static class Hospital {
        /** 展示/路由/趋势库使用的 code（一张卡） */
        private String code;
        private String name;
        private String finalRoot;
        /** 台账里的实际 code 列表（医院11 系三码分列聚合成一卡）；缺省即 [code] */
        private List<String> codes = new ArrayList<>();
        /** 现应当扫描的通道（扫描健康判定集）；缺省即 codes 全部。心跳对启用通道
         *  逐个判断取最差（防单通道停扫被健康通道掩盖），某通道停用（历史聚合
         *  仍在 codes）时从这里剔除，停用游标不参与心跳、不长期误报 */
        private List<String> activeCodes = new ArrayList<>();
        /** 实际台账 code -> 启用来源 ID；空串表示主来源。未配置的 code 保持全来源判定。 */
        private java.util.Map<String, List<String>> activeSources = new java.util.LinkedHashMap<>();

        public String getCode() { return code; }
        public void setCode(String code) { this.code = code; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getFinalRoot() { return finalRoot; }
        public void setFinalRoot(String finalRoot) { this.finalRoot = finalRoot; }
        public List<String> getCodes() { return codes; }
        public void setCodes(List<String> codes) { this.codes = codes; }
        public List<String> getActiveCodes() { return activeCodes; }
        public void setActiveCodes(List<String> activeCodes) { this.activeCodes = activeCodes; }
        public java.util.Map<String, List<String>> getActiveSources() { return activeSources; }
        public void setActiveSources(java.util.Map<String, List<String>> activeSources) {
            if (activeSources == null) { throw new IllegalArgumentException("active-sources 不能为 null"); }
            for (java.util.Map.Entry<String, List<String>> entry : activeSources.entrySet()) {
                if (entry.getValue() == null || entry.getValue().isEmpty() || entry.getValue().contains(null)) {
                    throw new IllegalArgumentException("active-sources 每个通道须显式列出至少一个来源，主来源用空串");
                }
            }
            this.activeSources = activeSources;
        }

        /** 查询台账用的 code 集合 */
        public List<String> ledgerCodes() {
            return codes != null && !codes.isEmpty() ? codes : Collections.singletonList(code);
        }

        /** 扫描健康判定集：实际应当扫描的通道；缺省=全部台账 code */
        public List<String> activeLedgerCodes() {
            return activeCodes != null && !activeCodes.isEmpty() ? activeCodes : ledgerCodes();
        }
    }

    /**
     * SeaweedFS 集群采集（只读状态查询 GET，绝不调用管理/写接口）。
     * 只经 master 入口：/cluster/status 选主 → 当任 Leader 的 /dir/status；
     * 不直连 volume server（生产 volume 分散九台存储机、端口段不定，不归监控责任田）。
     */
    public static class Seaweed {
        private boolean enabled = false;
        private String masterUrl = "http://127.0.0.1:9333";
        private int timeoutMs = 4000;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getMasterUrl() { return masterUrl; }
        public void setMasterUrl(String masterUrl) { this.masterUrl = masterUrl; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
    }

    /**
     * 主服务进程探测（服务状态页 + 总览告警）：只读 /proc 匹配 cmdline 特征串。
     * 空字符串 = 关闭探测；仅监控与主服务同机部署时有效（Windows 开发机自动跳过）。
     */
    public static class Service {
        private String processPattern = "";

        public String getProcessPattern() { return processPattern; }
        public void setProcessPattern(String processPattern) { this.processPattern = processPattern; }
    }

    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }
    public int getSnapshotMinutes() { return snapshotMinutes; }
    public void setSnapshotMinutes(int snapshotMinutes) {
        // 非法周期直接拒启（沿用"配置错误即拒启"先例）：0/负数让调度器连一个边界都算不出来
        if (snapshotMinutes < 1) {
            throw new IllegalArgumentException("sync-monitor.snapshot-minutes 必须 >= 1，当前 "
                    + snapshotMinutes + "：0/负数无意义");
        }
        this.snapshotMinutes = snapshotMinutes;
    }
    public int getRedlinePercent() { return redlinePercent; }
    public void setRedlinePercent(int redlinePercent) { this.redlinePercent = redlinePercent; }
    public int getWarnPercent() { return warnPercent; }
    public void setWarnPercent(int warnPercent) { this.warnPercent = warnPercent; }
    public int getQueryTimeoutSeconds() { return queryTimeoutSeconds; }
    public void setQueryTimeoutSeconds(int queryTimeoutSeconds) { this.queryTimeoutSeconds = queryTimeoutSeconds; }
    public boolean isTrendBaselineEnabled() { return trendBaselineEnabled; }
    public void setTrendBaselineEnabled(boolean trendBaselineEnabled) { this.trendBaselineEnabled = trendBaselineEnabled; }
    public boolean isTrendBaselineV2Enabled() { return trendBaselineV2Enabled; }
    public void setTrendBaselineV2Enabled(boolean enabled) { this.trendBaselineV2Enabled = enabled; }
    public String getMountPoint() { return mountPoint; }
    public void setMountPoint(String mountPoint) { this.mountPoint = mountPoint; }
    public Db getDb360() { return db360; }
    public void setDb360(Db db360) { this.db360 = db360; }
    public Db getMonitorDb() { return monitorDb; }
    public void setMonitorDb(Db monitorDb) { this.monitorDb = monitorDb; }
    public List<Hospital> getHospitals() { return hospitals; }
    public void setHospitals(List<Hospital> hospitals) { this.hospitals = hospitals; }
    public Seaweed getSeaweed() { return seaweed; }
    public void setSeaweed(Seaweed seaweed) { this.seaweed = seaweed; }
    public Service getService() { return service; }
    public void setService(Service service) { this.service = service; }
    public WriteProbe getWriteProbe() { return writeProbe; }
    public void setWriteProbe(WriteProbe writeProbe) { this.writeProbe = writeProbe; }
    public Throughput getThroughput() { return throughput; }
    public void setThroughput(Throughput throughput) { this.throughput = throughput; }

    /**
     * 存储写入可用性探针：周期性向 &lt;mount-point&gt;/.sync-monitor-probe/ 写/删一批
     * 小文件（逐文件 fsync），任一失败即红告警——抓"剩余空间充足但写入全失败"的
     * 历史故障形态。对只读原则的刻意例外：只写该目录内本轮随机名原子新建的文件、
     * 随写随删，默认关闭，env 显式开启。
     */
    public static class WriteProbe {
        private boolean enabled = false;
        private int intervalMinutes = 30;
        private int files = 8;
        private int fileSizeKb = 64;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getIntervalMinutes() { return intervalMinutes; }
        public void setIntervalMinutes(int intervalMinutes) {
            // 拒启先例（snapshot-minutes）：0/负数间隔无意义
            if (intervalMinutes < 1) {
                throw new IllegalArgumentException("sync-monitor.write-probe.interval-minutes 必须 >= 1，当前 "
                        + intervalMinutes);
            }
            this.intervalMinutes = intervalMinutes;
        }
        public int getFiles() { return files; }
        public void setFiles(int files) {
            if (files < 1 || files > 64) {
                throw new IllegalArgumentException("sync-monitor.write-probe.files 须在 1..64，当前 "
                        + files + "：单轮写删量要有界");
            }
            this.files = files;
        }
        public int getFileSizeKb() { return fileSizeKb; }
        public void setFileSizeKb(int fileSizeKb) {
            if (fileSizeKb < 1 || fileSizeKb > 1024) {
                throw new IllegalArgumentException("sync-monitor.write-probe.file-size-kb 须在 1..1024，当前 "
                        + fileSizeKb + "：探测文件保持小体量");
            }
            this.fileSizeKb = fileSizeKb;
        }
    }

    /**
     * 吞吐趋势（服务状态页历史卡，2026-09-22 夜窗抽取实验）：/proc 累计计数器
     * 10 秒差值采样写自建趋势库（原始 14 天 + 分钟桶 180 天）；三档载荷每
     * refresh-ms 由服务端自身时钟算好进缓存——页面打开/缩放零查询零计算。
     */
    public static class Throughput {
        private int sampleSeconds = 10;
        private int rawRetentionDays = 14;
        private int minuteRetentionDays = 180;
        private long refreshMs = 600_000L;

        public int getSampleSeconds() { return sampleSeconds; }
        public void setSampleSeconds(int sampleSeconds) {
            // 拒启先例（snapshot-minutes）：0/负数无意义；封顶 10 分钟防配置事故
            if (sampleSeconds < 1 || sampleSeconds > 600) {
                throw new IllegalArgumentException("sync-monitor.throughput.sample-seconds 须在 1..600，当前 "
                        + sampleSeconds);
            }
            this.sampleSeconds = sampleSeconds;
        }
        public int getRawRetentionDays() { return rawRetentionDays; }
        public void setRawRetentionDays(int rawRetentionDays) {
            if (rawRetentionDays < 1) {
                throw new IllegalArgumentException("sync-monitor.throughput.raw-retention-days 必须 >= 1，当前 "
                        + rawRetentionDays);
            }
            this.rawRetentionDays = rawRetentionDays;
        }
        public int getMinuteRetentionDays() { return minuteRetentionDays; }
        public void setMinuteRetentionDays(int minuteRetentionDays) {
            if (minuteRetentionDays < 1) {
                throw new IllegalArgumentException("sync-monitor.throughput.minute-retention-days 必须 >= 1，当前 "
                        + minuteRetentionDays);
            }
            this.minuteRetentionDays = minuteRetentionDays;
        }
        public long getRefreshMs() { return refreshMs; }
        public void setRefreshMs(long refreshMs) {
            if (refreshMs < 10_000L) {
                throw new IllegalArgumentException("sync-monitor.throughput.refresh-ms 必须 >= 10000，当前 "
                        + refreshMs + "：比一个采样周期还短没有意义");
            }
            this.refreshMs = refreshMs;
        }
    }
}
