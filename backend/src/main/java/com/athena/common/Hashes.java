package com.athena.common;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 通用哈希摘要工具类，统一收口 SHA-256 小写十六进制计算，避免各模块重复编写摘要样板代码。
 */
public final class Hashes {

    private static final int STREAM_BUFFER_SIZE = 128 * 1024;

    private Hashes() {
    }

    /**
     * 对字节数组计算 SHA-256 小写十六进制摘要。
     */
    public static String sha256Hex(byte[] data) {
        if (data == null) {
            throw new IllegalArgumentException("data_null");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * 对字符串按 UTF-8 编码计算 SHA-256 小写十六进制摘要。
     */
    public static String sha256Hex(String text) {
        if (text == null) {
            throw new IllegalArgumentException("text_null");
        }
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 对输入流分块读取并计算 SHA-256 小写十六进制摘要，避免大文件一次性加载进内存。
     */
    public static String sha256Hex(InputStream in) throws IOException {
        if (in == null) {
            throw new IllegalArgumentException("input_stream_null");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[STREAM_BUFFER_SIZE];
            int n;
            while ((n = in.read(buffer)) != -1) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
