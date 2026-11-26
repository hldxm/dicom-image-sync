package com.ykys.dicomparser.adapter.fs;

import com.ykys.dicomparser.config.SyncFilesystemProperties;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.PublishedFile;
import com.ykys.dicomparser.port.AtomicNoReplacePublisher;
import com.ykys.dicomparser.port.NoReplaceCapability;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.nio.file.FileStore;
import java.nio.file.Path;

/**
 * 策略选择发布器（代码设计 6.7.2 / 10.4）：两个实现 bean 均注册，
 * 由部署期冻结的 sync.filesystem.no-replace.strategy 在运行时选定。
 * 两个候选实现按各自策略保持可用（能力探测审计可分别调用），
 * 本类作为唯一 @Primary 注入点——未冻结策略即拒绝发布（启动契约另行拦截）。
 */
@Component
@Primary
public class StrategyNoReplacePublisher implements AtomicNoReplacePublisher {

    private final HardLinkNoReplacePublisher hardLink;
    private final NativeRenameNoReplacePublisher nativeRename;
    private final SyncFilesystemProperties properties;

    public StrategyNoReplacePublisher(HardLinkNoReplacePublisher hardLink,
                                      NativeRenameNoReplacePublisher nativeRename,
                                      SyncFilesystemProperties properties) {
        this.hardLink = hardLink;
        this.nativeRename = nativeRename;
        this.properties = properties;
    }

    @Override
    public NoReplaceCapability probe(FileStore fileStore) {
        return delegate().probe(fileStore);
    }

    @Override
    public PublishedFile publishCreateNew(Path readyFile, String stagedSha256, Path finalPath) {
        return delegate().publishCreateNew(readyFile, stagedSha256, finalPath);
    }

    private AtomicNoReplacePublisher delegate() {
        if (properties.getNoReplace().isHardLink()) {
            return hardLink;
        }
        if (properties.getNoReplace().isNativeNoReplace()) {
            return nativeRename;
        }
        throw new ContractViolationException("no-replace 策略未部署期冻结（允许 hard-link | native-no-replace），当前="
                + properties.getNoReplace().getStrategy());
    }
}
