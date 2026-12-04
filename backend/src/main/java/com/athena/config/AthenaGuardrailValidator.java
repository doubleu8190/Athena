package com.athena.config;

import jakarta.annotation.PostConstruct;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 启动期生产安全护栏校验器（Fail-Fast 校验关键密钥、存储及环境开关）。
 */
@Component
public class AthenaGuardrailValidator {

    private final AthenaProperties properties;
    private final Environment environment;

    public AthenaGuardrailValidator(AthenaProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    @PostConstruct
    public void validate() {
        if (!properties.getGuardrails().isEnabled() || !properties.isProduction()) {
            return;
        }

        // 生产环境严禁开启本地 Mock 快捷登录
        if (properties.isAuthMockEnabled()) {
            throw new IllegalStateException("auth_mock_forbidden_in_production");
        }

        // 生产环境必须配置共享 Redis（用于认证限流、一次性 OAuth state 与 Run 流传输）
        String redisUrl = properties.getRedis().getUrl();
        String springRedisUrl = environment.getProperty("spring.data.redis.url");
        if (!StringUtils.hasText(redisUrl) && !StringUtils.hasText(springRedisUrl)) {
            throw new IllegalStateException("redis_required_in_production");
        }

        // 生产环境开启飞书 SSO 必须提供凭据、回调地址且 Cookie 为 Secure
        if (properties.getFeishu().isEnabled()) {
            if (!StringUtils.hasText(properties.getFeishu().getAppId())
                    || !StringUtils.hasText(properties.getFeishu().getAppSecret())
                    || !StringUtils.hasText(properties.getFeishu().getRedirectUri())) {
                throw new IllegalStateException("feishu_config_incomplete_in_production");
            }
            if (!properties.isCookieSecure()) {
                throw new IllegalStateException("cookie_secure_required_in_production");
            }
        }

        // 生产环境严禁以宿主容器进程裸跑 Skill/沙盒脚本，必须启用远程隔离沙盒网关
        String sandboxMode =
                properties.getSandbox().getMode() != null
                        ? properties.getSandbox().getMode().trim()
                        : "";
        if (!"remote".equalsIgnoreCase(sandboxMode)) {
            throw new IllegalStateException("sandbox_remote_required_in_production");
        }
        if (!StringUtils.hasText(properties.getSandbox().getEndpoint())
                || !StringUtils.hasText(properties.getSandbox().getAuthToken())) {
            throw new IllegalStateException("sandbox_config_incomplete_in_production");
        }
    }
}
