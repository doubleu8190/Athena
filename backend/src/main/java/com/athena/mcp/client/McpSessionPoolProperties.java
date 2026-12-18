package com.athena.mcp.client;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.mcp.session-pool")
public record McpSessionPoolProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("300") int idleTimeoutSeconds,
        @DefaultValue("1800") int ttlSeconds,
        @DefaultValue("64") int maxSessions,
        @DefaultValue("30") int healthCheckIntervalSeconds) {

    public McpSessionPoolProperties {
        if (idleTimeoutSeconds < 0) {
            throw new IllegalArgumentException(
                    "athena.mcp.session-pool.idle-timeout-seconds must not be negative");
        }
        if (ttlSeconds < 0) {
            throw new IllegalArgumentException(
                    "athena.mcp.session-pool.ttl-seconds must not be negative");
        }
        if (maxSessions <= 0) {
            throw new IllegalArgumentException(
                    "athena.mcp.session-pool.max-sessions must be positive");
        }
        if (healthCheckIntervalSeconds < 0) {
            throw new IllegalArgumentException(
                    "athena.mcp.session-pool.health-check-interval-seconds must not be negative");
        }
    }

    public static McpSessionPoolProperties defaults() {
        return new McpSessionPoolProperties(true, 300, 1800, 64, 30);
    }
}
