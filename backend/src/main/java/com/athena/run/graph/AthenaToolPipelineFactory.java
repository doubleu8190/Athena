package com.athena.run.graph;

import com.athena.common.Hashes;
import com.athena.common.execution.ExecutionControl;
import com.athena.common.policy.ApprovalConditionEvaluator;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.config.JacksonConfig;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.NodeContext;
import com.athena.graph.declarative.CelApprovalConditionEvaluator;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.llm.client.LlmToolCall;
import com.athena.tool.pipeline.BoundArguments;
import com.athena.tool.pipeline.IdentityBindingPort;
import com.athena.tool.pipeline.ResourceAccessPort;
import com.athena.tool.pipeline.SchemaValidationPort;
import com.athena.tool.pipeline.ToolArtifactOffloader;
import com.athena.tool.pipeline.ToolCircuitBreaker;
import com.athena.tool.pipeline.ToolEffectLedgerSupport;
import com.athena.tool.pipeline.ToolExecutionPipeline;
import com.athena.tool.pipeline.ToolExecutionPort;
import com.athena.tool.pipeline.ToolInvocation;
import com.athena.tool.pipeline.ToolInvocationResolver;
import com.athena.tool.pipeline.ToolInvocationResult;
import com.athena.tool.pipeline.ToolNodeRuntime;
import com.athena.tool.pipeline.ToolSideEffectLevels;
import com.athena.tool.runtime.McpIdentityArgumentBinder;
import com.athena.tool.runtime.McpIdentityArgumentBinder.BindResult;
import com.athena.tool.runtime.ToolArgumentsValidator;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolProvider.ToolDescriptor;
import com.athena.tool.runtime.ToolRunView;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** 图运行时工具执行流水线与初始调用对象装配工厂，负责将运行视图、身份绑定、参数校验、 产物存储与工具执行桥接器适配为 {@link ToolExecutionPipeline}。 */
@Component
public class AthenaToolPipelineFactory {

    private static final String TOOL_SANDBOX_EXECUTE = "sandbox_execute";
    private static final String ARG_SCRIPT = "script";
    private static final String META_SCRIPT_SHA256 = "script_sha256";
    private static final String TOOL_KIND_MCP = "mcp";
    private static final String TOOL_KIND_BUILTIN = "builtin";
    private static final String SIDE_EFFECT_LEVEL_UNKNOWN = ToolSideEffectLevels.UNKNOWN;
    private static final String JSON_PATH_ROOT = "$";
    private static final String FALLBACK_CALL_ID_PREFIX = "tc_";
    private static final String ERROR_TOOL_BRIDGE_UNAVAILABLE = "tool_bridge_unavailable";
    private static final int CIRCUIT_BREAKER_SAME_ARGS_LIMIT = 2;
    private static final int CIRCUIT_BREAKER_SAME_TOOL_LIMIT = 3;

    private final @Nullable ToolExecutionBridge toolBridge;
    private final @Nullable McpIdentityArgumentBinder identityBinder;
    private final @Nullable ToolArgumentsValidator argumentsValidator;
    private final @Nullable GraphArtifactStore artifactStore;
    private final ApprovalConditionEvaluator conditionEvaluator =
            new CelApprovalConditionEvaluator();

    /**
     * 构造工具执行流水线工厂实例，由 Spring 容器注入必需协作者（内部方法对字段保留空保护）。
     *
     * @param toolBridge 工具执行桥接器
     * @param identityBinder MCP 身份参数绑定器
     * @param argumentsValidator 工具参数 Schema 校验器
     * @param artifactStore 图产物存储
     */
    @Autowired
    public AthenaToolPipelineFactory(
            ToolExecutionBridge toolBridge,
            McpIdentityArgumentBinder identityBinder,
            ToolArgumentsValidator argumentsValidator,
            GraphArtifactStore artifactStore) {
        this.toolBridge = toolBridge;
        this.identityBinder = identityBinder;
        this.argumentsValidator = argumentsValidator;
        this.artifactStore = artifactStore;
    }

