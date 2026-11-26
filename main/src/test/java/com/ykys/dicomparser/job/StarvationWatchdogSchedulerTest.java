package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncStarvationProperties;
import com.ykys.dicomparser.domain.model.SyncEventTypes;
import com.ykys.dicomparser.port.SyncEventRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 断供看门狗（2026-09）：发现/注册双地板巡检、影子语义（发现地板不挂
 * 注册角色门禁）、单次触发-回地板复位、排空/总开关/单院异常不扩散。
 */
class StarvationWatchdogSchedulerTest {

    private SyncJobRepository jobRepository;
    private SyncEventRepository eventRepository;
    private DrainController drainController;
    private RoleOwnershipProperties roleOwnership;
    private SyncStarvationProperties properties;
    private HospitalProfileProperties profileProperties;
    private StarvationWatchdogScheduler scheduler;

    @BeforeEach
    void setUp() {
        jobRepository = Mockito.mock(SyncJobRepository.class);
        eventRepository = Mockito.mock(SyncEventRepository.class);
        drainController = Mockito.mock(DrainController.class);
        when(drainController.isDraining()).thenReturn(false);
        roleOwnership = new RoleOwnershipProperties();
        properties = new SyncStarvationProperties();
        profileProperties = new HospitalProfileProperties();
        scheduler = new StarvationWatchdogScheduler(properties, roleOwnership,
                profileProperties, jobRepository, eventRepository, drainController);
    }

    // ==================== 发现地板 ====================

    @Test
    void discoveredFloorBreachRecordsEventOnce() {
        // 断供期连续多轮：单次触发不刷屏（对齐 dispatch-stalled 哲学）
        configureXxx1(100, 0);
        when(jobRepository.countDiscoveredSince(eq("xxx1"), any(Duration.class)))
                .thenReturn(42L);

        scheduler.scheduleStarvationRound();
        scheduler.scheduleStarvationRound();
        scheduler.scheduleStarvationRound();

        verify(eventRepository, times(1)).record(null, "xxx1",
                SyncEventTypes.DISCOVERY_STARVED,
                "24h新入账=42 floor=100 window=24h hint=先查医院推送与FTP连通性");
    }

    @Test
    void discoveredFloorBreachWorksInShadowMode() {
        // 影子模式（发现开、注册角色全关）发现地板照常告警——8-10 教训的
        // 告警价值大半在影子期就该兑现；注册地板此时被跳过
        configureXxx1(100, 200);
        when(jobRepository.countDiscoveredSince(eq("xxx1"), any(Duration.class)))
                .thenReturn(0L);

        scheduler.scheduleStarvationRound();

        verify(eventRepository, times(1)).record(null, "xxx1",
                SyncEventTypes.DISCOVERY_STARVED,
                "24h新入账=0 floor=100 window=24h hint=先查医院推送与FTP连通性");
        verify(jobRepository, never()).countRegisteredSince(anyString(), any(Duration.class));
    }

    @Test
    void discoveredCountRecoveryRearmsWatchdog() {
        // 回上地板复位：同一次断供只响一次，新一轮断供再响
        configureXxx1(100, 0);
        when(jobRepository.countDiscoveredSince(eq("xxx1"), any(Duration.class)))
                .thenReturn(42L, 150L, 42L);

        scheduler.scheduleStarvationRound();
        scheduler.scheduleStarvationRound();
        scheduler.scheduleStarvationRound();

        verify(eventRepository, times(2)).record(null, "xxx1",
                SyncEventTypes.DISCOVERY_STARVED,
                "24h新入账=42 floor=100 window=24h hint=先查医院推送与FTP连通性");
    }

    @Test
    void discoveredCountAtFloorDoesNotBreach() {
        // count == floor 不算跌破
        configureXxx1(100, 0);
        when(jobRepository.countDiscoveredSince(eq("xxx1"), any(Duration.class)))
                .thenReturn(100L);

        scheduler.scheduleStarvationRound();

        verify(eventRepository, never()).record(any(), anyString(), anyString(), anyString());
    }

    // ==================== 注册地板 ====================

    @Test
    void registeredFloorBreachRecordsEventWhenRoleCovers() {
        configureXxx1(0, 300);
        enableRegistrationCoveringAll();
        when(jobRepository.countRegisteredSince(eq("xxx1"), any(Duration.class)))
                .thenReturn(5L);

        scheduler.scheduleStarvationRound();

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(eventRepository, times(1)).record(isNull(), eq("xxx1"),
                eq(SyncEventTypes.REGISTRATION_STARVED), detail.capture());
        assertTrue(detail.getValue().contains("24h注册完成=5"), detail.getValue());
        assertTrue(detail.getValue().contains("floor=300"), detail.getValue());
        assertTrue(detail.getValue().contains("存储写盘"), detail.getValue());
    }

