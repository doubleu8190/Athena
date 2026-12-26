package com.athena.mcp.client;

import com.athena.mcp.model.McpModels.McpServerConfig;
import io.modelcontextprotocol.spec.McpClientTransport;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Map;

interface McpTransportFactory {

    boolean supports(McpServerConfig config);

    McpClientTransport create(McpServerConfig config, Map<String, String> secrets, Duration timeout);

    void digestConfig(MessageDigest digest, McpServerConfig config);
}