    /**
     * 基于运行视图与资源鉴权端口构建标准工具执行流水线。
     *
     * @param runView 当前工具运行视图；可为 {@code null}
     * @param options 工具执行选项；可为 {@code null}
     * @param resourceAccessPort 资源访问鉴权端口；可为 {@code null}
     * @param lockedFields 额外锁定的不可编辑字段集合；可为 {@code null}
     * @param effectLedger 副作用幂等账本支持组件；可为 {@code null}
     * @return 装配完成的工具执行流水线
     */
    public ToolExecutionPipeline buildPipeline(
            @Nullable ToolRunView runView,
            @Nullable ToolOptions options,
            @Nullable ResourceAccessPort resourceAccessPort,
            @Nullable Set<String> lockedFields,
            @Nullable ToolEffectLedgerSupport effectLedger) {
        AthenaToolPipelineAdapter adapter =
                new AthenaToolPipelineAdapter(runView, options, lockedFields);
        return ToolExecutionPipeline.builder(adapter)
                .resourceAccessPort(resourceAccessPort)
                .identityBindingPort(adapter)
                .schemaValidationPort(adapter)
                .circuitBreaker(
                        new ToolCircuitBreaker(
                                CIRCUIT_BREAKER_SAME_ARGS_LIMIT, CIRCUIT_BREAKER_SAME_TOOL_LIMIT))
                .artifactOffloader(
                        new ToolArtifactOffloader(
                                artifactStore, GraphArtifactStore.DEFAULT_OFFLOAD_THRESHOLD_BYTES))
                .conditionEvaluator(conditionEvaluator)
                .effectLedger(effectLedger)
                .build();
    }

    /**
     * 创建绑定指定运行视图与工具选项的工具调用解析器。
     *
     * @param runView 当前工具运行视图；可为 {@code null}
     * @param options 工具运行选项；可为 {@code null}
     * @return 工具调用解析器实例
     */
    public ToolInvocationResolver createInvocationResolver(
            @Nullable ToolRunView runView, @Nullable ToolOptions options) {
        return new ScopedToolInvocationResolver(runView, options);
    }

    /**
     * 根据工具调用请求解析描述符、参数与审批元数据并构造初始 {@link ToolInvocation}。
     *
     * @param request 工具调用装配请求参数对象
     * @return 初始化后的工具调用上下文
     */
    public ToolInvocation buildInvocation(InvocationRequest request) {
        ToolDescriptor descriptor =
                findDescriptor(request.runView(), request.call().name(), request.options());
        Map<String, Object> args = fromJson(request.call().argumentsJson());
        Map<String, Object> approvalMetadata = buildApprovalMetadata(request.call().name(), args);
        return toInitialInvocation(request, descriptor, args, approvalMetadata);
    }

    @Nullable
    private ToolDescriptor findDescriptor(
            @Nullable ToolRunView runView, String toolName, @Nullable ToolOptions options) {
        if (toolBridge == null || runView == null) {
            return null;
        }
        ToolOptions effectiveOptions = options != null ? options : ToolOptions.DEFAULT;
        return toolBridge.findDescriptor(runView, toolName, effectiveOptions).orElse(null);
    }

