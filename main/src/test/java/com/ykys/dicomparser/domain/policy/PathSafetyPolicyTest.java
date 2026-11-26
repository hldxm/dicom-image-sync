package com.ykys.dicomparser.domain.policy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 16.1 PathSafetyPolicyTest：.. 、绝对路径、符号链接、不同分隔符、中文文件名。
 */
class PathSafetyPolicyTest {

    private final PathSafetyPolicy policy = new PathSafetyPolicy();

    // ==================== 远端相对路径规范化 ====================

    @Test
    void parentTraversalIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath("../x.dcm"));
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath("a/../../x.dcm"));
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath("a\\..\\x.dcm"));
    }

    @Test
    void absolutePathIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath("/etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath("\\\\server\\share"));
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath("C:/windows/system32"));
    }

    @Test
    void controlCharactersAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath("a\0b"));
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath("a\nb"));
        assertThrows(IllegalArgumentException.class,
                () -> policy.normalizeRemoteRelativePath("a" + (char) 0x01 + "b"));
    }

    @Test
    void separatorsAreUnifiedAndSlashesCollapsed() {
        assertEquals("study1/seriesA/1.dcm",
                policy.normalizeRemoteRelativePath("study1//seriesA\\\\1.dcm"));
        assertEquals("a/b", policy.normalizeRemoteRelativePath("a/./b/"));
        assertEquals("a/b", policy.normalizeRemoteRelativePath("a\\b"));
    }

    @Test
    void dotSegmentsAndTrailingSlashAreRemoved() {
        assertEquals("a/b", policy.normalizeRemoteRelativePath("a/./b/."));
        assertEquals("a", policy.normalizeRemoteRelativePath("a/"));
    }

    @Test
    void emptyAfterNormalizationIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath("."));
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath("//"));
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath(""));
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteRelativePath(null));
    }

    @Test
    void chineseFileNameIsPreservedVerbatim() {
        assertEquals("研究/序列/影像001.dcm", policy.normalizeRemoteRelativePath("研究\\序列\\影像001.dcm"));
    }

    @Test
    void remoteDirectoryAllowsAndStripsLeadingSlash() {
        assertEquals("/dictmp/study1", "/" + policy.normalizeRemoteDirectory("/dictmp//study1/"));
        assertThrows(IllegalArgumentException.class, () -> policy.normalizeRemoteDirectory("../up"));
    }

    // ==================== 本地路径门禁 ====================

    @Test
    void pathOutsideRootIsRejected(@TempDir Path root) throws IOException {
        Path sibling = root.resolveSibling("other");
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireWithinRoot(root, sibling.resolve("x.dcm")));
    }

    @Test
    void traversalOutsideRootIsRejected(@TempDir Path root) {
        Path escape = root.resolve("sub/../../escape.dcm");
        assertThrows(IllegalArgumentException.class, () -> policy.requireWithinRoot(root, escape));
    }

    @Test
    void pathInsideRootPasses(@TempDir Path root) throws IOException {
        Path inside = root.resolve("a/b/c.dcm");
        Path normalized = policy.requireWithinRoot(root, inside);
        assertTrue(normalized.startsWith(root.toAbsolutePath().normalize()));
    }

    @Test
    void symlinkEscapeIsRejected(@TempDir Path root) throws IOException {
        if (!supportsSymlinks()) {
            return; // 无符号链接权限的环境跳过（Windows 无开发者模式时 createSymbolicLink 拒绝）
        }
        Path outside = Files.createTempDirectory("outside");
        Files.write(outside.resolve("secret.dcm"), new byte[]{1});
        Path link = root.resolve("jump");
        Files.createSymbolicLink(link, outside);
        // 词法上在 root 内，但穿越软链后实际指向外部
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireNoSymlinkEscape(root, link.resolve("secret.dcm")));
    }

    @Test
    void symlinkInsideRootToInsideIsStillRejectedByEscapeCheck(@TempDir Path root) throws IOException {
        if (!supportsSymlinks()) {
            return;
        }
        Path realDir = Files.createDirectory(root.resolve("real"));
        Files.write(realDir.resolve("f.dcm"), new byte[]{1});
        Files.createSymbolicLink(root.resolve("alias"), realDir);
        // 防御语义：路径成分含符号链接一律拒绝，无论指向内外
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireNoSymlinkEscape(root, root.resolve("alias").resolve("f.dcm")));
        // 直接真实路径不受影响
        policy.requireNoSymlinkEscape(root, realDir.resolve("f.dcm"));
    }

    private boolean supportsSymlinks() {
        try {
            Path probe = Files.createTempDirectory("symlink-probe");
            Files.createSymbolicLink(probe.resolve("l"), probe);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return false;
        }
    }
}
