package com.athena.tool.runtime;

import com.athena.access.enums.ResourceType;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.config.JacksonConfig;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.model.McpModels;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.service.McpService;
import com.athena.tool.model.ToolModels;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import com.athena.tool.runtime.ToolArgumentsValidator.ValidationResult;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 外部 MCP 工具提供者。
 */
@Component
public class McpToolProvider implements ToolProvider {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private final McpServerMapper mcpServerMapper;
    private final McpToolMapper mcpToolMapper;
    private final McpService mcpService;
    private final McpTransportClient mcpTransportClient;
    private final AccessPolicyService accessPolicyService;
    private final ToolApprovalFormatter approvalFormatter;
    private final ToolArgumentsValidator argumentsValidator;
    private final McpIdentityArgumentBinder identityArgumentBinder;
    private final ToolRetryExecutor retryExecutor;

    public McpToolProvider(
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            McpService mcpService,
            McpTransportClient mcpTransportClient,
            AccessPolicyService accessPolicyService,
            ToolApprovalFormatter approvalFormatter,
            ToolArgumentsValidator argumentsValidator,
            McpIdentityArgumentBinder identityArgumentBinder,
            ToolRetryExecutor retryExecutor) {
        this.mcpServerMapper = mcpServerMapper;
        this.mcpToolMapper = mcpToolMapper;
        this.mcpService = mcpService;
        this.mcpTransportClient = mcpTransportClient;
        this.accessPolicyService = accessPolicyService;
        this.approvalFormatter = approvalFormatter;
        this.argumentsValidator = argumentsValidator;
        this.identityArgumentBinder = identityArgumentBinder;
        this.retryExecutor = retryExecutor;
    }

    public Duration getCallTimeout() {
        return mcpTransportClient.getDeadline();
    }

    @Override
    public int order() {
        return 30;
    }

    @Override
    public List<ToolDescriptor> listTools(ToolRunView run, ToolOptions options) {
        List<McpToolEntity> mcpTools = listReadableEnabledMcpTools(run.ownerId());
        List<ToolDescriptor> descriptors = new ArrayList<>();
        for (McpToolEntity mcpTool : mcpTools) {
            if (!options.allowsMcpServer(mcpTool.getServerId())) {
                continue;
            }
            Map<String, Object> rawSchema = mcpTool.getInputSchema() != null
                    ? mcpTool.getInputSchema()
                    : Map.of("type", "object", "properties", Map.of());
            Map<String, Object> schema = identityArgumentBinder.projectSchemaForModel(rawSchema);
            descriptors.add(
                    new ToolDescriptor(
                            mcpTool.getId(),
                            mcpTool.getFunctionName(),
                            ToolProvider.buildFunctionTool(
                                    mcpTool.getFunctionName(),
                                    mcpTool.getDescription() != null ? mcpTool.getDescription() : "",
                                    schema)));
        }
        return descriptors;
    }

    @Override
    public boolean supports(String toolName) {
        return toolName != null && toolName.trim().startsWith(McpModels.FUNCTION_NAME_PREFIX);
    }

    @Override
    public PreparedToolCall prepare(
            ToolRunView run,
            ToolExecutionContext context,
            boolean isSubagentRun,
            Set<String> subagentAllowedToolIds) {
        String name = context.toolName().trim();
        McpToolEntity mcpTool = findReadableEnabledMcpToolByFunctionName(context.ownerId(), name);
        String mcpToolId = mcpTool != null ? mcpTool.getId() : null;
        String toolKind = mcpTool != null ? "mcp" : "builtin";
        boolean mcpApproval = mcpTool != null && Boolean.TRUE.equals(mcpTool.getRequiresApproval());
        if (isSubagentRun
                && !ToolProvider.isToolAllowedForSubagent(subagentAllowedToolIds, mcpToolId, name)) {
            return PreparedToolCall.failed(
                    mcpToolId,
                    toolKind,
                    mcpApproval,
                    ToolExecutionResult.error("subagent_tool_forbidden", "子智能体无权调用未授权工具: " + name));
        }
        if (mcpTool == null || !context.options().allowsMcpServer(mcpTool.getServerId())) {
            return PreparedToolCall.failed(
                    null,
                    "builtin",
                    false,
                    ToolExecutionResult.error("tool_unavailable", "MCP 工具不可用或无权访问。"));
        }
        return prepareAuthorizedMcpCall(context, name, mcpTool, mcpToolId, mcpApproval);
    }

