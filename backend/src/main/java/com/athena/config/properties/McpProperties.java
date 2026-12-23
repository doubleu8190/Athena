package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.mcp")
public record McpProperties(
        String secretKey,
        @DefaultValue("1") int secretKeyVersion,
        String stdioBaseEnvNames,
        @DefaultValue("30") int deadlineSeconds,
        // 仅作用于 Streamable HTTP 响应体上限；Stdio 子进程传输不适用该限制
        @DefaultValue("2097152") int maxResponseBytes,
        String tlsCaCertPath) {

    @ConstructorBinding
    public McpProperties {
    }

    public McpProperties(
            String secretKey,
            int secretKeyVersion,
            String stdioBaseEnvNames,
            int deadlineSeconds,
            int maxResponseBytes) {
        this(secretKey, secretKeyVersion, stdioBaseEnvNames, deadlineSeconds, maxResponseBytes, null);
    }

    public static McpProperties defaults() {
        return new McpProperties(null, 1, null, 30, 2 * 1024 * 1024, null);
    }
}
