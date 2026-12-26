package com.athena.mcp.client;

import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.web.DomainException;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;

final class McpToolConverter {

    private McpToolConverter() {
    }

    static List<DiscoveredMcpTool> collectClassicDiscoveredTools(
            McpAsyncClient client, long deadlineNanos) {
        List<DiscoveredMcpTool> collector = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < McpTransportClient.MAX_DISCOVERY_PAGES; page++) {
            Mono<McpSchema.ListToolsResult> pageCall = cursor == null
                    ? client.listTools()
                    : client.listTools(cursor);
            McpSchema.ListToolsResult pageResult =
                    DefaultMcpClientConnector.awaitWithinDeadline(pageCall, deadlineNanos, true);
            if (pageResult == null || pageResult.tools() == null) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
            }
            if (collector.size() + pageResult.tools().size() > McpTransportClient.MAX_DISCOVERED_TOOLS) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_limit");
            }
            for (McpSchema.Tool tool : pageResult.tools()) {
                collector.add(convertTool(tool));
            }
            cursor = pageResult.nextCursor();
            if (cursor == null || cursor.isEmpty()) {
                return List.copyOf(collector);
            }
        }
        throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_page_limit");
    }

    static DiscoveredMcpTool convertTool(McpSchema.Tool tool) {
        if (tool == null || tool.name() == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        return McpModernProtocolSupport.convertValidatedTool(
                tool.name(),
                tool.description(),
                tool.inputSchema(),
                tool.outputSchema(),
                tool.annotations() != null ? tool.annotations().destructiveHint() : null,
                tool.annotations() != null ? tool.annotations().readOnlyHint() : null);
    }

    static ToolSideEffectLevel resolveSideEffectLevel(McpSchema.ToolAnnotations annotations) {
        if (annotations == null) {
            return ToolSideEffectLevel.UNKNOWN;
        }
        return McpModernProtocolSupport.resolveSideEffectHints(
                annotations.destructiveHint(), annotations.readOnlyHint());
    }
}
