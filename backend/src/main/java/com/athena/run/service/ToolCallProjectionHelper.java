package com.athena.run.service;

import com.athena.config.JacksonConfig;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.tool.model.ToolModels;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import com.athena.tool.service.ToolApprovalFormatter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 通用工具调用审批卡片、参数提取及白名单结果投影组件，供主/子 Run 共用。
 */
@Component
public class ToolCallProjectionHelper {

    private final ExecutionMessageMapper executionMessageMapper;
    private final McpToolMapper mcpToolMapper;
    private final ToolApprovalFormatter toolApprovalFormatter;
    private final ObjectMapper objectMapper;

    @Autowired
    public ToolCallProjectionHelper(
            ExecutionMessageMapper executionMessageMapper,
            McpToolMapper mcpToolMapper,
            ToolApprovalFormatter toolApprovalFormatter,
            ObjectMapper objectMapper) {
        this.executionMessageMapper = executionMessageMapper;
        this.mcpToolMapper = mcpToolMapper;
        this.toolApprovalFormatter =
                toolApprovalFormatter != null ? toolApprovalFormatter : new ToolApprovalFormatter();
        this.objectMapper =
                objectMapper != null ? objectMapper : JacksonConfig.sharedJsonMapper();
    }

    public McpToolEntity loadMcpToolMeta(RunToolCallEntity call) {
        if (call != null
                && "mcp".equalsIgnoreCase(call.getToolKind())
                && mcpToolMapper != null
                && call.getToolId() != null) {
            return mcpToolMapper.selectById(call.getToolId());
        }
        return null;
    }

    public ApprovalCardProjection buildToolCardProjection(
            RunToolCallEntity call, McpToolEntity mcpTool) {
        Map<String, Object> arguments = extractCallArguments(call);
        String metaDisplayName = mcpTool != null ? mcpTool.getDisplayName() : null;
        String summaryTemplate = mcpTool != null ? mcpTool.getApprovalSummaryTemplate() : null;
        Map<String, String> parameterLabels =
                mcpTool != null
                        ? ToolModels.toStringMap(mcpTool.getParameterLabelsJson())
                        : Map.of();
        return toolApprovalFormatter.formatApprovalCard(
                call.getToolId(),
                call.getToolKind(),
                call.getModelName(),
                metaDisplayName,
                summaryTemplate,
                parameterLabels,
                arguments);
    }

    public List<Map<String, Object>> projectWhitelistedResults(
            Map<String, Object> outcome, McpToolEntity mcpTool) {
        if (mcpTool == null || outcome == null) {
            return List.of();
        }
        List<FormattedToolArgument> resultItems =
                toolApprovalFormatter.projectWhitelistedResults(
                        outcome, ToolModels.toStringMap(mcpTool.getResultLabelsJson()));
        return ToolModels.toFormattedArgumentMaps(resultItems);
    }

    public Map<String, Object> extractCallArguments(RunToolCallEntity call) {
        if (call == null
                || call.getCallMessageId() == null
                || call.getToolCallId() == null
                || executionMessageMapper == null) {
            return Map.of();
        }
        ExecutionMessageEntity msg = executionMessageMapper.selectById(call.getCallMessageId());
        if (msg == null || msg.getParts() == null) {
            return Map.of();
        }
        return parseArgumentsJson(
                MessageModels.findToolCallArgumentsJson(msg.getParts(), call.getToolCallId()));
    }

    private Map<String, Object> parseArgumentsJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(json, new TypeReference<>() {});
            return parsed != null ? parsed : Map.of();
        } catch (Exception ignored) {
            return Map.of();
        }
    }
}
