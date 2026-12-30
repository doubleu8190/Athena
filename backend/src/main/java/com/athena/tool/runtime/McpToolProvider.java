package com.athena.tool.runtime;

import com.athena.access.enums.ResourceType;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.common.JsonSchemaArgumentsValidator.ValidationOutcome;
import com.athena.common.execution.ExecutionControl;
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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
public class McpToolProvider implements ToolProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(McpToolProvider.class);

    private static final int PROVIDER_ORDER = 30;
    private static final long MIN_RETRY_CALL_TIMEOUT_MS = 100L;
    private static final int MAX_OUTCOME_SUMMARY_CHARS = 300;
    private static final int MAX_OUTPUT_SCHEMA_HINT_CHARS = 2048;
    private static final int MAX_OUTPUT_PROP_DESC_CHARS = 80;

    private static final String SOURCE_MCP = "mcp";
    private static final String SOURCE_BUILTIN = "builtin";

    private static final String ERROR_TOOL_UNAVAILABLE = "tool_unavailable";
    private static final String ERROR_ARGUMENTS_INVALID = "tool_arguments_invalid";
    private static final String ERROR_MCP_CALL_FAILED = "mcp_call_failed";
    private static final String ERROR_MCP_TRANSIENT_FAILED = "mcp_tool_transient_failed";
    private static final String ERROR_MCP_TOOL_ERROR = "mcp_tool_error";
    private static final String ERROR_MCP_OUTPUT_INVALID = "mcp_tool_output_invalid";

    private static final String DEFAULT_CALL_FAILED_MESSAGE = "MCP 工具调用失败。";
    private static final String DEFAULT_BUSINESS_ERROR_MESSAGE = "MCP 工具返回业务错误。";

    private static final String FIELD_OPERATOR_ID = "operator_id";
    private static final String FIELD_IS_ERROR = "isError";
    private static final String FIELD_STRUCTURED_CONTENT = "structuredContent";
    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_TEXT = "text";
    private static final String FIELD_ADDITIONAL_PROPERTIES = "additionalProperties";
    private static final String FIELD_PROPERTIES = "properties";
    private static final String FIELD_REQUIRED = "required";
    private static final String FIELD_TYPE = "type";
    private static final String FIELD_DESCRIPTION = "description";

    private static final List<String> ERROR_MESSAGE_FIELDS = List.of("message", "error", "detail");
    private static final Map<String, Object> EMPTY_OBJECT_SCHEMA = Map.of(FIELD_TYPE, "object");
    private static final Map<String, Object> EMPTY_INPUT_SCHEMA =
            Map.of(FIELD_TYPE, "object", FIELD_PROPERTIES, Map.of());
    private static final Map<String, Object> STRICT_EMPTY_OBJECT_SCHEMA =
            Map.of(FIELD_TYPE, "object", FIELD_ADDITIONAL_PROPERTIES, false);

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    // 复用 TypeReference 避免每次结果反序列化重复创建匿名类实例
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REFERENCE =
            new TypeReference<>() {};

    private final McpServerMapper mcpServerMapper;
    private final McpToolMapper mcpToolMapper;
    private final McpService mcpService;
    private final McpTransportClient mcpTransportClient;
    private final AccessPolicyService accessPolicyService;
    private final ToolArgumentsValidator argumentsValidator;
    private final McpIdentityArgumentBinder identityArgumentBinder;
    private final ToolRetryExecutor retryExecutor;

    public McpToolProvider(
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            McpService mcpService,
            McpTransportClient mcpTransportClient,
            AccessPolicyService accessPolicyService,
            ToolApprovalFormatter approvalFormatter, // 保留参数以兼容外部构造签名，未再持有无用字段
            ToolArgumentsValidator argumentsValidator,
            McpIdentityArgumentBinder identityArgumentBinder,
            ToolRetryExecutor retryExecutor) {
        this.mcpServerMapper = mcpServerMapper;
        this.mcpToolMapper = mcpToolMapper;
        this.mcpService = mcpService;
        this.mcpTransportClient = mcpTransportClient;
        this.accessPolicyService = accessPolicyService;
        this.argumentsValidator = argumentsValidator;
        this.identityArgumentBinder = identityArgumentBinder;
        this.retryExecutor = retryExecutor;
    }

    public Duration getCallTimeout() {
        return mcpTransportClient.getDeadline();
    }

    @Override
    public int order() {
        return PROVIDER_ORDER;
    }

    @Override
    public List<ToolDescriptor> listTools(ToolRunView run, ToolOptions options) {
        List<McpToolEntity> readableTools = listReadableEnabledMcpTools(run.ownerId());
        List<ToolDescriptor> descriptors = new ArrayList<>();
        for (McpToolEntity mcpTool : readableTools) {
            if (!isToolExposed(mcpTool, options)) {
                continue;
            }
            descriptors.add(toToolDescriptor(mcpTool));
        }
        return descriptors;
    }

    @Override
    public boolean supports(String toolName) {
        return toolName != null && toolName.trim().startsWith(McpModels.FUNCTION_NAME_PREFIX);
    }

    @Override
    public PreparedToolCall prepare(ToolRunView run, ToolExecutionContext context) {
        String functionName = context.toolName().trim();
        Optional<McpToolEntity> toolOptional =
                findReadableEnabledMcpToolByFunctionName(context.ownerId(), functionName);
        if (toolOptional.isEmpty()
                || !context.options().allowsMcpServer(toolOptional.get().getServerId())) {
            // 沿用既有来源标识，确保不可用工具的失败记录与历史行为一致
            return PreparedToolCall.failed(
                    null,
                    SOURCE_BUILTIN,
                    false,
                    ToolExecutionResult.error(ERROR_TOOL_UNAVAILABLE, "MCP 工具不可用或无权访问。"));
        }

        McpToolEntity mcpTool = toolOptional.get();
        if (!mcpTool.hasCompleteSummaryTemplates()) {
            return PreparedToolCall.failed(
                    mcpTool.getId(),
                    SOURCE_MCP,
                    requiresApproval(mcpTool),
                    ToolExecutionResult.error(
                            ERROR_TOOL_UNAVAILABLE, "MCP 工具未配置参数摘要模板或结果摘要模板，无法调用。"));
        }
        return prepareAuthorizedMcpCall(context, functionName, mcpTool);
    }

    private PreparedToolCall prepareAuthorizedMcpCall(
            ToolExecutionContext context, String functionName, McpToolEntity mcpTool) {
        String toolId = mcpTool.getId();
        boolean approvalRequired = requiresApproval(mcpTool);
        Map<String, Object> inputSchema =
                mcpTool.getInputSchema() != null ? mcpTool.getInputSchema() : EMPTY_OBJECT_SCHEMA;

        McpIdentityArgumentBinder.BindResult bindResult =
                identityArgumentBinder.bindArgumentsJson(
                        context.runId(),
                        context.ownerId(),
                        toolId,
                        inputSchema,
                        context.argumentsJson());
        if (!bindResult.ok()) {
            return PreparedToolCall.failed(
                    toolId,
                    SOURCE_MCP,
                    approvalRequired,
                    ToolExecutionResult.error(bindResult.errorCode(), bindResult.errorMessage()));
        }

        ValidationOutcome validation =
                argumentsValidator.parseAndValidate(
                        bindResult.effectiveArgumentsJson(),
                        enforceNoAdditionalProperties(inputSchema));
        if (!validation.valid()) {
            return PreparedToolCall.failed(
                    toolId,
                    SOURCE_MCP,
                    approvalRequired,
                    ToolExecutionResult.error(ERROR_ARGUMENTS_INVALID, validation.errorMessage()));
        }

        Map<String, Object> validatedArguments = validation.arguments();
        boolean retryable = retryExecutor.getRetryPolicy().isRetryableMcpTool(mcpTool);
        ToolInterceptTarget interceptTarget =
                new ToolInterceptTarget(
                        true,
                        ToolModels.normalizeSideEffectLevel(mcpTool.getSideEffectLevel()).value());

        return PreparedToolCall.ready(
                functionName,
                toolId,
                SOURCE_MCP,
                approvalRequired,
                retryable,
                interceptTarget,
                validatedArguments,
                null,
                (executionContext, remainingTimeout) ->
                        executeMcpTool(mcpTool, retryable, validatedArguments, executionContext));
    }

    private ToolExecutionResult executeMcpTool(
            McpToolEntity tool,
            boolean allowRetry,
            Map<String, Object> validatedArguments,
            ToolExecutionContext executionContext) {
        McpServerEntity server = mcpServerMapper.selectById(tool.getServerId());
        if (!isServerActive(server)) {
            return ToolExecutionResult.error(ERROR_TOOL_UNAVAILABLE, "MCP 服务已停用。");
        }

        McpServerCredentials credentials;
        try {
            credentials =
                    new McpServerCredentials(
                            server.requireConfig(), mcpService.decryptServerSecrets(server));
        } catch (DomainException exception) {
            return ToolRetryExecutor.withRetryMetadata(
                    ToolExecutionResult.error(exception.getCode(), DEFAULT_CALL_FAILED_MESSAGE),
                    1,
                    false);
        } catch (Exception exception) {
            LOGGER.warn(
                    "加载 MCP 服务配置或解密密钥失败 serverId={} tool={}",
                    tool.getServerId(),
                    tool.getFunctionName(),
                    exception);
            return ToolRetryExecutor.withRetryMetadata(
                    ToolExecutionResult.error(ERROR_MCP_CALL_FAILED, DEFAULT_CALL_FAILED_MESSAGE),
                    1,
                    false);
        }

        McpInvocation invocation =
                new McpInvocation(
                        tool,
                        credentials,
                        allowRetry,
                        validatedArguments,
                        resolveOperatorId(executionContext, validatedArguments).orElse(null),
                        executionContext);
        return invokeMcpWithRetry(invocation);
    }

    private ToolExecutionResult invokeMcpWithRetry(McpInvocation invocation) {
        Duration configuredTimeout = getCallTimeout();
        ExecutionControl control =
                invocation.executionContext() != null
                        ? invocation.executionContext().control()
                        : ExecutionControl.NONE;
        String idempotencyKey =
                invocation.executionContext() != null
                        ? invocation.executionContext().idempotencyKey()
                        : null;
        boolean readOnlyTool =
                ToolModels.SIDE_EFFECT_READ_ONLY
                        == ToolModels.normalizeSideEffectLevel(
                                invocation.tool().getSideEffectLevel());
        boolean effectiveAllowRetry =
                invocation.allowRetry()
                        && (readOnlyTool
                                || (idempotencyKey != null && !idempotencyKey.isBlank()));

        ToolRetryExecutor.RetryOptions retryOptions =
                new ToolRetryExecutor.RetryOptions(
                        effectiveAllowRetry,
                        true,
                        ERROR_MCP_TRANSIENT_FAILED,
                        DEFAULT_CALL_FAILED_MESSAGE,
                        ERROR_MCP_CALL_FAILED,
                        DEFAULT_CALL_FAILED_MESSAGE);
        return retryExecutor.execute(
                retryOptions,
                control,
                remainingTimeout -> {
                    Duration callTimeout =
                            resolveCallTimeout(
                                    configuredTimeout, effectiveAllowRetry, remainingTimeout);
                    JsonNode resultNode =
                            mcpTransportClient.callTool(
                                    invocation.tool().getServerId(),
                                    invocation.credentials().config(),
                                    invocation.credentials().secrets(),
                                    invocation.tool().getRemoteName(),
                                    invocation.arguments(),
                                    callTimeout,
                                    effectiveAllowRetry,
                                    invocation.operatorId(),
                                    idempotencyKey,
                                    control);
                    return buildMcpExecutionResult(invocation.tool(), resultNode);
                });
    }

    private ToolExecutionResult buildMcpExecutionResult(McpToolEntity tool, JsonNode resultNode) {
        String textOutput = extractMcpTextOutput(resultNode);
        if (isErrorResult(resultNode)) {
            return ToolExecutionResult.error(
                    ERROR_MCP_TOOL_ERROR, extractReadableErrorMessage(textOutput));
        }
        if (!hasStructuredContentObject(resultNode)) {
            return ToolExecutionResult.error(
                    ERROR_MCP_OUTPUT_INVALID, "MCP 工具返回缺少合法的 structuredContent 对象。");
        }

        Map<String, Object> structuredContent =
                JSON_MAPPER.convertValue(
                        resultNode.get(FIELD_STRUCTURED_CONTENT), MAP_TYPE_REFERENCE);
        Map<String, Object> outputSchema =
                tool.getOutputSchema() != null ? tool.getOutputSchema() : EMPTY_OBJECT_SCHEMA;
        ValidationOutcome outputValidation =
                argumentsValidator.validateMapArguments(structuredContent, outputSchema, "$");
        if (!outputValidation.valid()) {
            return ToolExecutionResult.error(
                    ERROR_MCP_OUTPUT_INVALID,
                    "MCP 工具返回结果不符合 output_schema：" + outputValidation.errorMessage());
        }

        return ToolExecutionResult.ok(
                textOutput, buildOutcomePayload(textOutput, structuredContent));
    }

    private ToolDescriptor toToolDescriptor(McpToolEntity mcpTool) {
        Map<String, Object> rawSchema =
                mcpTool.getInputSchema() != null ? mcpTool.getInputSchema() : EMPTY_INPUT_SCHEMA;
        Map<String, Object> projectedSchema =
                enforceNoAdditionalProperties(
                        identityArgumentBinder.projectSchemaForModel(rawSchema));
        String baseDescription = mcpTool.getDescription() != null ? mcpTool.getDescription() : "";
        String fullDescription = appendOutputSchemaHint(baseDescription, mcpTool.getOutputSchema());

        return new ToolDescriptor(
                mcpTool.getId(),
                mcpTool.getFunctionName(),
                new LlmToolDefinition(mcpTool.getFunctionName(), fullDescription, projectedSchema),
                requiresApproval(mcpTool),
                false,
                mcpTool.getServerId(),
                Set.of(),
                ToolModels.normalizeSideEffectLevel(mcpTool.getSideEffectLevel()).value(),
                projectedSchema,
                Boolean.TRUE.equals(mcpTool.getSupportsIdempotencyKey()));
    }

    private List<McpToolEntity> listReadableEnabledMcpTools(String userId) {
        List<McpServerEntity> activeServers =
                mcpServerMapper.selectList(
                        new LambdaQueryWrapper<McpServerEntity>()
                                .eq(McpServerEntity::getEnabled, true)
                                .isNull(McpServerEntity::getDeletedAt));
        if (activeServers.isEmpty()) {
            return List.of();
        }
        List<ResourceAccessTarget> candidates =
                activeServers.stream().map(McpServerEntity::toAccessTarget).toList();
        List<ResourceAccessTarget> readableTargets =
                accessPolicyService.filterReadableTargets(
                        userId, ResourceType.MCP_SERVER, candidates);
        if (readableTargets.isEmpty()) {
            return List.of();
        }
        List<String> readableServerIds =
                readableTargets.stream().map(ResourceAccessTarget::resourceId).toList();
        LambdaQueryWrapper<McpToolEntity> query =
                new LambdaQueryWrapper<McpToolEntity>()
                        .in(McpToolEntity::getServerId, readableServerIds)
                        .orderByAsc(McpToolEntity::getFunctionName);
        return mcpToolMapper.selectList(query);
    }

    private Optional<McpToolEntity> findReadableEnabledMcpToolByFunctionName(
            String userId, String functionName) {
        McpToolEntity tool = mcpToolMapper.selectByFunctionName(functionName);
        if (tool == null) {
            return Optional.empty();
        }
        McpServerEntity server = mcpServerMapper.selectById(tool.getServerId());
        if (!isServerActive(server)) {
            return Optional.empty();
        }
        return accessPolicyService.canReadTarget(userId, server.toAccessTarget())
                ? Optional.of(tool)
                : Optional.empty();
    }

    static String extractReadableErrorMessage(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return DEFAULT_BUSINESS_ERROR_MESSAGE;
        }
        String trimmed = rawText.trim();
        if (!trimmed.startsWith("{")) {
            return trimmed;
        }
        return extractErrorMessageFromJson(trimmed).orElse(trimmed);
    }

    static String appendOutputSchemaHint(String baseDescription, Map<String, Object> outputSchema) {
        String normalizedBase = baseDescription != null ? baseDescription : "";
        if (outputSchema == null || outputSchema.isEmpty()) {
            return normalizedBase;
        }
        String hintBody = formatOutputSchemaHintBody(outputSchema);
        if (hintBody.isEmpty()) {
            return normalizedBase;
        }
        return normalizedBase.isEmpty() ? hintBody : normalizedBase + "\n\n" + hintBody;
    }

    private static Optional<String> extractErrorMessageFromJson(String jsonText) {
        JsonNode rootNode;
        try {
            rootNode = JSON_MAPPER.readTree(jsonText);
        } catch (JsonProcessingException ignored) {
            // 非合法 JSON 文本时由调用方回退为原始错误文案
            return Optional.empty();
        }
        if (rootNode == null || !rootNode.isObject()) {
            return Optional.empty();
        }
        for (String field : ERROR_MESSAGE_FIELDS) {
            JsonNode candidate = rootNode.get(field);
            if (candidate != null && candidate.isTextual() && !candidate.asText().isBlank()) {
                return Optional.of(candidate.asText().trim());
            }
        }
        return Optional.empty();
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
        Object rawProperties = outputSchema.get(FIELD_PROPERTIES);
        if (!(rawProperties instanceof Map<?, ?> properties) || properties.isEmpty()) {
            return "Output Schema: {\"type\":\"object\"}";
        }
        Set<String> requiredFields = extractRequiredFields(outputSchema.get(FIELD_REQUIRED));
        StringBuilder summaryBuilder = new StringBuilder("Output Schema Summary (fields):");
        for (Map.Entry<?, ?> entry : properties.entrySet()) {
            String line =
                    formatPropertySummaryLine(entry.getKey(), entry.getValue(), requiredFields);
            if (summaryBuilder.length() + line.length() > MAX_OUTPUT_SCHEMA_HINT_CHARS) {
                summaryBuilder.append("\n- ...");
                break;
            }
            summaryBuilder.append(line);
        }
        return summaryBuilder.toString();
    }

    private static Set<String> extractRequiredFields(Object rawRequired) {
        if (!(rawRequired instanceof List<?> requiredList) || requiredList.isEmpty()) {
            return Set.of();
        }
        Set<String> requiredFields = new HashSet<>();
        for (Object item : requiredList) {
            if (item instanceof String fieldName && !fieldName.isEmpty()) {
                requiredFields.add(fieldName);
            }
        }
        return requiredFields;
    }

    private static String formatPropertySummaryLine(
            Object rawKey, Object rawSchema, Set<String> requiredFields) {
        String key = String.valueOf(rawKey);
        String fieldType = "any";
        String description = "";
        if (rawSchema instanceof Map<?, ?> propertySchema) {
            Object rawType = propertySchema.get(FIELD_TYPE);
            if (rawType != null) {
                fieldType = String.valueOf(rawType);
            }
            Object rawDescription = propertySchema.get(FIELD_DESCRIPTION);
            if (rawDescription instanceof String text && !text.isBlank()) {
                description = ToolProvider.truncateHint(text, MAX_OUTPUT_PROP_DESC_CHARS);
            }
        }
        String requiredSuffix = requiredFields.contains(key) ? ", required" : "";
        String descriptionSuffix = description.isEmpty() ? "" : ": " + description;
        return "\n- " + key + " (" + fieldType + requiredSuffix + ")" + descriptionSuffix;
    }

    private static Optional<String> resolveOperatorId(
            ToolExecutionContext executionContext, Map<String, Object> arguments) {
        if (arguments != null
                && arguments.get(FIELD_OPERATOR_ID) instanceof String operatorId
                && !operatorId.isBlank()) {
            return Optional.of(operatorId.trim());
        }
        if (executionContext != null
                && executionContext.ownerId() != null
                && !executionContext.ownerId().isBlank()) {
            return Optional.of(executionContext.ownerId().trim());
        }
        return Optional.empty();
    }

    private static Duration resolveCallTimeout(
            Duration configuredTimeout, boolean allowRetry, Duration remainingTimeout) {
        if (!allowRetry || remainingTimeout == null) {
            return configuredTimeout;
        }
        // 保留最小 100ms 预算，避免剩余重试时间过短导致直接触发瞬时超时
        long boundedMs =
                Math.min(
                        configuredTimeout.toMillis(),
                        Math.max(MIN_RETRY_CALL_TIMEOUT_MS, remainingTimeout.toMillis()));
        return Duration.ofMillis(boundedMs);
    }

    private static Map<String, Object> buildOutcomePayload(
            String textOutput, Map<String, Object> structuredContent) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "ok");
        payload.put(FIELD_TEXT, textOutput);
        payload.put("structured", structuredContent);
        payload.put("formatted_results", List.of());
        payload.put(
                "summary",
                textOutput.length() > MAX_OUTCOME_SUMMARY_CHARS
                        ? textOutput.substring(0, MAX_OUTCOME_SUMMARY_CHARS)
                        : textOutput);
        payload.put("truncated", false);
        return payload;
    }

    private static Map<String, Object> enforceNoAdditionalProperties(Map<String, Object> schema) {
        if (schema == null) {
            return STRICT_EMPTY_OBJECT_SCHEMA;
        }
        if (Boolean.FALSE.equals(schema.get(FIELD_ADDITIONAL_PROPERTIES))) {
            return schema;
        }
        Map<String, Object> strictSchema = new LinkedHashMap<>(schema);
        strictSchema.put(FIELD_ADDITIONAL_PROPERTIES, false);
        return strictSchema;
    }

    private static String extractMcpTextOutput(JsonNode resultNode) {
        if (resultNode == null) {
            return "";
        }
        JsonNode contentNode = resultNode.get(FIELD_CONTENT);
        if (contentNode == null || !contentNode.isArray()) {
            return resultNode.toString();
        }
        List<String> textSegments = new ArrayList<>();
        for (JsonNode item : contentNode) {
            JsonNode textNode = item.get(FIELD_TEXT);
            if (textNode != null && textNode.isTextual()) {
                textSegments.add(textNode.asText());
            }
        }
        return textSegments.isEmpty() ? resultNode.toString() : String.join("\n", textSegments);
    }

    private static boolean isToolExposed(McpToolEntity mcpTool, ToolOptions options) {
        return options.allowsMcpServer(mcpTool.getServerId())
                && mcpTool.hasCompleteSummaryTemplates();
    }

    private static boolean isServerActive(McpServerEntity server) {
        return server != null
                && Boolean.TRUE.equals(server.getEnabled())
                && server.getDeletedAt() == null;
    }

    private static boolean requiresApproval(McpToolEntity mcpTool) {
        return Boolean.TRUE.equals(mcpTool.getRequiresApproval());
    }

    private static boolean isErrorResult(JsonNode resultNode) {
        return resultNode != null && resultNode.path(FIELD_IS_ERROR).asBoolean(false);
    }

    private static boolean hasStructuredContentObject(JsonNode resultNode) {
        return resultNode != null
                && resultNode.has(FIELD_STRUCTURED_CONTENT)
                && resultNode.get(FIELD_STRUCTURED_CONTENT).isObject();
    }

    private record McpServerCredentials(McpServerConfig config, Map<String, String> secrets) {}

    private record McpInvocation(
            McpToolEntity tool,
            McpServerCredentials credentials,
            boolean allowRetry,
            Map<String, Object> arguments,
            String operatorId,
            ToolExecutionContext executionContext) {}
}
