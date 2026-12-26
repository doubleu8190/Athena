package com.athena.mcp.client;

import com.athena.mcp.model.McpModels.McpServerConfig;
import java.time.Duration;
import java.util.Map;

interface McpClientConnector {

    McpClientAdapter openClientWithProbe(
            McpServerConfig config,
            Map<String, String> secrets,
            Duration timeout,
            long deadlineNanos,
            boolean discovery);

    String configFingerprint(McpServerConfig config, Map<String, String> secrets);
}
