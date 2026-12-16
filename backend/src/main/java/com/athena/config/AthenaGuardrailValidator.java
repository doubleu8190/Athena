package com.athena.config;

import com.athena.common.enums.SandboxMode;
import com.athena.config.properties.FeishuProperties;
import com.athena.config.properties.GuardrailsProperties;
import com.athena.config.properties.RedisProperties;
import com.athena.config.properties.SandboxProperties;
import jakarta.annotation.PostConstruct;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class AthenaGuardrailValidator {

    private final AthenaProperties properties;
    private final GuardrailsProperties guardrailsProperties;
    private final RedisProperties redisProperties;
    private final FeishuProperties feishuProperties;
    private final SandboxProperties sandboxProperties;
    private final Environment environment;

    public AthenaGuardrailValidator(
            AthenaProperties properties,
            GuardrailsProperties guardrailsProperties,
            RedisProperties redisProperties,
            FeishuProperties feishuProperties,
            SandboxProperties sandboxProperties,
            Environment environment) {
        this.properties = properties;
        this.guardrailsProperties = guardrailsProperties;
        this.redisProperties = redisProperties;
        this.feishuProperties = feishuProperties;
        this.sandboxProperties = sandboxProperties;
        this.environment = environment;
    }

    @PostConstruct
    public void validate() {
        if (!guardrailsProperties.enabled() || !properties.isProduction()) {
            return;
        }

        // 生产环境严禁开启本地 Mock 快捷登录
        if (properties.isAuthMockEnabled()) {
            throw new IllegalStateException("auth_mock_forbidden_in_production");
        }

        // 生产环境必须配置共享 Redis（用于认证限流、一次性 OAuth state 与 Run 流传输）
        String redisUrl = redisProperties.url();
        String springRedisUrl = environment.getProperty("spring.data.redis.url");
        if (!StringUtils.hasText(redisUrl) && !StringUtils.hasText(springRedisUrl)) {
            throw new IllegalStateException("redis_required_in_production");
        }

        if (feishuProperties.enabled()) {
            if (!StringUtils.hasText(feishuProperties.appId())
                    || !StringUtils.hasText(feishuProperties.appSecret())
                    || !StringUtils.hasText(feishuProperties.redirectUri())) {
                throw new IllegalStateException("feishu_config_incomplete_in_production");
            }
            if (!properties.isCookieSecure()) {
                throw new IllegalStateException("cookie_secure_required_in_production");
            }
        }

        // 生产环境严禁以宿主容器进程裸跑 Skill/沙盒脚本，必须启用远程隔离沙盒网关
        if (sandboxProperties.mode() != SandboxMode.REMOTE) {
            throw new IllegalStateException("sandbox_remote_required_in_production");
        }
        if (!StringUtils.hasText(sandboxProperties.endpoint())
                || !StringUtils.hasText(sandboxProperties.authToken())) {
            throw new IllegalStateException("sandbox_config_incomplete_in_production");
        }
    }
}
