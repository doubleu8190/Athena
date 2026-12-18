package com.athena.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class McpSessionPoolPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner();

    @Test
    void bindsDefaultsAndOverrides() {
        runner.withUserConfiguration(McpSessionPoolConfiguration.class)
                .run(
                        context -> {
                            McpSessionPoolProperties defaults =
                                    context.getBean(McpSessionPoolProperties.class);
                            assertTrue(defaults.enabled());
                            assertEquals(300, defaults.idleTimeoutSeconds());
                            assertEquals(1800, defaults.ttlSeconds());
                            assertEquals(64, defaults.maxSessions());
                            assertEquals(30, defaults.healthCheckIntervalSeconds());
                        });
        runner.withUserConfiguration(McpSessionPoolConfiguration.class)
                .withPropertyValues(
                        "athena.mcp.session-pool.enabled=false",
                        "athena.mcp.session-pool.idle-timeout-seconds=12",
                        "athena.mcp.session-pool.ttl-seconds=60",
                        "athena.mcp.session-pool.max-sessions=4",
                        "athena.mcp.session-pool.health-check-interval-seconds=7")
                .run(
                        context -> {
                            McpSessionPoolProperties configured =
                                    context.getBean(McpSessionPoolProperties.class);
                            assertEquals(false, configured.enabled());
                            assertEquals(12, configured.idleTimeoutSeconds());
                            assertEquals(60, configured.ttlSeconds());
                            assertEquals(4, configured.maxSessions());
                            assertEquals(7, configured.healthCheckIntervalSeconds());
                        });
    }
}
