package com.ykys.dicomparser.adapter.fs;

import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.domain.model.FinalFileDecision;
import com.ykys.dicomparser.domain.policy.FinalFileConflictPolicy;
import com.ykys.dicomparser.port.FinalFileRepository;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;

/**
 * 最终文件检查实现：目标存在时重新计算实际 SHA-256 再判定，
 * 不能仅凭文件大小得出 REUSE_IDENTICAL（代码设计 5.3 / 4.3）。
 */
@Component
public class FinalFileRepositoryImpl implements FinalFileRepository {

    private final FinalFileConflictPolicy conflictPolicy;

    public FinalFileRepositoryImpl(FinalFileConflictPolicy conflictPolicy) {
        this.conflictPolicy = conflictPolicy;
    }

    @Override
    public FinalFileDecision inspect(Path readyFile, String stagedSha256, Path finalPath) {
        boolean targetExists = Files.exists(finalPath, LinkOption.NOFOLLOW_LINKS);
        String targetSha256 = null;
        if (targetExists) {
            if (!isReadableRegularFile(finalPath)) {
                // 目标存在但不是可读普通文件（目录/软链/权限）：无法证明相同，按冲突阻断
                targetSha256 = null;
            } else {
                try {
                    targetSha256 = IntegrityDigest.sha256(finalPath);
                } catch (IOException e) {
                    throw new UncheckedIOException("目标最终文件读取失败: " + finalPath, e);
                }
            }
        }
        return conflictPolicy.decide(finalPath, stagedSha256, targetExists, targetSha256);
    }

    @Override
    public boolean isReadableRegularFile(Path finalPath) {
        return Files.isRegularFile(finalPath, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(finalPath);
    }
}
