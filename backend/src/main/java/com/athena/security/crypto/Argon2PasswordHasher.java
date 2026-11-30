package com.athena.security.crypto;

import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 基于 Argon2id 的密码哈希实现（使用 Spring Security 5.8 推荐参数，依赖 BouncyCastle）。
 */
@Component
public class Argon2PasswordHasher {

    private final Argon2PasswordEncoder encoder = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();

    // 未知账号校验使用的固定 Argon2id 哈希，防止通过响应耗时差异枚举注册邮箱。
    private final String dummyHash =
            encoder.encode("athena-login-timing-equalizer-not-a-real-password");

    public String getDummyHash() {
        return dummyHash;
    }

    public String hashPassword(String password) {
        if (password == null) {
            throw new IllegalArgumentException("password_null");
        }
        return encoder.encode(password);
    }

    public boolean verifyPassword(String password, String passwordHash) {
        if (password == null || passwordHash == null || passwordHash.isEmpty()) {
            return false;
        }
        try {
            return encoder.matches(password, passwordHash);
        } catch (Exception ignored) {
            // 损坏或格式异常的哈希绝不能被当作匹配
            return false;
        }
    }
}
