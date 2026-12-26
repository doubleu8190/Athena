package com.athena.run.graph;

import com.athena.common.Hashes;
import com.athena.config.JacksonConfig;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.CapabilityPolicy;
import com.athena.graph.core.NodeContext;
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
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.lang.Nullable;

public final class AthenaToolInterceptorAdapter {

    private final ToolExecutionBridge toolBridge;
    private final McpIdentityArgumentBinder identityBinder;
    private final ToolArgumentsValidator argumentsValidator;
    private final GraphArtifactStore artifactStore;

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
            Set<String> lockedFields) {
        return buildChain(runView, options, resourceAccessPort, lockedFields, null);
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
                guardedTerminal);
    }

    public ToolInvocation buildInvocation(
            ToolRunView runView,
            ToolOptions options,
            LlmToolCall call,
            int seq,
            CapabilityPolicy effectivePolicy,
            NodeContext context) {
        ToolOptions effectiveOptions = options != null ? options : ToolOptions.DEFAULT;
        Optional<ToolDescriptor> descOpt = toolBridge != null
                ? toolBridge.findDescriptor(runView, call.name(), effectiveOptions)
                : Optional.empty();
        Map<String, Object> args = fromJson(call.argumentsJson());
        String toolId = descOpt.map(ToolDescriptor::toolId).orElse(call.name());
        String serverId = descOpt.map(ToolDescriptor::serverId).orElse(null);
        String toolKind = serverId != null && !serverId.isBlank() ? "mcp" : "builtin";
        Set<String> tags = descOpt.map(ToolDescriptor::tags).orElse(Set.of());
        String sideEffectLevel = descOpt.map(ToolDescriptor::sideEffectLevel).orElse("read");
        boolean requiresApproval = descOpt.map(ToolDescriptor::requiresApproval).orElse(false);
        boolean approvalWorkflowAccess = descOpt.map(ToolDescriptor::approvalWorkflowAccess).orElse(false);
        Map<String, Object> inputSchema = descOpt.map(ToolDescriptor::inputSchema).orElse(Map.of());

        Map<String, Object> approvalMetadata = new LinkedHashMap<>();
        if ("sandbox_execute".equals(call.name()) && args.get("script") instanceof String script) {
            approvalMetadata.put(
                    "script_sha256",
                    Hashes.sha256Hex(script.getBytes(StandardCharsets.UTF_8)));
        }

        return new ToolInvocation(
                toolId,
                call.name(),
                call.id(),
                toolKind,
                seq,
                serverId,
                tags,
                sideEffectLevel,
                requiresApproval,
                approvalWorkflowAccess,
                inputSchema,
                args,
                args,
                approvalMetadata,
                Set.of(),
                false,
                false,
                null,
                null,
                effectivePolicy,
                context,
                seq,
                null);
    }

    private BoundArguments bindIdentity(
            ToolRunView runView, ToolInvocation invocation, Set<String> lockedFields) {
        Set<String> effectiveLocked = new java.util.LinkedHashSet<>();
        if (lockedFields != null) {
            effectiveLocked.addAll(lockedFields);
        }
        if (identityBinder != null) {
            effectiveLocked.addAll(identityBinder.resolveLockedFields(invocation.inputSchema()));
        }
        if (identityBinder == null || runView == null) {
            return BoundArguments.ok(invocation.arguments(), Set.copyOf(effectiveLocked));
        }
        String rawJson = toJson(invocation.arguments());
        BindResult result = identityBinder.bindArgumentsJson(
                invocation.nodeContext() != null ? invocation.nodeContext().runId() : "",
                runView.ownerId(),
                invocation.toolId(),
                invocation.inputSchema(),
                rawJson);
        if (!result.ok()) {
            return BoundArguments.error(result.errorCode(), result.errorMessage());
        }
        Map<String, Object> boundMap = fromJson(result.effectiveArgumentsJson());
        return BoundArguments.ok(boundMap, Set.copyOf(effectiveLocked));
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
        String callId = invocation.protocolToolCallId() != null && !invocation.protocolToolCallId().isBlank()
                ? invocation.protocolToolCallId()
                : (invocation.nodeContext() != null
                        ? invocation.nodeContext().taskId() + "_" + invocation.toolCallSeq()
                        : "tc_" + invocation.toolCallSeq());
        String idempotencyKey = invocation.nodeContext() != null
                ? ToolEffectLedgerSupport.idempotencyKey(invocation.nodeContext(), invocation.toolCallSeq())
                : callId;
        com.athena.common.execution.ExecutionControl executionControl =
                com.athena.graph.runtime.ExecutionRuntimeScope.currentOptional()
                        .map(com.athena.graph.runtime.ExecutionRuntimeContext::cancellationToken)
                        .<com.athena.common.execution.ExecutionControl>map(token -> token)
                        .orElse(com.athena.common.execution.ExecutionControl.NONE);
        ToolExecutionContext context = new ToolExecutionContext(
                invocation.nodeContext() != null ? invocation.nodeContext().runId() : "",
                runView != null ? runView.sessionId() : "",
                runView != null ? runView.ownerId() : "",
                callId,
                invocation.functionName(),
                toJson(invocation.arguments()),
                callId,
                options != null ? options : ToolOptions.DEFAULT,
                executionControl,
                idempotencyKey);
        ToolExecutionResult res = toolBridge.executeToolCall(runView, context);
        if (res.success()) {
            return ToolInvocationResult.ok(res.outputText(), res.outcome());
        }
        return ToolInvocationResult.error(res.errorCode(), res.outputText());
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
