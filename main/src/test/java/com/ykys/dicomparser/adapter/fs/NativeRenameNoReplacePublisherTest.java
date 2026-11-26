package com.ykys.dicomparser.adapter.fs;

import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.config.SyncFilesystemProperties;
import com.ykys.dicomparser.port.NoReplaceCapability;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 原生 no-replace 占位实现（代码设计 6.7.2）：
 * 能力未经部署预检证明前一律阻断——不得退化为普通 ATOMIC_MOVE 或复制。
 */
class NativeRenameNoReplacePublisherTest {

    @TempDir
    Path dir;

    @Test
    void strategyNotNativeBlocks() throws IOException {
        SyncFilesystemProperties properties = new SyncFilesystemProperties();
        properties.getNoReplace().setStrategy("hard-link");
        NoReplaceCapability capability = new NativeRenameNoReplacePublisher(properties)
                .probe(Files.getFileStore(dir));
        assertFalse(capability.isSupported());
    }

    @Test
    void nativeStrategyWithoutCapabilityReportBlocks() throws IOException {
        SyncFilesystemProperties properties = new SyncFilesystemProperties();
        properties.getNoReplace().setStrategy("native-no-replace");
        NoReplaceCapability capability = new NativeRenameNoReplacePublisher(properties)
                .probe(Files.getFileStore(dir));
        assertFalse(capability.isSupported(), "能力报告缺失即阻断");
    }

    @Test
    void publishAlwaysThrowsWhilePlaceholder() throws IOException {
        SyncFilesystemProperties properties = new SyncFilesystemProperties();
        properties.getNoReplace().setStrategy("native-no-replace");
        properties.getNoReplace().setCapabilityReportSha256("deadbeef");
        Path ready = Files.write(dir.resolve("a.ready"), new byte[]{1});
        assertThrows(DataConflictException.class,
                () -> new NativeRenameNoReplacePublisher(properties)
                        .publishCreateNew(ready, "x", dir.resolve("a.dcm")));
    }
}
