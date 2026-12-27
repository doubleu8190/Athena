package com.athena.run.graph;

import com.athena.common.Hashes;
import com.athena.common.execution.ExecutionControl;
import com.athena.common.policy.ApprovalConditionEvaluator;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.config.JacksonConfig;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.NodeContext;
import com.athena.graph.declarative.CelApprovalConditionEvaluator;
import com.athena.graph.middleware.tool.ArtifactOffloadInterceptor;
import com.athena.graph.middleware.tool.CircuitBreakerInterceptor;
import com.athena.graph.middleware.tool.IdentityParamBindingInterceptor.BoundArguments;
import com.athena.graph.middleware.tool.IdentityParamBindingInterceptor.IdentityBindingPort;
import com.athena.graph.middleware.tool.PolicyIntersectionInterceptor.ResourceAccessPort;
import com.athena.graph.middleware.tool.PostEditRevalidationInterceptor.SchemaValidationPort;
import com.athena.graph.middleware.tool.ToolEffectLedgerSupport;
import com.athena.graph.middleware.tool.ToolExecutionPort;
import com.athena.graph.middleware.tool.ToolInterceptorChain;
import com.athena.graph.middleware.tool.ToolInvocation;
import com.athena.graph.middleware.tool.ToolInvocationResult;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.llm.client.LlmToolCall;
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
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.lang.Nullable;

public final class AthenaToolInterceptorAdapter {

    private static final String TOOL_SANDBOX_EXECUTE = "sandbox_execute";
    private static final String ARG_SCRIPT = "script";
    private static final String META_SCRIPT_SHA256 = "script_sha256";
    private static final String TOOL_KIND_MCP = "mcp";
    private static final String TOOL_KIND_BUILTIN = "builtin";
    private static final String DEFAULT_SIDE_EFFECT_LEVEL = "read";

    private final ToolExecutionBridge toolBridge;
    private final McpIdentityArgumentBinder identityBinder;
    private final ToolArgumentsValidator argumentsValidator;
    private final GraphArtifactStore artifactStore;
    private final ApprovalConditionEvaluator conditionEvaluator = new CelApprovalConditionEvaluator();

    public AthenaToolInterceptorAdapter(
            ToolExecutionBridge toolBridge,
            McpIdentityArgumentBinder identityBinder,
            ToolArgumentsValidator argumentsValidator,
            GraphArtifactStore artifactStore) {
        this.toolBridge = toolBridge;
        this.identityBinder = identityBinder;
        this.argumentsValidator = argumentsValidator;
        this.artifactStore = artifactStore;
    }

    public ToolInterceptorChain buildChain(
            ToolRunView runView,
            ToolOptions options,
            ResourceAccessPort resourceAccessPort,
            Set<String> lockedFields,
            @Nullable ToolEffectLedgerSupport effectLedger) {
        IdentityBindingPort identityPort = invocation -> bindIdentity(runView, invocation, lockedFields);
        SchemaValidationPort schemaPort = this::validateSchema;
        ToolExecutionPort terminalPort = invocation -> executeViaBridge(runView, options, invocation);
        // 幂等账本仅包裹审批与二次校验通过后的终端执行端口，防止审批中断前误写入 IN_FLIGHT。
        ToolExecutionPort guardedTerminal = effectLedger == null
                ? terminalPort
                : invocation -> effectLedger.executeWithLedger(invocation, terminalPort);
        return ToolInterceptorChain.standard(
                resourceAccessPort,
                identityPort,
                schemaPort,
                new CircuitBreakerInterceptor(),
                new ArtifactOffloadInterceptor(artifactStore, GraphArtifactStore.DEFAULT_OFFLOAD_THRESHOLD_BYTES),
                conditionEvaluator,
                guardedTerminal);
    }

    public ToolInvocation buildInvocation(
            ToolRunView runView,
            ToolOptions options,
            LlmToolCall call,
            int seq,
            CapabilityPolicy effectivePolicy,
            NodeContext context) {
        ToolDescriptor descriptor = findDescriptor(runView, call.name(), options);
        Map<String, Object> args = fromJson(call.argumentsJson());
        Map<String, Object> approvalMetadata = buildApprovalMetadata(call.name(), args);
        return toInitialInvocation(call, seq, descriptor, args, approvalMetadata, effectivePolicy, context);
    }

    @Nullable
    private ToolDescriptor findDescriptor(ToolRunView runView, String toolName, @Nullable ToolOptions options) {
        if (toolBridge == null) {
            return null;
        }
        ToolOptions effectiveOptions = options != null ? options : ToolOptions.DEFAULT;
        return toolBridge.findDescriptor(runView, toolName, effectiveOptions).orElse(null);
    }

