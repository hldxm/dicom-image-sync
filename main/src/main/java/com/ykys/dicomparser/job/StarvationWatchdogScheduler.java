package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncStarvationProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 断供看门狗调度（2026-09，13.1）：每院日吞吐地板巡检。两个地板——
 * 发现地板（24h 新入账检查目录数，sync_job.first_seen_at）跌破 = 医院
 * 停推或 FTP 整体死亡；注册地板（24h 注册完成数，registered_at）跌破
 * 而发现正常 = 我方链停摆（8-10 存储故障型：写盘全 EIO，发现层照常
 * 入账但注册趋零）。
 *
 * <p>与挂死看门狗（download.dispatch-stalled）互补：断供时在途恒零，
 * "在途&gt;0 且零返回"的挂死判据永不触发；既有告警全是"失败了才响"，
 * 断供是安静地没有失败——8-10 整链死一个月无人察觉即此盲区。判据取
 * 台账持久计数而非进程内存状态，重启不改窗口口径。
 *
 * <p>门禁语义：发现地板不挂注册角色门禁（影子模式发现开、写角色关，
 * 恰是告警价值最大的形态）；注册地板仅注册角色覆盖的院巡检（影子院
 * 注册数恒零，巡检必然误报）。地板逐院配置（starvation.*，未配置 =
 * 不巡检，等待期新院缺省形态）；单次触发不刷屏，计数回上地板即复位。
 */
@Component
public class StarvationWatchdogScheduler {

    private static final Logger log = LoggerFactory.getLogger(StarvationWatchdogScheduler.class);

    /** 滚动窗口固定 24h：地板语义即"日吞吐"，窗口可配会引入地板按什么窗口计数的歧义 */
    private static final Duration WINDOW = Duration.ofHours(24);

    private final SyncStarvationProperties properties;
    private final RoleOwnershipProperties roleOwnership;
    private final HospitalProfileProperties profileProperties;
    private final SyncJobRepository jobRepository;
    private final SyncEventRepository eventRepository;
    private final DrainController drainController;

    /** 单次触发状态（键=院码/地板项）；计数回上地板即移除复位（下次跌破可再触发） */
    private final ConcurrentMap<String, Boolean> announced = new ConcurrentHashMap<String, Boolean>();

    public StarvationWatchdogScheduler(SyncStarvationProperties properties,
                                       RoleOwnershipProperties roleOwnership,
                                       HospitalProfileProperties profileProperties,
                                       SyncJobRepository jobRepository,
                                       SyncEventRepository eventRepository,
                                       DrainController drainController) {
        this.properties = properties;
        this.roleOwnership = roleOwnership;
        this.profileProperties = profileProperties;
        this.jobRepository = jobRepository;
        this.eventRepository = eventRepository;
        this.drainController = drainController;
    }

    @Scheduled(cron = "${sync.starvation.scheduler-cron:0 13/30 * * * ?}")
    public void scheduleStarvationRound() {
        if (!properties.isEnabled()) {
            return;
        }
        if (drainController.isDraining()) {
            log.info("排空中，本轮跳过断供巡检");
            return;
        }
        try {
            dispatchRound();
        } catch (RuntimeException e) {
            log.error("断供巡检轮次异常（下轮继续）", e);
        }
    }

    private void dispatchRound() {
        for (HospitalProfile profile : profileProperties.buildProfiles().values()) {
            HospitalProfile.StarvationSettings floors = profile.getStarvation();
            if (floors == null) {
                continue; // 未配置地板 = 不巡检（等待期新院缺省形态）
            }
            boolean discoveryStarved = checkDiscoveredFloor(profile, floors);
            checkRegisteredFloor(profile, floors, discoveryStarved);
        }
    }

    /** @return 本窗发现数是否已跌破地板（供注册侧判同因；地板未配置=无法判，返回 false） */
    private boolean checkDiscoveredFloor(HospitalProfile profile,
                                         HospitalProfile.StarvationSettings floors) {
        int floor = floors.getDiscoveredFloor();
        if (floor <= 0) {
            return false;
        }
        try {
            long count = jobRepository.countDiscoveredSince(
                    profile.getHospitalCode(), WINDOW);
            evaluate(profile, "discovery", floor, count,
                    SyncEventTypes.DISCOVERY_STARVED, "24h新入账",
                    "先查医院推送与FTP连通性");
            return count < floor;
        } catch (RuntimeException e) {
            log.warn("发现地板巡检异常（继续）: {} {}", profile.getHospitalCode(), e.getMessage());
            return false;
        }
    }

    private void checkRegisteredFloor(HospitalProfile profile,
                                      HospitalProfile.StarvationSettings floors,
                                      boolean discoveryStarved) {
        int floor = floors.getRegisteredFloor();
        if (floor <= 0) {
            return;
        }
        // 仅注册角色覆盖的院巡检：影子/未开注册的院注册数恒零，巡检必然误报
        if (!roleOwnership.getRegistration().isEnabled()
                || !roleOwnership.getRegistration().coversHospital(profile.getHospitalCode())) {
            return;
        }
        try {
            long count = jobRepository.countRegisteredSince(
                    profile.getHospitalCode(), WINDOW);
            // 双地板同窗齐跌大概率同因（医院停推/FTP 整体死亡）：hint 指
            // 向 discovery.starved 的排查方向，不再误导运维只盯本进程链路
            // （2026-09-11 灰度审查 P3）
            String hint = discoveryStarved
                    ? "发现侧同窗齐跌,大概率同因:先按 discovery.starved 排查医院推送与FTP,再查本链路"
                    : "发现正常而注册趋零,先查本进程下载/注册链路与存储写盘";
            evaluate(profile, "registration", floor, count,
                    SyncEventTypes.REGISTRATION_STARVED, "24h注册完成", hint);
        } catch (RuntimeException e) {
            log.warn("注册地板巡检异常（继续）: {} {}", profile.getHospitalCode(), e.getMessage());
        }
    }

    /** 单次触发评估：跌破告警一次，回上地板复位（可再触发） */
    private void evaluate(HospitalProfile profile, String stage, int floor, long count,
                          String eventType, String label, String hint) {
        String key = profile.getHospitalCode() + "/" + stage;
        if (count >= floor) {
            if (announced.remove(key) != null) {
                log.info("吞吐回上地板复位（可再触发）: {} count={} floor={}", key, count, floor);
            }
            return;
        }
        if (announced.putIfAbsent(key, Boolean.TRUE) != null) {
            return;
        }
        String detail = label + "=" + count + " floor=" + floor + " window=24h hint=" + hint;
        eventRepository.record(null, profile.getHospitalCode(), eventType, detail);
        log.error("断供告警: {} {} ({}=/{}/地板{})",
                profile.getHospitalCode(), eventType, label, count, floor);
    }
}
