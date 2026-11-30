package com.athena.security.crypto;

import com.athena.common.SecretCipherException;
import com.athena.common.SecretPurpose;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 为 MCP 凭据与 LLM API Key 等敏感配置提供通用 AES-256-GCM 秘密封装。
 *
 * <p>严格对齐 Athena_v2 infrastructure/security/secrets.py 的密文格式、12 字节随机 Nonce、
 * 128-bit GCM Tag、紧凑排序键 JSON 明文及 AAD 拼接规则，确保既有密文 100% 互通。
 */
public class SecretCipher {

    public static final int MAX_SECRET_BYTES = 16 * 1024;
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final byte[] key;
    private final int keyVersion;

    public SecretCipher(byte[] key, int keyVersion) {
        if (key == null || key.length != KEY_BYTES || keyVersion < 1) {
            throw new SecretCipherException("mcp_secret_key_invalid");
        }
        this.key = key.clone();
        this.keyVersion = keyVersion;
    }

    /**
     * 从环境变量或配置值解析 Base64 编码的 32 字节主密钥及正整数版本号。
     */
    public static SecretCipher fromEncodedKey(String encodedKey, int keyVersion) {
        if (encodedKey == null || encodedKey.isBlank()) {
            throw new SecretCipherException("mcp_secret_key_missing");
        }
        if (keyVersion < 1) {
            throw new SecretCipherException("mcp_secret_key_invalid");
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(encodedKey.trim());
            return new SecretCipher(decoded, keyVersion);
        } catch (IllegalArgumentException e) {
            throw new SecretCipherException("mcp_secret_key_invalid", e);
        }
    }

    /**
     * 从标准环境变量 ATHENA_MCP_SECRET_KEY / ATHENA_MCP_SECRET_KEY_VERSION 构建。
     */
    public static SecretCipher fromEnvironment() {
        String encodedKey = System.getenv("ATHENA_MCP_SECRET_KEY");
        String rawVersion = System.getenv("ATHENA_MCP_SECRET_KEY_VERSION");
        if (encodedKey == null || encodedKey.isEmpty()) {
            throw new SecretCipherException("mcp_secret_key_missing");
        }
        int version = 1;
        if (rawVersion != null && !rawVersion.isEmpty()) {
            try {
                version = Integer.parseInt(rawVersion.trim());
            } catch (NumberFormatException e) {
                throw new SecretCipherException("mcp_secret_key_invalid", e);
            }
        }
        return fromEncodedKey(encodedKey, version);
    }

    public int getKeyVersion() {
        return keyVersion;
    }

    /**
     * 使用随机 12 字节 Nonce 与用途绑定 AAD 加密 secrets 映射。
     */
    public SealedSecrets seal(String ownerId, SecretPurpose purpose, Map<String, String> values) {
        if (ownerId == null || purpose == null || values == null) {
            throw new SecretCipherException("mcp_secret_payload_invalid");
        }
        byte[] plaintext;
        try {
            TreeMap<String, String> sorted = new TreeMap<>();
            for (Map.Entry<String, String> entry : values.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || v == null || k.indexOf('\0') >= 0 || v.indexOf('\0') >= 0) {
                    throw new SecretCipherException("mcp_secret_payload_invalid");
                }
                sorted.put(k, v);
            }
            // Jackson 默认输出紧凑 JSON（无额外空格），配合 TreeMap 保证键有序
            plaintext = JSON_MAPPER.writeValueAsBytes(sorted);
            if (plaintext.length > MAX_SECRET_BYTES) {
                throw new SecretCipherException("mcp_secret_payload_invalid");
            }
        } catch (SecretCipherException e) {
            throw e;
        } catch (Exception e) {
            throw new SecretCipherException("mcp_secret_payload_invalid", e);
        }

        byte[] nonce = new byte[NONCE_BYTES];
        SECURE_RANDOM.nextBytes(nonce);
        byte[] aad = associatedData(ownerId, purpose);
        try {
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] ciphertext = cipher.doFinal(plaintext);
            return new SealedSecrets(ciphertext, nonce, keyVersion);
        } catch (GeneralSecurityException e) {
            throw new SecretCipherException("mcp_secret_payload_invalid", e);
        }
    }

    /**
     * 验证 keyVersion、AAD 与 GCM Tag 后解封 secrets 映射。
     */
    public Map<String, String> open(
            String ownerId,
            SecretPurpose purpose,
            byte[] ciphertext,
            byte[] nonce,
            int keyVersion) {
        if (ownerId == null
                || purpose == null
                || ciphertext == null
                || nonce == null
                || keyVersion != this.keyVersion
                || nonce.length != NONCE_BYTES) {
            throw new SecretCipherException("mcp_secret_decrypt_failed");
        }
        try {
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(associatedData(ownerId, purpose));
            byte[] plaintext = cipher.doFinal(ciphertext);
            if (plaintext.length > MAX_SECRET_BYTES) {
                throw new SecretCipherException("mcp_secret_decrypt_failed");
            }
            Map<String, String> parsed =
                    JSON_MAPPER.readValue(plaintext, new TypeReference<>() {});
            if (parsed == null) {
                throw new SecretCipherException("mcp_secret_decrypt_failed");
            }
            for (Map.Entry<String, String> entry : parsed.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    throw new SecretCipherException("mcp_secret_decrypt_failed");
                }
            }
            return Collections.unmodifiableMap(parsed);
        } catch (SecretCipherException e) {
            throw e;
        } catch (Exception e) {
            throw new SecretCipherException("mcp_secret_decrypt_failed", e);
        }
    }

    private byte[] associatedData(String ownerId, SecretPurpose purpose) {
        // 严格保持历史 AAD 格式不变，确保既有数据库密文 100% 向后兼容可解密。
        String aad = "athena:mcp-secret:" + ownerId + ":" + purpose.value() + ":" + keyVersion;
        return aad.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 仅含持久化所需的认证密文材料。
     */
    public record SealedSecrets(byte[] ciphertext, byte[] nonce, int keyVersion) {}
}