    private static Map<String, Object> buildApprovalMetadata(String functionName, Map<String, Object> args) {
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
            LlmToolCall call,
            int seq,
            @Nullable ToolDescriptor descriptor,
            Map<String, Object> args,
            Map<String, Object> approvalMetadata,
            CapabilityPolicy effectivePolicy,
            NodeContext context) {
        String serverId = descriptor != null ? descriptor.serverId() : null;
        String toolKind = serverId != null && !serverId.isBlank() ? TOOL_KIND_MCP : TOOL_KIND_BUILTIN;
        return ToolInvocation.builder()
                .toolId(descriptor != null ? descriptor.toolId() : call.name())
                .functionName(call.name())
                .protocolToolCallId(call.id())
                .toolKind(toolKind)
                .ordinal(seq)
                .serverId(serverId)
                .tags(descriptor != null ? descriptor.tags() : Set.of())
                .sideEffectLevel(descriptor != null ? descriptor.sideEffectLevel() : DEFAULT_SIDE_EFFECT_LEVEL)
                .requiresApproval(descriptor != null && descriptor.requiresApproval())
                .approvalWorkflowAccess(descriptor != null && descriptor.approvalWorkflowAccess())
                .inputSchema(descriptor != null ? descriptor.inputSchema() : Map.of())
                .arguments(args)
                .proposedArguments(args)
                .approvalMetadata(approvalMetadata)
                .effectivePolicy(effectivePolicy)
                .nodeContext(context)
                .toolCallSeq(seq)
                .build();
    }

    private BoundArguments bindIdentity(
            ToolRunView runView, ToolInvocation invocation, Set<String> lockedFields) {
        Set<String> effectiveLocked = collectLockedFields(invocation, lockedFields);
        if (identityBinder == null || runView == null) {
            return BoundArguments.ok(invocation.arguments(), effectiveLocked);
        }
        String runId = invocation.nodeContext() != null ? invocation.nodeContext().runId() : "";
        BindResult result = identityBinder.bindArgumentsJson(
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

    private Set<String> collectLockedFields(ToolInvocation invocation, @Nullable Set<String> lockedFields) {
        Set<String> effectiveLocked = new LinkedHashSet<>();
        if (lockedFields != null) {
            effectiveLocked.addAll(lockedFields);
        }
        if (identityBinder != null) {
            effectiveLocked.addAll(identityBinder.resolveLockedFields(invocation.inputSchema()));
        }
        return Set.copyOf(effectiveLocked);
    }

    private String validateSchema(Map<String, Object> arguments, Map<String, Object> schema) {
        if (argumentsValidator == null || schema == null || schema.isEmpty()) {
            return null;
        }
        var outcome = argumentsValidator.validateMapArguments(arguments, schema, "$");
        return outcome.valid() ? null : outcome.errorMessage();
    }

    private ToolInvocationResult executeViaBridge(
            ToolRunView runView, ToolOptions options, ToolInvocation invocation) {
        NodeContext nodeContext = invocation.nodeContext();
        String callId = resolveCallId(invocation, nodeContext);
        String idempotencyKey = resolveIdempotencyKey(nodeContext, invocation.toolCallSeq(), callId);
        ToolExecutionContext context = new ToolExecutionContext(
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

    private static String resolveCallId(ToolInvocation invocation, @Nullable NodeContext nodeContext) {
        String protocolCallId = invocation.protocolToolCallId();
        if (protocolCallId != null && !protocolCallId.isBlank()) {
            return protocolCallId;
        }
        if (nodeContext != null) {
            return nodeContext.taskId() + "_" + invocation.toolCallSeq();
        }
        return "tc_" + invocation.toolCallSeq();
    }

    private static String resolveIdempotencyKey(
            @Nullable NodeContext nodeContext, int toolCallSeq, String fallbackCallId) {
        return nodeContext != null
                ? ToolEffectLedgerSupport.idempotencyKey(nodeContext, toolCallSeq)
                : fallbackCallId;
    }

    private static ExecutionControl resolveExecutionControl() {
        return ExecutionRuntimeScope.currentOptional()
                .<ExecutionControl>map(ExecutionRuntimeContext::cancellationToken)
                .orElse(ExecutionControl.NONE);
    }

    private static String toJson(Map<String, Object> map) {
        try {
            return JacksonConfig.sharedJsonMapper().writeValueAsString(map == null ? Map.of() : map);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }

    private static Map<String, Object> fromJson(String json) {
        try {
            return JacksonConfig.sharedJsonMapper().readValue(
                    json == null || json.isBlank() ? "{}" : json,
                    new TypeReference<>() {
                    });
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }
}
