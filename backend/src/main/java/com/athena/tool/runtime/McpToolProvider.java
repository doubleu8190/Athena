package com.athena.tool.runtime;

import com.athena.access.enums.ResourceType;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.config.JacksonConfig;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.model.McpModels;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.service.McpService;
import com.athena.tool.model.ToolModels;
import com.athena.common.JsonSchemaArgumentsValidator.ValidationOutcome;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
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

    private static final int MAX_OUTPUT_SCHEMA_HINT_CHARS = 2048;
    private static final int MAX_OUTPUT_PROP_DESC_CHARS = 80;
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
            if (!options.allowsMcpServer(mcpTool.getServerId())
                    || !mcpTool.hasCompleteSummaryTemplates()) {
                continue;
            }
            Map<String, Object> rawSchema = mcpTool.getInputSchema() != null
                    ? mcpTool.getInputSchema()
                    : Map.of("type", "object", "properties", Map.of());
            Map<String, Object> schema = enforceNoAdditionalProperties(
                    identityArgumentBinder.projectSchemaForModel(rawSchema));
            String baseDescription = mcpTool.getDescription() != null ? mcpTool.getDescription() : "";
            String descriptionWithOutput = appendOutputSchemaHint(baseDescription, mcpTool.getOutputSchema());
            descriptors.add(
                    new ToolDescriptor(
                            mcpTool.getId(),
                            mcpTool.getFunctionName(),
                            new LlmToolDefinition(
                                    mcpTool.getFunctionName(),
                                    descriptionWithOutput,
                                    schema),
                            Boolean.TRUE.equals(mcpTool.getRequiresApproval()),
                            false));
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
            Set<String> subagentAllowedToolIds,
            boolean enforceRunPolicy) {
        String name = context.toolName().trim();
        McpToolEntity mcpTool = findReadableEnabledMcpToolByFunctionName(context.ownerId(), name);
        String mcpToolId = mcpTool != null ? mcpTool.getId() : null;
        String toolKind = mcpTool != null ? "mcp" : "builtin";
        boolean mcpApproval = mcpTool != null && Boolean.TRUE.equals(mcpTool.getRequiresApproval());
        if (enforceRunPolicy
                && !isSubagentRun
                && !MainAgentToolPolicy.allowsForMainAgent(
                        mcpToolId, name, mcpApproval, false)) {
            return ToolProvider.mainAgentForbidden(mcpToolId, toolKind, mcpApproval, name);
        }
        if (isSubagentRun
                && !ToolProvider.isToolAllowedForSubagent(subagentAllowedToolIds, mcpToolId, name)) {
            return ToolProvider.subagentForbidden(mcpToolId, toolKind, mcpApproval, name);
        }
        if (mcpTool == null
                || !context.options().allowsMcpServer(mcpTool.getServerId())) {
            return PreparedToolCall.failed(
                    null,
                    "builtin",
                    false,
                    ToolExecutionResult.error("tool_unavailable", "MCP 工具不可用或无权访问。"));
        }
        if (!mcpTool.hasCompleteSummaryTemplates()) {
            return PreparedToolCall.failed(
                    mcpToolId,
                    "mcp",
                    mcpApproval,
                    ToolExecutionResult.error("tool_unavailable", "MCP 工具未配置参数摘要模板或结果摘要模板，无法调用。"));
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
        ValidationOutcome validation = argumentsValidator.parseAndValidate(
                bindResult.effectiveArgumentsJson(), enforceNoAdditionalProperties(mcpSchema));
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
                (execCtx, remainingTimeout) -> executeMcpTool(mcpTool, retryable, args, execCtx));
    }

    private ToolExecutionResult executeMcpTool(
            McpToolEntity tool,
            boolean allowRetry,
            Map<String, Object> args,
            ToolExecutionContext execCtx) {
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
        String operatorId = resolveOperatorId(execCtx, args);
        return invokeMcpWithRetry(tool, config, secrets, allowRetry, args, operatorId, execCtx);
    }

    private static String resolveOperatorId(ToolExecutionContext execCtx, Map<String, Object> args) {
        if (args != null) {
            Object raw = args.get("operator_id");
            if (raw instanceof String s && !s.isBlank()) {
                return s.trim();
            }
        }
        if (execCtx != null && execCtx.ownerId() != null && !execCtx.ownerId().isBlank()) {
            return execCtx.ownerId().trim();
        }
        return null;
    }

    private ToolExecutionResult invokeMcpWithRetry(
            McpToolEntity tool,
            McpServerConfig config,
            Map<String, String> secrets,
            boolean allowRetry,
            Map<String, Object> args,
            String operatorId,
            ToolExecutionContext execCtx) {
        Duration configuredTimeout = getCallTimeout();
        var control = execCtx != null ? execCtx.control() : com.athena.common.execution.ExecutionControl.NONE;
        return retryExecutor.execute(
                allowRetry,
                true,
                "mcp_tool_transient_failed",
                "MCP 工具调用失败。",
                "mcp_call_failed",
                "MCP 工具调用失败。",
                control,
                remainingTimeout -> {
                    Duration callTimeout = resolveCallTimeout(configuredTimeout, allowRetry, remainingTimeout);
                    JsonNode resultNode = mcpTransportClient.callTool(
                            tool.getServerId(),
                            config,
                            secrets,
                            tool.getRemoteName(),
                            args,
                            callTimeout,
                            allowRetry,
                            operatorId,
                            control);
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
            String errMsg = extractReadableErrorMessage(textOutput);
            return ToolExecutionResult.error("mcp_tool_error", errMsg);
        }
        if (resultNode == null
                || !resultNode.has("structuredContent")
                || !resultNode.get("structuredContent").isObject()) {
            return ToolExecutionResult.error(
                    "mcp_tool_output_invalid", "MCP 工具返回缺少合法的 structuredContent 对象。");
        }
        Map<String, Object> structuredMap = JSON_MAPPER.convertValue(
                resultNode.get("structuredContent"),
                new TypeReference<>() {
                });
        Map<String, Object> outputSchema = tool.getOutputSchema() != null
                ? tool.getOutputSchema()
                : Map.of("type", "object");
        ValidationOutcome outputValidation = argumentsValidator.validateMapArguments(
                structuredMap, outputSchema, "$");
        if (!outputValidation.valid()) {
            return ToolExecutionResult.error(
                    "mcp_tool_output_invalid",
                    "MCP 工具返回结果不符合 output_schema：" + outputValidation.errorMessage());
        }
        Map<String, Object> outcomeData = new LinkedHashMap<>();
        outcomeData.put("status", "ok");
        outcomeData.put("text", textOutput);
        outcomeData.put("structured", structuredMap);
        outcomeData.put("formatted_results", List.of());
        outcomeData.put(
                "summary",
                textOutput.length() > 300 ? textOutput.substring(0, 300) : textOutput);
        outcomeData.put("truncated", false);
        return ToolExecutionResult.ok(textOutput, outcomeData);
    }

    static String extractReadableErrorMessage(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return "MCP 工具返回业务错误。";
        }
        String trimmed = rawText.trim();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode node = JSON_MAPPER.readTree(trimmed);
                if (node != null && node.isObject()) {
                    for (String field : List.of("message", "error", "detail")) {
                        JsonNode candidate = node.get(field);
                        if (candidate != null && candidate.isTextual() && !candidate.asText().isBlank()) {
                            return candidate.asText().trim();
                        }
                    }
                }
            } catch (Exception ignored) {
                // 非合法 JSON 时保留原始文本
            }
        }
        return trimmed;
    }

    static String appendOutputSchemaHint(String baseDescription, Map<String, Object> outputSchema) {
        String base = baseDescription != null ? baseDescription : "";
        if (outputSchema == null || outputSchema.isEmpty()) {
            return base;
        }
        String hintBody = formatOutputSchemaHintBody(outputSchema);
        if (hintBody.isEmpty()) {
            return base;
        }
        return base.isEmpty() ? hintBody : base + "\n\n" + hintBody;
    }

    private static String formatOutputSchemaHintBody(Map<String, Object> outputSchema) {
        try {
            String compactJson = JSON_MAPPER.writeValueAsString(outputSchema);
            if (compactJson.length() <= MAX_OUTPUT_SCHEMA_HINT_CHARS) {
                return "Output Schema:\n" + compactJson;
            }
        } catch (JsonProcessingException ignored) {
            // 序列化异常时降级为顶层字段摘要
        }
        return summarizeOutputSchemaProperties(outputSchema);
    }

    private static String summarizeOutputSchemaProperties(Map<String, Object> outputSchema) {
        Object rawProps = outputSchema.get("properties");
        if (!(rawProps instanceof Map<?, ?> props) || props.isEmpty()) {
            return "Output Schema: {\"type\":\"object\"}";
        }
        Set<String> requiredFields = extractRequiredFields(outputSchema.get("required"));
        StringBuilder sb = new StringBuilder("Output Schema Summary (fields):");
        for (Map.Entry<?, ?> entry : props.entrySet()) {
            String line = formatPropertySummaryLine(entry.getKey(), entry.getValue(), requiredFields);
            if (sb.length() + line.length() > MAX_OUTPUT_SCHEMA_HINT_CHARS) {
                sb.append("\n- ...");
                break;
            }
            sb.append(line);
        }
        return sb.toString();
    }

    private static Set<String> extractRequiredFields(Object rawRequired) {
        if (!(rawRequired instanceof List<?> list) || list.isEmpty()) {
            return Set.of();
        }
        Set<String> required = new HashSet<>();
        for (Object item : list) {
            if (item instanceof String name && !name.isEmpty()) {
                required.add(name);
            }
        }
        return required;
    }

    private static String formatPropertySummaryLine(
            Object rawKey, Object rawSchema, Set<String> requiredFields) {
        String key = String.valueOf(rawKey);
        String type = "any";
        String desc = "";
        if (rawSchema instanceof Map<?, ?> propMap) {
            Object rawType = propMap.get("type");
            if (rawType != null) {
                type = String.valueOf(rawType);
            }
            Object rawDesc = propMap.get("description");
            if (rawDesc instanceof String text && !text.isBlank()) {
                desc = ToolProvider.truncateHint(text, MAX_OUTPUT_PROP_DESC_CHARS);
            }
        }
        String reqTag = requiredFields.contains(key) ? ", required" : "";
        String descSuffix = desc.isEmpty() ? "" : ": " + desc;
        return "\n- " + key + " (" + type + reqTag + ")" + descSuffix;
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
        LambdaQueryWrapper<McpToolEntity> query = new LambdaQueryWrapper<McpToolEntity>()
                .in(McpToolEntity::getServerId, serverIds)
                .orderByAsc(McpToolEntity::getFunctionName);
        return mcpToolMapper.selectList(query);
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

    private static Map<String, Object> enforceNoAdditionalProperties(Map<String, Object> schema) {
        if (schema == null) {
            return Map.of("type", "object", "additionalProperties", false);
        }
        if (Boolean.FALSE.equals(schema.get("additionalProperties"))) {
            return schema;
        }
        Map<String, Object> copy = new LinkedHashMap<>(schema);
        copy.put("additionalProperties", false);
        return copy;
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
