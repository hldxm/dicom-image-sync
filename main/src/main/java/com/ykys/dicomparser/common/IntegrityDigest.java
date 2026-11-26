package com.ykys.dicomparser.common;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 统一的 SHA-256 计算：字节流式读取，任何场景不得退化为“大小相同即同内容”。
 */
public final class IntegrityDigest {

    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final int BUFFER_SIZE = 64 * 1024;

    /** 0 字节输入的 SHA-256（空文件唯一指纹，测试实算自校验）：
     *  目标等于此值=空文件，无内容可损失，发布冲突判定按路径空闲处理 */
    public static final String SHA256_OF_EMPTY =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private IntegrityDigest() {
    }

    public static String sha256(byte[] data) {
        MessageDigest digest = newDigest();
        return hex(digest.digest(data));
    }

    /** 流式计算文件 SHA-256；文件不存在抛 IOException，由调用方决定语义 */
    public static String sha256(Path file) throws IOException {
        MessageDigest digest = newDigest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        }
        return hex(digest.digest());
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 必须提供 SHA-256", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(HEX[(b >> 4) & 0xf]).append(HEX[b & 0xf]);
        }
        return sb.toString();
    }
}