    private PreparedToolCall prepareAuthorizedMcpCall(
            ToolExecutionContext context,
            String name,
            McpToolEntity mcpTool,
            String mcpToolId,
            boolean mcpApproval) {
        Map<String, Object> mcpSchema = mcpTool.getInputSchema() != null
                ? mcpTool.getInputSchema()
                : Map.of("type", "object");
        McpIdentityArgumentBinder.BindResult bindResult = identityArgumentBinder.bindArgumentsJson(
                context.runId(),
                context.ownerId(),
                mcpToolId,
                mcpSchema,
                context.argumentsJson());
        if (!bindResult.ok()) {
            return PreparedToolCall.failed(
                    mcpToolId,
                    "mcp",
                    mcpApproval,
                    ToolExecutionResult.error(bindResult.errorCode(), bindResult.errorMessage()));
        }
        ValidationResult validation = argumentsValidator.parseAndValidate(
                bindResult.effectiveArgumentsJson(), mcpSchema);
        if (!validation.valid()) {
            return PreparedToolCall.failed(
                    mcpToolId,
                    "mcp",
                    mcpApproval,
                    ToolExecutionResult.error("tool_arguments_invalid", validation.errorMessage()));
        }
        Map<String, Object> args = validation.arguments();
        boolean retryable = retryExecutor.getRetryPolicy().isRetryableMcpTool(mcpTool);
        ToolInterceptTarget interceptTarget = new ToolInterceptTarget(
                true, ToolModels.normalizeSideEffectLevel(mcpTool.getSideEffectLevel()).value());
        return PreparedToolCall.ready(
                name,
                mcpToolId,
                "mcp",
                mcpApproval,
                retryable,
                interceptTarget,
                args,
                null,
                (execCtx, remainingTimeout) -> executeMcpTool(mcpTool, retryable, args));
    }

    private ToolExecutionResult executeMcpTool(
            McpToolEntity tool, boolean allowRetry, Map<String, Object> args) {
        McpServerEntity server = mcpServerMapper.selectById(tool.getServerId());
        if (server == null
                || !Boolean.TRUE.equals(server.getEnabled())
                || server.getDeletedAt() != null) {
            return ToolExecutionResult.error("tool_unavailable", "MCP 服务已停用。");
        }
        McpServerConfig config;
        Map<String, String> secrets;
        try {
            config = server.requireConfig();
            secrets = mcpService.decryptServerSecrets(server);
        } catch (DomainException e) {
            return ToolRetryExecutor.withRetryMetadata(
                    ToolExecutionResult.error(e.getCode(), "MCP 工具调用失败。"), 1, false);
        } catch (Exception e) {
            return ToolRetryExecutor.withRetryMetadata(
                    ToolExecutionResult.error("mcp_call_failed", "MCP 工具调用失败。"), 1, false);
        }
        return invokeMcpWithRetry(tool, config, secrets, allowRetry, args);
    }

    private ToolExecutionResult invokeMcpWithRetry(
            McpToolEntity tool,
            McpServerConfig config,
            Map<String, String> secrets,
            boolean allowRetry,
            Map<String, Object> args) {
        Duration configuredTimeout = getCallTimeout();
        return retryExecutor.execute(
                allowRetry,
                true,
                "mcp_tool_transient_failed",
                "MCP 工具调用失败。",
                "mcp_call_failed",
                "MCP 工具调用失败。",
                remainingTimeout -> {
                    Duration callTimeout = resolveCallTimeout(configuredTimeout, allowRetry, remainingTimeout);
                    JsonNode resultNode = mcpTransportClient.callTool(
                            config, secrets, tool.getRemoteName(), args, callTimeout);
                    return buildMcpExecutionResult(tool, resultNode);
                });
    }

