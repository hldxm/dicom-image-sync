package com.ykys.syncmonitor.collect.model;

import java.util.List;

/**
 * 服务状态页数据：主服务进程 + 依赖健康 + 监控自身 + 主机资源。
 *
 * <p>live 模式下全部来自只读探测（/proc 文件 + SELECT 1 + SeaweedFS 状态 GET），
 * 不执行任何系统命令、不依赖任何代理；Windows 开发机无 /proc，host/service 置空并说明。
 */
public class SystemData {

    public String generatedAt;
    public String mode;
    public List<String> warnings;
    /** 主机/进程探测不可用时的说明（如 Windows 开发机）；正常为 null */
    public String note;

    /** 主服务进程探测；null = 未配置 process-pattern（探测关闭） */
    public ServiceProcess service;
    public SelfStatus self;
    public List<DepStatus> deps;
    /** 主机资源；null = 当前系统不支持 /proc 探测 */
    public HostMetrics host;

    /** 进程状态：running | missing | unknown（unknown = 无法读取进程信息，权限或环境原因） */
    public static class ServiceProcess {
        public String state;
        public String pattern;
        public int pid;
        /** 截断后的完整命令行（排障用） */
        public String cmdline;
        public Long uptimeSeconds;
        /** 跨服务重启累计的运行时长（秒，停机不计，20260930）；null = 累计不可用
         *  （趋势库未就绪/读取失败/探测关闭），页面回落只显示本次运行 */
        public Long cumulativeUptimeSeconds;
        /** 累计首次记录日（yyyy-MM-dd，入库首行定格）；随累计一起为 null */
        public String cumulativeSince;
        /** 单核 = 100%（多线程可超 100） */
        public Double cpuPercent;
        public Double rssGb;
        public Integer threads;
    }

    public static class SelfStatus {
        public long uptimeSeconds;
        /** 跨重启/换包累计的运行时长（秒，停机不计）；null = 累计不可用（趋势库未就绪
         *  或读取失败），页面回落只显示本次运行时长，不把未知当零值 */
        public Long cumulativeUptimeSeconds;
        /** 累计首次记录日（yyyy-MM-dd，入库首行定格）；随累计一起为 null */
        public String cumulativeSince;
        public String javaVersion;
    }

    /** 依赖状态：up | warn | down | off（off = 未启用） */
    public static class DepStatus {
        public String name;
        public String state;
        public String detail;
    }

    public static class HostMetrics {
        public String os;
        public int cpuCores;
        public Double cpuPercent;
        public Double load1;
        public Double load5;
        public Double load15;
        public Double memTotalGb;
        public Double memUsedGb;
        public Double memPercent;
        public Double swapTotalGb;
        public Double swapUsedGb;
        public Double uptimeDays;
        /** 物理盘聚合读写吞吐（MB/s） */
        public Double diskReadMbPerSec;
        public Double diskWriteMbPerSec;
        /** 除 lo 外网卡聚合收发（MB/s） */
        public Double netRxMbPerSec;
        public Double netTxMbPerSec;
    }
}
