package com.tudou.agent.wiki.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 文件哈希工具。
 *
 * <p>LLM Wiki 摄取需要判断 PDF 是否变化。用文件名和修改时间容易被复制、恢复、跨机器同步影响；
 * SHA-256 能稳定代表文件内容，因此用于 manifest、日志和幂等跳过判断。</p>
 */
public final class HashUtils {

    private HashUtils() {
    }

    /**
     * 计算文件 SHA-256。
     *
     * @param path 待读取文件。
     * @return 十六进制小写哈希。
     */
    public static String sha256(Path path) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream inputStream = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = inputStream.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            return toHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException ex) {
            throw new IllegalStateException("计算文件 SHA-256 失败: " + path, ex);
        }
    }

    /**
     * 将字节数组转换为十六进制字符串。
     */
    private static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            builder.append(String.format("%02x", value));
        }
        return builder.toString();
    }
}
