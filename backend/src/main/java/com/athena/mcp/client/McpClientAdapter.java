package com.athena.mcp.client;

import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;

interface McpClientAdapter {

    List<DiscoveredMcpTool> listTools(long deadlineNanos);

    JsonNode callTool(String remoteName, Map<String, Object> arguments, long deadlineNanos);

    Mono<Void> ping(long healthDeadlineNanos);

    void close(boolean graceful);
}
