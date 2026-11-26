package com.ykys.syncmonitor.web;

import com.ykys.syncmonitor.collect.Collector;
import com.ykys.syncmonitor.collect.model.FailuresData;
import com.ykys.syncmonitor.collect.model.HospitalDetailData;
import com.ykys.syncmonitor.collect.model.OverviewData;
import com.ykys.syncmonitor.collect.model.StorageData;
import com.ykys.syncmonitor.collect.model.SystemData;
import com.ykys.syncmonitor.collect.model.ThroughputData;
import com.ykys.syncmonitor.config.MonitorProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/** 页面数据接口（全部只读）。 */
@RestController
@RequestMapping("/api")
public class ApiController {

    private final Collector collector;
    private final MonitorProperties properties;

    public ApiController(Collector collector, MonitorProperties properties) {
        this.collector = collector;
        this.properties = properties;
    }

    @GetMapping("/meta")
    public Map<String, Object> meta() {
        Map<String, Object> meta = new LinkedHashMap<String, Object>();
        meta.put("mode", properties.getMode());
        meta.put("snapshotMinutes", properties.getSnapshotMinutes());
        meta.put("generatedAt", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
        java.util.List<Map<String, String>> hospitals = new ArrayList<Map<String, String>>();
        for (MonitorProperties.Hospital h : properties.getHospitals()) {
            Map<String, String> m = new LinkedHashMap<String, String>();
            m.put("code", h.getCode());
            m.put("name", h.getName() != null && !h.getName().isEmpty()
                    ? h.getName() : h.getCode().toUpperCase());
            hospitals.add(m);
        }
        meta.put("hospitals", hospitals);
        return meta;
    }

    @GetMapping("/overview")
    public OverviewData overview() {
        return collector.overview();
    }

    @GetMapping("/hospitals/{code}")
    public HospitalDetailData hospital(@PathVariable("code") String code) {
        return collector.hospitalDetail(code);
    }

    @GetMapping("/failures")
    public FailuresData failures(@RequestParam(value = "hospital", required = false) String hospital,
                                 @RequestParam(value = "reason", required = false) String reason,
                                 @RequestParam(value = "page", defaultValue = "1") int page,
                                 @RequestParam(value = "size", defaultValue = "20") int size) {
        return collector.failures(hospital, reason, Math.max(1, page), Math.min(100, Math.max(5, size)));
    }

    @GetMapping("/storage")
    public StorageData storage() {
        return collector.storage();
    }

    @GetMapping("/system")
    public SystemData system() {
        return collector.system();
    }

    /** 吞吐趋势三档载荷：读服务端时钟预热的现成快照（请求线程零查询零计算） */
    @GetMapping("/throughput")
    public ThroughputData throughput() {
        return collector.throughput();
    }
}