    private static Duration resolveCallTimeout(
            Duration configuredTimeout, boolean allowRetry, Duration remainingTimeout) {
        if (!allowRetry || remainingTimeout == null) {
            return configuredTimeout;
        }
        long boundedMs = Math.min(
                configuredTimeout.toMillis(),
                Math.max(100L, remainingTimeout.toMillis()));
        return Duration.ofMillis(boundedMs);
    }

    private ToolExecutionResult buildMcpExecutionResult(McpToolEntity tool, JsonNode resultNode) {
        String textOutput = extractMcpTextOutput(resultNode);
        if (resultNode != null && resultNode.path("isError").asBoolean(false)) {
            String errMsg = textOutput.isBlank() ? "MCP 工具返回业务错误。" : textOutput;
            return ToolExecutionResult.error("mcp_tool_error", errMsg);
        }
        Map<String, Object> outcomeData = new LinkedHashMap<>();
        outcomeData.put("status", "ok");
        outcomeData.put("text", textOutput);
        if (resultNode != null
                && resultNode.has("structuredContent")
                && resultNode.get("structuredContent").isObject()) {
            outcomeData.put(
                    "structured",
                    JSON_MAPPER.convertValue(
                            resultNode.get("structuredContent"),
                            new TypeReference<>() {
                            }));
        }
        Map<String, String> resultLabels = tool.getResultLabels() != null
                ? tool.getResultLabels()
                : Map.of();
        List<FormattedToolArgument> formattedResults = approvalFormatter
                .projectWhitelistedResults(outcomeData, resultLabels);
        outcomeData.put("formatted_results", formattedResults);
        outcomeData.put(
                "summary",
                textOutput.length() > 300 ? textOutput.substring(0, 300) : textOutput);
        outcomeData.put("truncated", false);
        return ToolExecutionResult.ok(textOutput, outcomeData);
    }

    @SuppressWarnings("null")
    private List<McpToolEntity> listReadableEnabledMcpTools(String userId) {
        List<McpServerEntity> servers = mcpServerMapper.selectList(
                new LambdaQueryWrapper<McpServerEntity>()
                        .eq(McpServerEntity::getEnabled, true)
                        .isNull(McpServerEntity::getDeletedAt));
        if (servers.isEmpty()) {
            return List.of();
        }
        List<ResourceAccessTarget> candidates = servers.stream().map(McpServerEntity::toAccessTarget).toList();
        List<ResourceAccessTarget> readable = accessPolicyService.filterReadableTargets(
                userId, ResourceType.MCP_SERVER, candidates);
        if (readable.isEmpty()) {
            return List.of();
        }
        List<String> serverIds = readable.stream().map(ResourceAccessTarget::resourceId).toList();
        return mcpToolMapper.selectList(
                new LambdaQueryWrapper<McpToolEntity>()
                        .in(McpToolEntity::getServerId, serverIds)
                        .orderByAsc(McpToolEntity::getFunctionName));
    }

    private McpToolEntity findReadableEnabledMcpToolByFunctionName(
            String userId, String functionName) {
        McpToolEntity tool = mcpToolMapper.selectByFunctionName(functionName);
        if (tool == null) {
            return null;
        }
        McpServerEntity server = mcpServerMapper.selectById(tool.getServerId());
        if (server == null
                || server.getDeletedAt() != null
                || !Boolean.TRUE.equals(server.getEnabled())) {
            return null;
        }
        return accessPolicyService.canReadTarget(userId, server.toAccessTarget()) ? tool : null;
    }

    private static String extractMcpTextOutput(JsonNode resultNode) {
        if (resultNode == null) {
            return "";
        }
        JsonNode contentNode = resultNode.get("content");
        if (contentNode != null && contentNode.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : contentNode) {
                if (item.has("text") && item.get("text").isTextual()) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(item.get("text").asText());
                }
            }
            if (!sb.isEmpty()) {
                return sb.toString();
            }
        }
        return resultNode.toString();
    }
}
