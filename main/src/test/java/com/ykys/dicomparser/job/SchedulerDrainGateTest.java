package com.ykys.dicomparser.job;

import com.ykys.dicomparser.application.support.DrainController;
import com.ykys.dicomparser.config.RoleOwnershipProperties;
import com.ykys.dicomparser.config.SyncDrainProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 调度器排空拦截（代码设计 13.3 / 18.8）：标记文件存在时三个调度入口
 * 全部停止领取（下载/注册/验证复核），在途任务自然收尾。
 */
class SchedulerDrainGateTest {

    @TempDir
    Path tempDir;

    private RoleOwnershipProperties roleOwnership;
    private DownloadDispatcher downloadDispatcher;
    private RegistrationDispatcher registrationDispatcher;

    @BeforeEach
    void setUp() {
        roleOwnership = new RoleOwnershipProperties();
        roleOwnership.getDownload().setEnabled(true);
        roleOwnership.getRegistration().setEnabled(true);
        downloadDispatcher = Mockito.mock(DownloadDispatcher.class);
        registrationDispatcher = Mockito.mock(RegistrationDispatcher.class);
    }

    @Test
    void downloadRoundSkippedWhileDraining() throws Exception {
        DownloadScheduler scheduler = new DownloadScheduler(roleOwnership,
                downloadDispatcher, draining());

        scheduler.scheduleDownloadRound();

        verifyNoInteractions(downloadDispatcher);
    }

    @Test
    void registrationRoundSkippedWhileDraining() throws Exception {
        RegistrationScheduler scheduler = new RegistrationScheduler(roleOwnership,
                registrationDispatcher, draining());

        scheduler.scheduleRegistrationRound();

        verifyNoInteractions(registrationDispatcher);
    }

    @Test
    void roundsDispatchWhenNoMarker() {
        DownloadScheduler scheduler = new DownloadScheduler(roleOwnership,
                downloadDispatcher, new DrainController(new SyncDrainProperties()));

        scheduler.scheduleDownloadRound();

        Mockito.verify(downloadDispatcher).dispatchRound();
    }

    @Test
    void roleDisabledSkipsEvenWithoutMarker() {
        roleOwnership.getDownload().setEnabled(false);
        DownloadScheduler scheduler = new DownloadScheduler(roleOwnership,
                downloadDispatcher, new DrainController(new SyncDrainProperties()));

        scheduler.scheduleDownloadRound();

        verifyNoInteractions(downloadDispatcher);
    }

    private DrainController draining() throws Exception {
        Path marker = Files.createFile(tempDir.resolve("drain.marker"));
        SyncDrainProperties properties = new SyncDrainProperties();
        properties.setMarkerFile(marker.toString());
        return new DrainController(properties);
    }
}
