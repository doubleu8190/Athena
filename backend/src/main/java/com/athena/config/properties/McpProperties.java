package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.mcp")
public record McpProperties(
        String secretKey,
        @DefaultValue("1") int secretKeyVersion,
        @DefaultValue("30") int deadlineSeconds,
        @DefaultValue("2097152") int maxResponseBytes,
        String tlsCaCertPath) {

    @ConstructorBinding
    public McpProperties {}

    public McpProperties(
            String secretKey, int secretKeyVersion, int deadlineSeconds, int maxResponseBytes) {
        this(secretKey, secretKeyVersion, deadlineSeconds, maxResponseBytes, null);
    }

    public static McpProperties defaults() {
        return new McpProperties(null, 1, 30, 2 * 1024 * 1024, null);
    }
}