    private static Map<String, Object> buildApprovalMetadata(
            String functionName, Map<String, Object> args) {
        if (!TOOL_SANDBOX_EXECUTE.equals(functionName)) {
            return Map.of();
        }
        if (!(args.get(ARG_SCRIPT) instanceof String script)) {
            return Map.of();
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(META_SCRIPT_SHA256, Hashes.sha256Hex(script.getBytes(StandardCharsets.UTF_8)));
        return metadata;
    }

    private static ToolInvocation toInitialInvocation(
            InvocationRequest request,
            @Nullable ToolDescriptor descriptor,
            Map<String, Object> args,
            Map<String, Object> approvalMetadata) {
        LlmToolCall call = request.call();
        String serverId = descriptor != null ? descriptor.serverId() : null;
        String toolKind =
                serverId != null && !serverId.isBlank() ? TOOL_KIND_MCP : TOOL_KIND_BUILTIN;
        return ToolInvocation.builder()
                .toolId(descriptor != null ? descriptor.toolId() : call.name())
                .functionName(call.name())
                .protocolToolCallId(call.id())
                .toolKind(toolKind)
                .ordinal(request.seq())
                .serverId(serverId)
                .tags(descriptor != null ? descriptor.tags() : Set.of())
                .sideEffectLevel(
                        descriptor != null
                                ? descriptor.sideEffectLevel()
                                : SIDE_EFFECT_LEVEL_UNKNOWN)
                .requiresApproval(descriptor != null && descriptor.requiresApproval())
                .approvalWorkflowAccess(descriptor != null && descriptor.approvalWorkflowAccess())
                .inputSchema(descriptor != null ? descriptor.inputSchema() : Map.of())
                .arguments(args)
                .proposedArguments(args)
                .approvalMetadata(approvalMetadata)
                .effectivePolicy(request.effectivePolicy())
                .nodeContext(request.context())
                .toolCallSeq(request.seq())
                .supportsIdempotencyKey(descriptor != null && descriptor.supportsIdempotencyKey())
                .build();
    }

    private BoundArguments bindIdentity(
            @Nullable ToolRunView runView,
            ToolInvocation invocation,
            @Nullable Set<String> lockedFields) {
        Set<String> effectiveLocked = collectLockedFields(invocation, lockedFields);
        if (identityBinder == null || runView == null) {
            return BoundArguments.ok(invocation.arguments(), effectiveLocked);
        }
        String runId = invocation.nodeContext() != null ? invocation.nodeContext().runId() : "";
        BindResult result =
                identityBinder.bindArgumentsJson(
                        runId,
                        runView.ownerId(),
                        invocation.toolId(),
                        invocation.inputSchema(),
                        toJson(invocation.arguments()));
        if (!result.ok()) {
            return BoundArguments.error(result.errorCode(), result.errorMessage());
        }
        return BoundArguments.ok(fromJson(result.effectiveArgumentsJson()), effectiveLocked);
    }

    private Set<String> collectLockedFields(
            ToolInvocation invocation, @Nullable Set<String> lockedFields) {
        Set<String> effectiveLocked = new LinkedHashSet<>();
        if (lockedFields != null) {
            effectiveLocked.addAll(lockedFields);
        }
        if (identityBinder != null) {
            effectiveLocked.addAll(identityBinder.resolveLockedFields(invocation.inputSchema()));
        }
        return Set.copyOf(effectiveLocked);
    }

    @Nullable
    private String validateSchema(
            Map<String, Object> arguments, @Nullable Map<String, Object> schema) {
        if (argumentsValidator == null || schema == null || schema.isEmpty()) {
            return null;
        }
        var outcome = argumentsValidator.validateMapArguments(arguments, schema, JSON_PATH_ROOT);
        return outcome.valid() ? null : outcome.errorMessage();
    }

    private ToolInvocationResult executeViaBridge(
            @Nullable ToolRunView runView,
            @Nullable ToolOptions options,
            ToolInvocation invocation) {
        if (toolBridge == null) {
            return ToolInvocationResult.error(ERROR_TOOL_BRIDGE_UNAVAILABLE, "工具执行桥接器未初始化。");
        }
        NodeContext nodeContext = invocation.nodeContext();
        String callId = resolveCallId(invocation, nodeContext);
        String idempotencyKey =
                invocation.idempotencyKey() != null && !invocation.idempotencyKey().isBlank()
                        ? invocation.idempotencyKey()
                        : resolveIdempotencyKey(nodeContext, invocation.toolCallSeq(), callId);
        ToolExecutionContext context =
                new ToolExecutionContext(
                        nodeContext != null ? nodeContext.runId() : "",
                        runView != null ? runView.sessionId() : "",
                        runView != null ? runView.ownerId() : "",
                        callId,
                        invocation.functionName(),
                        toJson(invocation.arguments()),
                        callId,
                        options != null ? options : ToolOptions.DEFAULT,
                        resolveExecutionControl(),
                        idempotencyKey);
        ToolExecutionResult res = toolBridge.executeToolCall(runView, context);
        if (res.success()) {
            return ToolInvocationResult.ok(res.outputText(), res.outcome());
        }
        return ToolInvocationResult.error(res.errorCode(), res.outputText());
    }

    private static String resolveCallId(
            ToolInvocation invocation, @Nullable NodeContext nodeContext) {
        String protocolCallId = invocation.protocolToolCallId();
        if (protocolCallId != null && !protocolCallId.isBlank()) {
            return protocolCallId;
        }
        if (nodeContext != null) {
            return nodeContext.taskId() + "_" + invocation.toolCallSeq();
        }
        return FALLBACK_CALL_ID_PREFIX + invocation.toolCallSeq();
    }

    private static String resolveIdempotencyKey(
            @Nullable NodeContext nodeContext, int toolCallSeq, String fallbackCallId) {
        return nodeContext != null
                ? ToolEffectLedgerSupport.idempotencyKey(nodeContext, toolCallSeq)
                : fallbackCallId;
    }

    private static ExecutionControl resolveExecutionControl() {
        return ExecutionRuntimeScope.currentOptional()
                .<ExecutionControl>map(ctx -> ctx.lifecycle().cancellationToken())
                .orElse(ExecutionControl.NONE);
    }

    private static String toJson(@Nullable Map<String, Object> map) {
        try {
            return JacksonConfig.sharedJsonMapper()
                    .writeValueAsString(map == null ? Map.of() : map);
        } catch (JsonProcessingException e) {
            // 参数含不可序列化对象时降级为空 JSON 对象，交由下游 Schema 校验拦截。
            return "{}";
        }
    }

    private static Map<String, Object> fromJson(@Nullable String json) {
        try {
            return JacksonConfig.sharedJsonMapper()
                    .readValue(
                            json == null || json.isBlank() ? "{}" : json, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            // LLM 返回非法参数 JSON 时降级为空映射，由后续参数校验或工具层给出业务错误。
            return Map.of();
        }
    }

    /**
     * 构造初始 {@link ToolInvocation} 所需的参数对象。
     *
     * @param runView 当前工具运行视图；可为 {@code null}
     * @param options 工具执行选项；可为 {@code null}
     * @param call LLM 产生的工具调用声明
     * @param seq 同一任务内的工具调用序号
     * @param effectivePolicy 当前节点生效的能力策略
     * @param context 节点执行上下文
     */
    public record InvocationRequest(
            @Nullable ToolRunView runView,
            @Nullable ToolOptions options,
            LlmToolCall call,
            int seq,
            CapabilityPolicy effectivePolicy,
            NodeContext context) {}

    private final class AthenaToolPipelineAdapter
            implements IdentityBindingPort, SchemaValidationPort, ToolExecutionPort {

        private final @Nullable ToolRunView runView;
        private final @Nullable ToolOptions options;
        private final @Nullable Set<String> lockedFields;

        private AthenaToolPipelineAdapter(
                @Nullable ToolRunView runView,
                @Nullable ToolOptions options,
                @Nullable Set<String> lockedFields) {
            this.runView = runView;
            this.options = options;
            this.lockedFields = lockedFields;
        }

        @Override
        public BoundArguments bind(ToolInvocation invocation) {
            return bindIdentity(runView, invocation, lockedFields);
        }

        @Override
        public @Nullable String validate(
                Map<String, Object> arguments, @Nullable Map<String, Object> schema) {
            return validateSchema(arguments, schema);
        }

        @Override
        public ToolInvocationResult execute(ToolInvocation invocation) {
            return executeViaBridge(runView, options, invocation);
        }
    }

    private final class ScopedToolInvocationResolver implements ToolInvocationResolver {

        private final @Nullable ToolRunView runView;
        private final @Nullable ToolOptions options;

        private ScopedToolInvocationResolver(
                @Nullable ToolRunView runView, @Nullable ToolOptions options) {
            this.runView = runView;
            this.options = options;
        }

        @Override
        public ToolInvocation resolve(ToolNodeRuntime.ToolCallInput input, NodeContext context) {
            return buildInvocation(
                    new InvocationRequest(
                            runView,
                            options,
                            new LlmToolCall(
                                    input.callId(), input.toolName(), input.argumentsJson()),
                            input.seq(),
                            context.effectivePolicy(),
                            context));
        }
    }
}
