package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.FailuresData;
import com.ykys.syncmonitor.collect.model.HospitalDetailData;
import com.ykys.syncmonitor.collect.model.OverviewData;
import com.ykys.syncmonitor.collect.model.StorageData;
import com.ykys.syncmonitor.collect.model.SystemData;
import com.ykys.syncmonitor.collect.model.ThroughputData;

/**
 * 页面数据采集器。实现必须线程安全且绝不写生产库：
 * mock 返回演示数据驱动前端开发；live 只读查询 360_db 台账。
 */
public interface Collector {

    OverviewData overview();

    HospitalDetailData hospitalDetail(String code);

    /**
     * @param hospital 医院 code，null 表示全部
     * @param reason   失败原因（内部 error_class），null 表示全部
     * @param page     从 1 开始
     */
    FailuresData failures(String hospital, String reason, int page, int size);

    StorageData storage();

    /** 服务状态页：主服务进程 / 依赖健康 / 监控自身 / 主机资源（只读探测） */
    SystemData system();

    /**
     * 服务状态页吞吐趋势卡：三档历史载荷（raw/minute/hour）。live 读服务端
     * 时钟预热的现成快照（请求线程零查询）；mock 返回确定性合成序列。
     */
    ThroughputData throughput();
}
