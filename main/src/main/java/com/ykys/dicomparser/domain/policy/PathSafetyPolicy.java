package com.ykys.dicomparser.domain.policy;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * 路径安全策略（代码设计 4.2 / 6.4 / 16.1 PathSafetyPolicyTest）：
 * 远端相对路径先做分隔符、`.`/`..`、重复斜杠与控制字符规范化；
 * 本地路径必须位于医院允许根目录内且不经过符号链接逃逸。
 * 中文等 Unicode 文件名是合法输入，必须原样保留。
 */
@Component
public class PathSafetyPolicy {

    /**
     * 规范化远端相对路径：反斜杠统一为 '/'，折叠重复斜杠与 "." 段，去首尾斜杠。
     * 拒绝：null/空、绝对路径（前导 '/' 或 '\'、盘符）、".." 段、控制字符/NUL。
     *
     * @return 规范化后的相对路径（永不包含前后斜杠）
     * @throws IllegalArgumentException 路径非法
     */
    public String normalizeRemoteRelativePath(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("远端相对路径为空");
        }
        String candidate = raw.replace('\\', '/');
        if (candidate.charAt(0) == '/') {
            throw new IllegalArgumentException("远端相对路径不得是绝对路径: " + raw);
        }
        if (candidate.length() >= 2 && Character.isLetter(candidate.charAt(0)) && candidate.charAt(1) == ':') {
            throw new IllegalArgumentException("远端相对路径不得含盘符: " + raw);
        }
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (c == '\0' || c == '\n' || c == '\r' || c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("远端相对路径含控制字符: " + raw);
            }
        }
        StringBuilder out = new StringBuilder(candidate.length());
        for (String segment : candidate.split("/+")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("远端相对路径不得包含 ..: " + raw);
            }
            if (out.length() > 0) {
                out.append('/');
            }
            out.append(segment);
        }
        if (out.length() == 0) {
            throw new IllegalArgumentException("远端相对路径规范化后为空: " + raw);
        }
        return out.toString();
    }

    /**
     * 规范化远端目录路径：与 {@link #normalizeRemoteRelativePath} 同规则，
     * 但允许（并去除）前导斜杠，供扫描根目录使用。
     */
    public String normalizeRemoteDirectory(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("远端目录为空");
        }
        return normalizeRemoteRelativePath(raw.replaceFirst("^/+", ""));
    }

    /**
     * 本地路径必须位于 root 内（词法规范化后前缀匹配），否则拒绝。
     * 该检查是暂存/最终路径的第一道门禁；与符号链接检查配合使用。
     */
    public Path requireWithinRoot(Path root, Path candidate) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path normalized = candidate.toAbsolutePath().normalize();
        if (!normalized.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException(
                    "本地路径越出允许根目录: " + candidate + " 不在 " + root + " 内");
        }
        return normalized;
    }

    /**
     * 检查 candidate 的每个已存在路径成分都不是符号链接——含根目录内的成分：
     * 词法前缀匹配（requireWithinRoot）可被根内软链绕过，故必须全路径检查。
     * 尚不存在的成分（任务即将创建的目录/文件）跳过；candidate 自身可以不存在。
     * 调用前必须先通过 requireWithinRoot。
     */
    public void requireNoSymlinkEscape(Path root, Path candidate) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path absolute = candidate.toAbsolutePath().normalize();
        if (!absolute.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException(
                    "符号链接检查前必须先通过根目录前缀检查: " + candidate);
        }
        Path current = absolute.getRoot();
        for (Path element : absolute) {
            Path next = current.resolve(element);
            if (Files.exists(next, LinkOption.NOFOLLOW_LINKS) && isSymbolicLink(next)) {
                throw new IllegalArgumentException("路径成分含符号链接，一律拒绝: " + next
                        + "（允许根: " + normalizedRoot + "）");
            }
            current = next;
        }
    }

    private boolean isSymbolicLink(Path path) {
        try {
            return Files.isSymbolicLink(path);
        } catch (SecurityException e) {
            throw new IllegalArgumentException("无权检查路径属性: " + path, e);
        }
    }
}