    @Test
    void dualFloorBreachHintsAtCommonCause() {
        // 双地板同窗齐跌大概率同因（2026-09-11 灰度审查 P3）：医院停推/FTP
        // 整体死亡时 hint 指向 discovery.starved 排查方向，不再误导运维只盯
        // 本进程链路
        configureXxx1(100, 300);
        enableRegistrationCoveringAll();
        when(jobRepository.countDiscoveredSince(eq("xxx1"), any(Duration.class)))
                .thenReturn(0L);
        when(jobRepository.countRegisteredSince(eq("xxx1"), any(Duration.class)))
                .thenReturn(0L);

        scheduler.scheduleStarvationRound();

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(eventRepository, times(1)).record(isNull(), eq("xxx1"),
                eq(SyncEventTypes.REGISTRATION_STARVED), detail.capture());
        assertTrue(detail.getValue().contains("discovery.starved"), detail.getValue());
        assertTrue(detail.getValue().contains("同窗齐跌"), detail.getValue());
    }

    @Test
    void registeredFloorSkippedForHospitalNotCoveredByRole() {
        // 角色开了但不覆盖该院：该院的注册数不是本进程产出，巡检必误报
        configureXxx1(0, 300);
        enableRegistrationCoveringAll();
        roleOwnership.getRegistration().getHospitals().add("xxx2");

        scheduler.scheduleStarvationRound();

        verify(jobRepository, never()).countRegisteredSince(anyString(), any(Duration.class));
        verify(eventRepository, never()).record(any(), anyString(), anyString(), anyString());
    }

    // ==================== 门禁与异常隔离 ====================

    @Test
    void hospitalWithoutFloorsIsNotChecked() {
        // 未配置地板（等待期新院缺省形态）零行为：不查库不发事件
        scheduler.scheduleStarvationRound();

        verify(jobRepository, never()).countDiscoveredSince(anyString(), any(Duration.class));
        verify(jobRepository, never()).countRegisteredSince(anyString(), any(Duration.class));
        verify(eventRepository, never()).record(any(), anyString(), anyString(), anyString());
    }

    @Test
    void zeroFloorDisablesThatStage() {
        // 地板 0/未配 = 显式关闭该项：发现关、注册开时只查注册
        configureXxx1(0, 300);
        enableRegistrationCoveringAll();

        scheduler.scheduleStarvationRound();

        verify(jobRepository, never()).countDiscoveredSince(anyString(), any(Duration.class));
        verify(jobRepository, times(1)).countRegisteredSince(eq("xxx1"), any(Duration.class));
    }

    @Test
    void disabledSchedulerSkipsRound() {
        configureXxx1(100, 300);
        properties.setEnabled(false);

        scheduler.scheduleStarvationRound();

        verify(jobRepository, never()).countDiscoveredSince(anyString(), any(Duration.class));
        verify(eventRepository, never()).record(any(), anyString(), anyString(), anyString());
    }

    @Test
    void drainingSkipsRound() {
        configureXxx1(100, 300);
        when(drainController.isDraining()).thenReturn(true);

        scheduler.scheduleStarvationRound();

        verify(jobRepository, never()).countDiscoveredSince(anyString(), any(Duration.class));
        verify(eventRepository, never()).record(any(), anyString(), anyString(), anyString());
    }

    @Test
    void perStageQueryFailureDoesNotKillRound() {
        // 发现计数查询炸了：注册地板照常巡检（单院单段异常不扩散）
        configureXxx1(100, 300);
        enableRegistrationCoveringAll();
        when(jobRepository.countDiscoveredSince(eq("xxx1"), any(Duration.class)))
                .thenThrow(new RuntimeException("360 抖动"));
        when(jobRepository.countRegisteredSince(eq("xxx1"), any(Duration.class)))
                .thenReturn(999L);

        scheduler.scheduleStarvationRound();

        verify(jobRepository, times(1)).countRegisteredSince(eq("xxx1"), any(Duration.class));
        verify(eventRepository, never()).record(any(), anyString(), anyString(), anyString());
    }

    // ==================== 夹具 ====================

    /** xxx1 配双地板（注册角色开关由用例自行显式控制，影子语义用例需保持关） */
    private void configureXxx1(int discoveredFloor, int registeredFloor) {
        HospitalProfileProperties.Overrides overrides =
                new HospitalProfileProperties.Overrides();
        HospitalProfileProperties.Overrides.Discovery discovery =
                new HospitalProfileProperties.Overrides.Discovery();
        discovery.setFtpCode("FTP_XXX1");
        overrides.setDiscovery(discovery);
        HospitalProfileProperties.Overrides.Starvation starvation =
                new HospitalProfileProperties.Overrides.Starvation();
        starvation.setDiscoveredFloor(discoveredFloor);
        starvation.setRegisteredFloor(registeredFloor);
        overrides.setStarvation(starvation);
        Map<String, HospitalProfileProperties.Overrides> map = new LinkedHashMap<>();
        map.put("xxx1", overrides);
        profileProperties.setHospitals(map);
    }

    private void enableRegistrationCoveringAll() {
        roleOwnership.getRegistration().setEnabled(true);
    }
}
