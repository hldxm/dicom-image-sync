package com.ykys.dicomparser.adapter.filesystem;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.ShadowArtifactManifest;
import com.ykys.dicomparser.domain.model.ShadowIntentRecord;
import com.ykys.dicomparser.port.ShadowIntentSink;
import lombok.extern.slf4j.Slf4j;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 影子意图制品文件实现（代码设计 5.7，#20 口径 2026-08-26 冻结）：
 * 只写 {@code <shadow-root>/<runId>/shadow-intent.jsonl} 与 manifest.sha256。
 * 隔离约束：shadow-root 不得与任何医院最终根互为祖先/后代（构造即校验），
 * 不得指向生产最终目录指纹（RuntimeSafetyGuard 在启动校验中复核）。
 * POSIX 权限按冻结口径尽力设置（目录 750/文件 640），不支持 POSIX 的
 * 文件系统（如 Windows NTFS）跳过并记录验证级别。脱敏在序列化处执行：
 * 敏感键（直接标识字段）一律替换为 sha256 前 16 位。
 */
@Slf4j
public class FileShadowIntentSink implements ShadowIntentSink {

    /** #20 冻结：直接标识字段 → sha256 前 16 位（差异比对两侧同源可判等值） */
    static final Set<String> SENSITIVE_KEYS = new java.util.HashSet<String>(
            java.util.Arrays.asList("patientName", "patientId", "patientBirthDate", "patientSex"));

    private static final Set<PosixFilePermission> DIR_PERMS = java.util.Collections.unmodifiableSet(
            new java.util.LinkedHashSet<java.nio.file.attribute.PosixFilePermission>(
                    java.util.Arrays.asList(PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE)));

    private static final Set<PosixFilePermission> FILE_PERMS = java.util.Collections.unmodifiableSet(
            new java.util.LinkedHashSet<java.nio.file.attribute.PosixFilePermission>(
                    java.util.Arrays.asList(PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ)));

    private final Path runDirectory;
    private final Path artifactPath;
    private final BufferedWriter writer;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private long recordCount;
    private boolean sealed;

    public FileShadowIntentSink(Path shadowRoot, String runId, List<Path> hospitalFinalRoots) {
        if (shadowRoot == null || runId == null || runId.trim().isEmpty()) {
            throw new ContractViolationException("影子制品 shadow-root/runId 缺失");
        }
        Path normalizedRoot = shadowRoot.toAbsolutePath().normalize();
        for (Path finalRoot : hospitalFinalRoots) {
            if (finalRoot == null) {
                continue;
            }
            Path normalizedFinal = finalRoot.toAbsolutePath().normalize();
            if (normalizedRoot.startsWith(normalizedFinal) || normalizedFinal.startsWith(normalizedRoot)) {
                throw new ContractViolationException("影子制品根与最终文件根重叠（#20 冻结禁止）: "
                        + normalizedRoot + " vs " + normalizedFinal);
            }
        }
        this.runDirectory = normalizedRoot.resolve(runId);
        this.artifactPath = runDirectory.resolve("shadow-intent.jsonl");
        try {
            Files.createDirectories(runDirectory);
            applyDirectoryPermissions(runDirectory);
            this.writer = Files.newBufferedWriter(artifactPath, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            applyFilePermissions(artifactPath);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("影子制品目录创建失败: " + runDirectory, e);
        }
    }

    @Override
    public synchronized void append(ShadowIntentRecord intent) {
        if (sealed) {
            throw new ContractViolationException("影子制品已封印，禁止追加: " + runDirectory);
        }
        if (intent == null) {
            throw new ContractViolationException("影子意图记录为空");
        }
        try {
            Map<String, Object> masked = maskSensitive(intent.toOrderedMap());
            writer.write(objectMapper.writeValueAsString(masked));
            writer.write('\n');
            writer.flush();
            recordCount++;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("影子意图写入失败: " + artifactPath, e);
        }
    }

    @Override
    public synchronized ShadowArtifactManifest sealAndChecksum() {
        if (sealed) {
            throw new ContractViolationException("影子制品重复封印: " + runDirectory);
        }
        try {
            writer.flush();
            writer.close();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("影子制品封印失败: " + artifactPath, e);
        }
        sealed = true;
        String sha256;
        try {
            sha256 = com.ykys.dicomparser.common.IntegrityDigest.sha256(artifactPath);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("影子制品校验和计算失败: " + artifactPath, e);
        }
        Path manifestPath = runDirectory.resolve("manifest.sha256");
        try {
            Files.write(manifestPath, (sha256 + "  shadow-intent.jsonl\n")
                    .getBytes(StandardCharsets.UTF_8));
            applyFilePermissions(manifestPath);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("manifest.sha256 写入失败: " + manifestPath, e);
        }
        return new ShadowArtifactManifest(runIdOf(runDirectory), artifactPath,
                recordCount, sha256, java.time.Instant.now());
    }

    @Override
    public synchronized void close() {
        try {
            writer.close();
        } catch (IOException e) {
            log.warn("影子制品关闭失败: {}", artifactPath);
        }
    }

    /** 敏感键脱敏（#20 冻结）：值 → sha256 前 16 位，保留可判等值性 */
    static Map<String, Object> maskSensitive(Map<String, Object> raw) {
        Map<String, Object> masked = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (entry.getValue() instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> nested = (Map<String, Object>) entry.getValue();
                masked.put(entry.getKey(), maskSensitive(new TreeMap<String, Object>(nested)));
                continue;
            }
            if (SENSITIVE_KEYS.contains(entry.getKey()) && entry.getValue() != null) {
                masked.put(entry.getKey(), hash16(String.valueOf(entry.getValue())));
            } else {
                masked.put(entry.getKey(), entry.getValue());
            }
        }
        return masked;
    }

    static String hash16(String value) {
        String full = com.ykys.dicomparser.common.IntegrityDigest.sha256(
                value.getBytes(StandardCharsets.UTF_8));
        return "sha256:" + full.substring(0, 16);
    }

    private void applyDirectoryPermissions(Path directory) {
        try {
            FileStore store = Files.getFileStore(directory);
            if (store.supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(directory, DIR_PERMS);
            } else {
                log.info("影子制品目录所在文件系统不支持 POSIX 权限，按平台默认: {}", directory);
            }
        } catch (IOException e) {
            log.warn("影子制品目录权限设置失败（不阻断）: {}", directory);
        }
    }

    private void applyFilePermissions(Path file) {
        try {
            FileStore store = Files.getFileStore(file);
            if (store.supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(file, FILE_PERMS);
            }
        } catch (IOException e) {
            log.warn("影子制品文件权限设置失败（不阻断）: {}", file);
        }
    }

    private static String runIdOf(Path directory) {
        return directory.getFileName().toString();
    }
}
