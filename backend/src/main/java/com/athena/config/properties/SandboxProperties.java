package com.athena.config.properties;

import com.athena.common.enums.SandboxMode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

// 默认 mode=local 仅用于本地开发运行受管技能脚本；sandbox_execute 仅在 mode=remote 且配置有效隔离网关时开放
@ConfigurationProperties(prefix = "athena.sandbox")
public record SandboxProperties(
        @DefaultValue("local") SandboxMode mode,
        String endpoint,
        String authToken,
        @DefaultValue("true") boolean toolEnabled,
        @DefaultValue("true") boolean toolRequiresApproval,
        @DefaultValue("60") int timeoutSeconds,
        @DefaultValue("180") int maxTimeoutSeconds,
        @DefaultValue("31457280") long maxInputTotalBytes,
        @DefaultValue("20971520") long maxArtifactBytes,
        @DefaultValue("52428800") long maxArtifactsTotalBytes,
        @DefaultValue("10") int maxArtifacts,
        @DefaultValue("100663296") int maxResponseBytes) {

    public SandboxProperties {
        if (mode == null) {
            mode = SandboxMode.LOCAL;
        }
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "athena.sandbox.timeout-seconds 必须为正整数，当前值: " + timeoutSeconds);
        }
        if (maxTimeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "athena.sandbox.max-timeout-seconds 必须为正整数，当前值: " + maxTimeoutSeconds);
        }
    }

    public static SandboxProperties defaults() {
        return new SandboxProperties(
                SandboxMode.LOCAL,
                null,
                null,
                true,
                true,
                60,
                180,
                30L * 1024 * 1024,
                20L * 1024 * 1024,
                50L * 1024 * 1024,
                10,
                96 * 1024 * 1024);
    }
}
