package com.ykys.dicomparser.adapter.fs;

import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.config.SyncFilesystemProperties;
import com.ykys.dicomparser.domain.model.PublishedFile;
import com.ykys.dicomparser.port.AtomicNoReplacePublisher;
import com.ykys.dicomparser.port.NoReplaceCapability;
import org.springframework.stereotype.Component;

import java.nio.file.FileStore;
import java.nio.file.Path;

/**
 * 受控原生 no-replace rename 发布器（代码设计 6.7.2 可选实现）。
 *
 * 预期形态：受控本地适配器调用 Linux renameat2(RENAME_NOREPLACE)，
 * 本地库版本/摘要/架构/错误码映射与回归样本进入制品审计。
 *
 * 本类当前是能力占位：未部署经审计的原生适配器前，probe 一律返回不支持——
 * strategy=native-no-replace 且无已证明能力时按阻断处理（不得退化为普通
 * ATOMIC_MOVE 或复制）。真正实现必须由部署预检冻结后替换本占位。
 */
@Component
public class NativeRenameNoReplacePublisher implements AtomicNoReplacePublisher {

    private final SyncFilesystemProperties properties;

    public NativeRenameNoReplacePublisher(SyncFilesystemProperties properties) {
        this.properties = properties;
    }

    @Override
    public NoReplaceCapability probe(FileStore fileStore) {
        if (!properties.getNoReplace().isNativeNoReplace()) {
            return NoReplaceCapability.blocked(
                    "部署期策略未冻结为 native-no-replace（当前 " + properties.getNoReplace().getStrategy() + "）");
        }
        String report = properties.getNoReplace().getCapabilityReportSha256();
        if (report == null || report.isEmpty()) {
            return NoReplaceCapability.blocked(
                    "原生适配器能力报告 SHA-256 缺失，能力未证明（代码设计 6.7.2 / 13 章）");
        }
        return NoReplaceCapability.blocked(
                "原生 no-replace 适配器尚未部署（占位实现），能力报告 " + report);
    }

    @Override
    public PublishedFile publishCreateNew(Path readyFile, String stagedSha256, Path finalPath) {
        throw new DataConflictException(
                "原生 no-replace 适配器未部署，禁止发布（占位实现保持阻断）: " + finalPath);
    }
}
