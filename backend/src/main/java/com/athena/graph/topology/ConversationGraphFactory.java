package com.athena.graph.topology;

import com.athena.graph.context.CanonicalHistoryChannel;
import com.athena.graph.context.CanonicalHistoryEntry;
import com.athena.graph.context.CompactionPolicy;
import com.athena.graph.context.ContextCompactionNode;
import com.athena.graph.context.ContextProjector;
import com.athena.graph.context.EpisodeSummarizer;
import com.athena.graph.context.WorkingContextView;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.Send;
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.core.SubgraphResolver;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.middleware.ToolAuditRecord;
import com.athena.graph.middleware.tool.CircuitBreakerChannel;
import com.athena.graph.middleware.tool.CircuitBreakerDelta;
import com.athena.graph.middleware.tool.CircuitBreakerState;
import com.athena.graph.middleware.tool.ToolApprovalInterruptException;
import com.athena.graph.middleware.tool.ToolEffectLedgerSupport;
import com.athena.graph.middleware.tool.ToolInterceptorChain;
import com.athena.graph.middleware.tool.ToolInvocation;
import com.athena.graph.middleware.tool.ToolInvocationResult;
import com.athena.graph.middleware.tool.ToolResumeSupport;
import com.athena.graph.middleware.tool.ToolResumeSupport.ResolvedToolResume;
import com.athena.graph.middleware.tool.ToolResumeSupport.TerminalDecision;
import com.athena.graph.runtime.StreamMode;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.client.TokenCounter;
import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class ConversationGraphFactory {

    public static final String FINAL_ANSWER_CHANNEL = "final_answer";
    public static final String PLAN_CHANNEL = "execution_plan";
    public static final String REQUEST_USER_INPUT_TOOL = "request_user_input";
    public static final String PROPOSE_PLAN_TOOL = "propose_execution_plan";
    public static final String DISPATCH_SUBAGENTS_TOOL = "dispatch_subagents";

    public record LlmTurnResponse(
            String content,
            String reasoningContent,
            List<LlmToolCall> toolCalls,
            LlmUsage usage,
            Long ttftMs) {

        public LlmTurnResponse(
                String content,
                List<LlmToolCall> toolCalls,
                LlmUsage usage,
                Long ttftMs) {
            this(content, null, toolCalls, usage, ttftMs);
        }

        public LlmTurnResponse {
            content = content == null ? "" : content;
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        }
    }

    @FunctionalInterface
    public interface LlmTurnPort {
        LlmTurnResponse invoke(List<LlmMessage> messages, NodeContext context);
    }

    @FunctionalInterface
    public interface ToolCallResolver {
        ToolInvocation resolve(
                LlmToolCall call,
                int seq,
                NodeStateView state,
                NodeContext context);
    }

    public record Config(
            String graphVersionId,
            String systemPrompt,
            String frozenReference,
            CompactionPolicy compactionPolicy,
            EpisodeSummarizer summarizer,
            CapabilityPolicy policy,
            int recursionLimit,
            LlmTurnPort llmPort,
            ToolCallResolver toolCallResolver,
            ToolInterceptorChain toolInterceptorChain,
            Map<String, CompiledGraph> subgraphs,
            SubgraphResolver subagentResolver,
            ToolEffectLedgerSupport effectLedger,
            int maxEmptyRetries,
            String promptCacheKey) {

        public Config(
                String graphVersionId,
                String systemPrompt,
                String frozenReference,
                CompactionPolicy compactionPolicy,
                EpisodeSummarizer summarizer,
                CapabilityPolicy policy,
                int recursionLimit,
                LlmTurnPort llmPort,
                ToolCallResolver toolCallResolver,
                ToolInterceptorChain toolInterceptorChain,
                Map<String, CompiledGraph> subgraphs) {
            this(
                    graphVersionId,
                    systemPrompt,
                    frozenReference,
                    compactionPolicy,
                    summarizer,
                    policy,
                    recursionLimit,
                    llmPort,
                    toolCallResolver,
                    toolInterceptorChain,
                    subgraphs,
                    null,
                    null,
                    1,
                    null);
        }

        public Config {
            Objects.requireNonNull(graphVersionId, "graphVersionId");
            Objects.requireNonNull(llmPort, "llmPort");
            compactionPolicy = compactionPolicy == null ? CompactionPolicy.defaults() : compactionPolicy;
            summarizer = summarizer == null ? EpisodeSummarizer.DETERMINISTIC : summarizer;
            policy = policy == null ? CapabilityPolicy.mainAgentDefault() : policy;
            recursionLimit = Math.max(4, recursionLimit);
            subgraphs = subgraphs == null ? Map.of() : Map.copyOf(subgraphs);
            maxEmptyRetries = Math.max(0, maxEmptyRetries);
        }
    }

    private ConversationGraphFactory() {
    }

    public static CompiledGraph build(Config config) {
        ContextProjector projector = new ContextProjector();
        TokenCounter tokenCounter = new TokenCounter();

        StateGraphBuilder builder = new StateGraphBuilder()
                .channel(CanonicalHistoryChannel.create())
                .channel(LastValueChannel.of(
                        ContextCompactionNode.WORKING_CONTEXT_CHANNEL,
                        WorkingContextView.class,
                        WorkingContextView.empty()))
                .channel(CircuitBreakerChannel.create())
                .channel(LastValueChannel.of(FINAL_ANSWER_CHANNEL, String.class, ""))
                .channel(LastValueChannel.of(PLAN_CHANNEL, List.class, List.of()))
                .defaultPolicy(config.policy())
                .recursionLimit(config.recursionLimit())
                .addNode("ingest_input", ConversationGraphFactory::runIngestInput)
                .addNode(
                        "compact_context",
                        (state, ctx) -> new ContextCompactionNode(
                                        config.compactionPolicy(),
                                        tokenCounter,
                                        projector,
                                        ctx.artifactStore(),
                                        config.summarizer(),
                                        config.systemPrompt(),
                                        config.frozenReference())
                                .execute(state, ctx))
                .addNode("llm_node", (state, ctx) -> runLlmNode(config, projector, state, ctx))
                .addNode("tool_exec", (state, ctx) -> runSingleToolExec(config, state, ctx))
                .addNode("human_input", ConversationGraphFactory::runHumanInputNode)
                .addNode("plan_review", ConversationGraphFactory::runPlanReviewNode)
                .addEdge("ingest_input", "compact_context")
                .addEdge("compact_context", "llm_node")
                .addEdge("tool_exec", "compact_context")
                .addEdge("human_input", "compact_context")
                .addEdge("plan_review", "compact_context")
                .entryPoint("ingest_input");

        if (config.subagentResolver() != null) {
            builder.addDynamicSubgraphNode(
                    "dispatch_subagent",
                    config.subagentResolver(),
                    ConversationGraphFactory::mapDynamicSubagentOutput,
                    Set.of(),
                    config.policy());
            builder.addEdge("dispatch_subagent", "compact_context");
        }
        Set<String> llmTargets = new java.util.LinkedHashSet<>();
        llmTargets.add("tool_exec");
        llmTargets.add("human_input");
        llmTargets.add("plan_review");
        llmTargets.add(GraphConstants.END);
        if (config.subagentResolver() != null) {
            llmTargets.add("dispatch_subagent");
        }
        builder.addConditionalEdge("llm_node", state -> List.of(GraphConstants.END), llmTargets);
        return builder.compile(config.graphVersionId());
    }

    @SuppressWarnings("unchecked")
    private static NodeOutcome runIngestInput(NodeStateView state, NodeContext ctx) {
        Map<String, Object> input = state.inputPayload();
        List<CanonicalHistoryEntry> history = readHistory(state);
        long nextSeq = nextSeq(history);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(CircuitBreakerChannel.DEFAULT_NAME, CircuitBreakerDelta.reset());

        if (input != null && !input.isEmpty()) {
            Object rawUserText = input.get("user_text");
            if (rawUserText instanceof String text && !text.isBlank()) {
                Map<String, Object> metadata = new LinkedHashMap<>();
                if (input.get("metadata") instanceof Map<?, ?> m) {
                    m.forEach((k, v) -> metadata.put(String.valueOf(k), v));
                }
                if (input.get("parts") instanceof List<?> parts) {
                    metadata.put("parts", parts);
                }
                CanonicalHistoryEntry userEntry = new CanonicalHistoryEntry(
                        nextSeq, "user", text, null, null, null, metadata);
                updates.put(CanonicalHistoryChannel.DEFAULT_NAME, List.of(userEntry));
            }
        }
        return StateUpdate.of(updates);
    }

    private static NodeOutcome runLlmNode(
            Config config, ContextProjector projector, NodeStateView state, NodeContext ctx) {
        List<CanonicalHistoryEntry> history = readHistory(state);
        WorkingContextView view =
                state.get(ContextCompactionNode.WORKING_CONTEXT_CHANNEL) instanceof WorkingContextView existing
                        ? existing
                        : WorkingContextView.empty();
        List<LlmMessage> messages = projector.project(
                config.systemPrompt(), config.frozenReference(), view, history);

        LlmTurnResponse response = invokeLlmWithEmptyRetry(config, messages, ctx);
        recordLlmUsage(ctx, response);

        long assistantSeq = nextSeq(history);
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (!response.toolCalls().isEmpty()) {
            metadata.put("tool_calls", encodeToolCalls(response.toolCalls()));
        }
        if (response.reasoningContent() != null && !response.reasoningContent().isBlank()) {
            metadata.put("reasoning_content", response.reasoningContent());
        }
        CanonicalHistoryEntry assistantEntry = new CanonicalHistoryEntry(
                assistantSeq, "assistant", response.content(), null, null, null, metadata);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(CanonicalHistoryChannel.DEFAULT_NAME, List.of(assistantEntry));

        if (response.toolCalls().isEmpty()) {
            updates.put(FINAL_ANSWER_CHANNEL, response.content());
            return StateUpdate.of(updates);
        }

        List<Send> sends = buildToolSends(config, response.toolCalls(), assistantSeq);
        return new SendBatch(sends, updates);
    }

    private static LlmTurnResponse invokeLlmWithEmptyRetry(
            Config config, List<LlmMessage> messages, NodeContext ctx) {
        int maxAttempts = config.maxEmptyRetries() + 1;
        LlmTurnResponse last = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            ctx.checkCancelled();
            LlmTurnResponse response = config.llmPort().invoke(messages, ctx);
            last = response;
            if (!response.toolCalls().isEmpty() || !response.content().isBlank()) {
                return response;
            }
        }
        return last == null
                ? new LlmTurnResponse("", null, List.of(), null, null)
                : last;
    }

    private static List<Send> buildToolSends(
            Config config, List<LlmToolCall> toolCalls, long assistantSeq) {
        List<Send> sends = new ArrayList<>(toolCalls.size());
        for (int i = 0; i < toolCalls.size(); i++) {
            LlmToolCall call = toolCalls.get(i);
            long resultSeq = assistantSeq + 1L + i;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("call_id", call.id() == null ? "" : call.id());
            payload.put("name", call.name() == null ? "" : call.name());
            payload.put("arguments_json", call.argumentsJson() == null ? "{}" : call.argumentsJson());
            payload.put("tool_call_seq", i);
            payload.put("result_seq", resultSeq);

            String targetNode = routeToolTarget(config, call.name());
            sends.add(new Send(targetNode, payload));
        }
        return sends;
    }

    private static String routeToolTarget(Config config, String name) {
        if (REQUEST_USER_INPUT_TOOL.equals(name)) {
            return "human_input";
        }
        if (PROPOSE_PLAN_TOOL.equals(name)) {
            return "plan_review";
        }
        if (DISPATCH_SUBAGENTS_TOOL.equals(name) && config.subagentResolver() != null) {
            return "dispatch_subagent";
        }
        return "tool_exec";
    }

    private static NodeOutcome runSingleToolExec(
            Config config, NodeStateView state, NodeContext ctx) {
        LlmToolCall call = parseSingleCall(state.inputPayload());
        int seq = intValue(state.inputPayload(), "tool_call_seq", 0);
        long resultSeq = longValue(state.inputPayload(), "result_seq", nextSeq(readHistory(state)));
        if (call == null || config.toolCallResolver() == null || config.toolInterceptorChain() == null) {
            return StateUpdate.empty();
        }

        CircuitBreakerState cbState =
                state.get(CircuitBreakerChannel.DEFAULT_NAME) instanceof CircuitBreakerState cb
                        ? cb
                        : CircuitBreakerState.empty();

        ToolInvocation resolved = config.toolCallResolver().resolve(call, seq, state, ctx);
        ResolvedToolResume resume = ToolResumeSupport.resolve(resolved, ctx, seq, call.name(), call.id());
        if (resume.terminalDecision() == TerminalDecision.REJECTED) {
            recordRejectedAudit(ctx, call, seq);
            CanonicalHistoryEntry rejectedEntry = new CanonicalHistoryEntry(
                    resultSeq,
                    "tool",
                    "工具调用已被审批拒绝: " + call.name(),
                    call.id(),
                    call.name(),
                    null,
                    Map.of("success", false, "rejected", true));
            return StateUpdate.of(Map.of(CanonicalHistoryChannel.DEFAULT_NAME, List.of(rejectedEntry)));
        }
        if (resume.terminalDecision() == TerminalDecision.EXPIRED) {
            recordRejectedAudit(ctx, call, seq);
            CanonicalHistoryEntry expiredEntry = new CanonicalHistoryEntry(
                    resultSeq,
                    "tool",
                    "工具调用审批已超时过期: " + call.name(),
                    call.id(),
                    call.name(),
                    null,
                    Map.of("success", false, "expired", true));
            return StateUpdate.of(Map.of(CanonicalHistoryChannel.DEFAULT_NAME, List.of(expiredEntry)));
        }

        Object resumeRaw = resume.effectiveResumeRaw();
        ToolInvocation invocation = resume.invocation().withCircuitBreakerState(cbState);

        try {
            ToolInvocationResult result = config.toolInterceptorChain().execute(invocation);
            recordResolvedApprovalAuditIfApplicable(ctx, invocation, resumeRaw, result);
            emitToolCompleted(ctx, call, result);

            CanonicalHistoryEntry toolEntry = new CanonicalHistoryEntry(
                    resultSeq,
                    "tool",
                    result.outputText(),
                    call.id(),
                    call.name(),
                    result.artifactRef(),
                    Map.of("success", result.success()));

            Map<String, Object> writes = new LinkedHashMap<>();
            writes.put(CanonicalHistoryChannel.DEFAULT_NAME, List.of(toolEntry));
            if (result.circuitBreakerDelta() != null) {
                writes.put(CircuitBreakerChannel.DEFAULT_NAME, result.circuitBreakerDelta());
            }
            return StateUpdate.of(writes);
        } catch (ToolApprovalInterruptException interrupt) {
            return new InterruptSignal(List.of(interrupt.interruptSpec()), Map.of());
        }
    }

    private static NodeOutcome runHumanInputNode(NodeStateView state, NodeContext ctx) {
        LlmToolCall call = parseSingleCall(state.inputPayload());
        int seq = intValue(state.inputPayload(), "tool_call_seq", 0);
        long resultSeq = longValue(state.inputPayload(), "result_seq", nextSeq(readHistory(state)));
        if (call == null) {
            return StateUpdate.empty();
        }

        String interruptId = userInputInterruptId(ctx, seq, call.id());
        Object resumeRaw = ctx.resumePayloadFor(interruptId);
        if (resumeRaw == null && call.id() != null && !call.id().isBlank()) {
            resumeRaw = ctx.resumePayloadFor(call.id());
        }

        if (resumeRaw == null) {
            Map<String, Object> args = parseJsonObject(call.argumentsJson());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("question", args.getOrDefault("question", ""));
            payload.put("options", args.getOrDefault("options", List.of()));
            payload.put("allow_multiple", Boolean.TRUE.equals(args.get("allow_multiple")));
            payload.put("protocol_tool_call_id", call.id());
            payload.put("tool_kind", "builtin");
            payload.put("ordinal", seq);
            InterruptSpec spec = new InterruptSpec(
                    interruptId,
                    InterruptType.USER_INPUT,
                    payload,
                    Map.of(),
                    Map.of("mode", "SESSION_OWNER"));
            return new InterruptSignal(List.of(spec), Map.of());
        }

        if (ToolResumeSupport.isExpiredDecision(resumeRaw)) {
            CanonicalHistoryEntry expiredEntry = new CanonicalHistoryEntry(
                    resultSeq,
                    "tool",
                    "用户输入等待已超时过期。",
                    call.id(),
                    call.name(),
                    null,
                    Map.of("success", false, "expired", true, "interaction", true));
            return StateUpdate.of(Map.of(CanonicalHistoryChannel.DEFAULT_NAME, List.of(expiredEntry)));
        }
        String answer = extractAnswerText(resumeRaw);
        CanonicalHistoryEntry toolEntry = new CanonicalHistoryEntry(
                resultSeq,
                "tool",
                answer,
                call.id(),
                call.name(),
                null,
                Map.of("success", true, "interaction", true));
        return StateUpdate.of(Map.of(CanonicalHistoryChannel.DEFAULT_NAME, List.of(toolEntry)));
    }

    private static NodeOutcome runPlanReviewNode(NodeStateView state, NodeContext ctx) {
        LlmToolCall call = parseSingleCall(state.inputPayload());
        int seq = intValue(state.inputPayload(), "tool_call_seq", 0);
        long resultSeq = longValue(state.inputPayload(), "result_seq", nextSeq(readHistory(state)));
        if (call == null) {
            return StateUpdate.empty();
        }
        String interruptId = planReviewInterruptId(ctx, seq, call.id());
        Object resumeRaw = ctx.resumePayloadFor(interruptId);
        if (resumeRaw == null && call.id() != null && !call.id().isBlank()) {
            resumeRaw = ctx.resumePayloadFor(call.id());
        }
        if (resumeRaw == null) {
            Map<String, Object> args = parseJsonObject(call.argumentsJson());
            Object steps = args.getOrDefault("plan", args.getOrDefault("steps", List.of()));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("title", args.getOrDefault("title", "执行计划审阅"));
            payload.put("plan", steps);
            payload.put("protocol_tool_call_id", call.id());
            payload.put("ordinal", seq);
            Map<String, Object> editableSchema = Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "plan", Map.of(
                                    "type", "array",
                                    "description", "可增删改与排序的执行步骤列表")));
            InterruptSpec spec = new InterruptSpec(
                    interruptId,
                    InterruptType.PLAN_REVIEW,
                    payload,
                    editableSchema,
                    Map.of("mode", "SESSION_OWNER"));
            return new InterruptSignal(List.of(spec), Map.of());
        }
        if (ToolResumeSupport.isExpiredDecision(resumeRaw)) {
            CanonicalHistoryEntry entry = new CanonicalHistoryEntry(
                    resultSeq,
                    "tool",
                    "执行计划审阅已超时过期。",
                    call.id(),
                    call.name(),
                    null,
                    Map.of("success", false, "expired", true, "plan_review", true));
            return StateUpdate.of(Map.of(CanonicalHistoryChannel.DEFAULT_NAME, List.of(entry)));
        }
        if (isRejectedDecision(resumeRaw)) {
            String comment = resumeRaw instanceof Map<?, ?> m && m.get("comment") instanceof String s ? s : "";
            String text = comment.isBlank() ? "执行计划已被驳回，请重新规划。" : "执行计划已被驳回: " + comment;
            CanonicalHistoryEntry entry = new CanonicalHistoryEntry(
                    resultSeq,
                    "tool",
                    text,
                    call.id(),
                    call.name(),
                    null,
                    Map.of("success", false, "rejected", true, "plan_review", true));
            return StateUpdate.of(Map.of(CanonicalHistoryChannel.DEFAULT_NAME, List.of(entry)));
        }
        List<?> revisedPlan = extractRevisedPlan(resumeRaw, parseJsonObject(call.argumentsJson()));
        String planJson;
        try {
            planJson = JacksonConfig.sharedJsonMapper().writeValueAsString(revisedPlan);
        } catch (Exception e) {
            planJson = "[]";
        }
        CanonicalHistoryEntry entry = new CanonicalHistoryEntry(
                resultSeq,
                "tool",
                "执行计划已确认: " + planJson,
                call.id(),
                call.name(),
                null,
                Map.of("success", true, "plan_review", true));
        return StateUpdate.of(Map.of(
                CanonicalHistoryChannel.DEFAULT_NAME, List.of(entry),
                PLAN_CHANNEL, revisedPlan));
    }

    private static List<?> extractRevisedPlan(Object resumeRaw, Map<String, Object> fallbackArgs) {
        if (resumeRaw instanceof Map<?, ?> map) {
            if (map.get("plan") instanceof List<?> plan) {
                return plan;
            }
            if (map.get("edited_arguments") instanceof Map<?, ?> edited && edited.get("plan") instanceof List<?> plan) {
                return plan;
            }
        }
        Object fallback = fallbackArgs.getOrDefault("plan", fallbackArgs.getOrDefault("steps", List.of()));
        return fallback instanceof List<?> list ? list : List.of();
    }

    private static String planReviewInterruptId(NodeContext ctx, int seq, String callId) {
        String seed = (ctx == null ? "" : ctx.threadId() + "|" + ctx.checkpointNs() + "|" + ctx.taskId())
                + "|" + seq + "|" + (callId == null ? "" : callId);
        return "tkt_plan_" + Hashes.sha256Hex(seed).substring(0, 19);
    }

    private static void recordResolvedApprovalAuditIfApplicable(
            NodeContext ctx, ToolInvocation invocation, Object resumeRaw, ToolInvocationResult result) {
        // ArtifactOffloadInterceptor 已在身份参数重绑定完成后写入包含 ticket_id 与真实 approved_arguments 的审计记录，
        // 避免此处用重绑定前的 invocation.arguments() 覆盖审计表。
        if (ctx == null || !(resumeRaw instanceof Map<?, ?> map)) {
            return;
        }
        if (invocation.protocolToolCallId() != null && !invocation.protocolToolCallId().isBlank()) {
            return;
        }
        StepTelemetryCollector collector = ctx.telemetryCollector();
        if (collector == null) {
            return;
        }
        String ticketId = map.get("ticket_id") instanceof String s ? s : null;
        if (ticketId == null || ticketId.isBlank()) {
            return;
        }
        collector.recordToolAudit(
                new ToolAuditRecord(
                        Ids.newId("aud"),
                        ctx.checkpointNs(),
                        invocation.toolId() == null ? invocation.functionName() : invocation.toolId(),
                        invocation.protocolToolCallId(),
                        invocation.functionName(),
                        invocation.toolKind(),
                        invocation.ordinal(),
                        invocation.proposedArguments(),
                        invocation.arguments(),
                        invocation.approvedBy(),
                        invocation.approvedAt(),
                        ticketId,
                        result.artifactRef() == null ? null : result.artifactRef().artifactId(),
                        null,
                        result.outputText(),
                        result.success() ? "COMPLETED" : "FAILED",
                        null,
                        result.success() ? null : result.errorCode()));
    }

    private static Map<String, Object> mapDynamicSubagentOutput(
            NodeStateView parentState, Map<String, Object> childState) {
        LlmToolCall call = parseSingleCall(parentState.inputPayload());
        long resultSeq = longValue(
                parentState.inputPayload(), "result_seq", nextSeq(readHistory(parentState)));
        String callId = call == null ? "" : call.id();
        String callName = call == null ? DISPATCH_SUBAGENTS_TOOL : call.name();

        String errorCode = childState.get("error_code") instanceof String s ? s : null;
        String finalAnswer = childState.get(FINAL_ANSWER_CHANNEL) instanceof String s ? s : "";
        boolean success = errorCode == null || errorCode.isBlank();
        String content = success
                ? finalAnswer
                : "子智能体执行失败: " + errorCode;

        CanonicalHistoryEntry entry = new CanonicalHistoryEntry(
                resultSeq,
                "tool",
                content,
                callId,
                callName,
                null,
                Map.of("success", success, "subagent", true));
        return Map.of(CanonicalHistoryChannel.DEFAULT_NAME, List.of(entry));
    }

    @SuppressWarnings("unchecked")
    private static ToolInvocation applyResumeDecision(ToolInvocation base, Object resumeRaw) {
        if (!(resumeRaw instanceof Map<?, ?> map)) {
            return base;
        }
        String decision = map.get("decision") instanceof String s ? s.trim().toLowerCase() : "";
        boolean approved = "approved".equals(decision) || "edited_approved".equals(decision);
        if (!approved) {
            return base;
        }
        boolean edited = "edited_approved".equals(decision) && map.get("edited_arguments") instanceof Map<?, ?>;
        Map<String, Object> effectiveArgs = base.arguments();
        if (edited) {
            Map<String, Object> editedMap = new LinkedHashMap<>();
            ((Map<?, ?>) map.get("edited_arguments"))
                    .forEach((k, v) -> editedMap.put(String.valueOf(k), v));
            effectiveArgs = editedMap;
        }
        String approvedBy = map.get("approved_by") instanceof String s ? s : null;
        Instant approvedAt = Instant.now();
        return new ToolInvocation(
                base.toolId(),
                base.functionName(),
                base.protocolToolCallId(),
                base.toolKind(),
                base.ordinal(),
                base.serverId(),
                base.tags(),
                base.sideEffectLevel(),
                base.requiresApproval(),
                base.approvalWorkflowAccess(),
                base.inputSchema(),
                effectiveArgs,
                base.proposedArguments(),
                base.approvalMetadata(),
                base.lockedFields(),
                true,
                edited,
                approvedBy,
                approvedAt,
                base.effectivePolicy(),
                base.nodeContext(),
                base.toolCallSeq(),
                base.circuitBreakerState());
    }

    private static boolean isRejectedDecision(Object resumeRaw) {
        if (!(resumeRaw instanceof Map<?, ?> map)) {
            return false;
        }
        return map.get("decision") instanceof String s && "rejected".equalsIgnoreCase(s.trim());
    }

    private static String extractAnswerText(Object resumeRaw) {
        if (resumeRaw instanceof String s) {
            return s;
        }
        if (resumeRaw instanceof Map<?, ?> map) {
            if (map.get("answer") instanceof String s) {
                return s;
            }
            if (map.get("text") instanceof String s) {
                return s;
            }
        }
        return String.valueOf(resumeRaw);
    }

    private static String userInputInterruptId(NodeContext ctx, int seq, String callId) {
        String seed = (ctx == null ? "" : ctx.threadId() + "|" + ctx.checkpointNs() + "|" + ctx.taskId())
                + "|" + seq + "|" + (callId == null ? "" : callId);
        return "tkt_in_" + Hashes.sha256Hex(seed).substring(0, 21);
    }

    private static void recordRejectedAudit(NodeContext ctx, LlmToolCall call, int seq) {
        StepTelemetryCollector collector = ctx.telemetryCollector();
        if (collector == null) {
            return;
        }
        collector.recordToolAudit(
                new ToolAuditRecord(
                        Ids.newId("aud"),
                        ctx.checkpointNs(),
                        call.name(),
                        call.id(),
                        call.name(),
                        "builtin",
                        seq,
                        parseJsonObject(call.argumentsJson()),
                        null,
                        null,
                        Instant.now(),
                        null,
                        "审批拒绝",
                        "工具调用已被审批拒绝: " + call.name(),
                        "REJECTED",
                        0L,
                        "approval_rejected"));
    }

    private static void emitToolCompleted(
            NodeContext ctx, LlmToolCall call, ToolInvocationResult result) {
        ctx.streamSink().emit(
                StreamMode.UPDATES,
                "tool_completed",
                ctx.checkpointNs(),
                ctx.superstep(),
                "tool_exec",
                Map.of(
                        "call_id", call.id() == null ? "" : call.id(),
                        "tool_name", call.name() == null ? "" : call.name(),
                        "success", result.success()));
    }

    private static void recordLlmUsage(NodeContext ctx, LlmTurnResponse response) {
        StepTelemetryCollector collector = ctx.telemetryCollector();
        if (collector == null) {
            return;
        }
        LlmUsage usage = response.usage();
        if (usage != null) {
            int cached = usage.cachedInputTokens() == null ? 0 : usage.cachedInputTokens();
            collector.recordLlmUsage(
                    ctx.telemetryTaskKey(),
                    response.ttftMs(),
                    usage.inputTokens(),
                    cached,
                    usage.outputTokens());
        }
        if (response.reasoningContent() != null && !response.reasoningContent().isBlank()) {
            collector.recordReasoning(ctx.telemetryTaskKey(), response.reasoningContent());
        }
    }

    private static LlmToolCall parseSingleCall(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return null;
        }
        String id = payload.get("call_id") instanceof String s ? s : "";
        String name = payload.get("name") instanceof String s ? s : "";
        String args = payload.get("arguments_json") instanceof String s ? s : "{}";
        if (name.isBlank()) {
            return null;
        }
        return new LlmToolCall(id, name, args);
    }

    private static Map<String, Object> parseJsonObject(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return JacksonConfig.sharedJsonMapper().readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<CanonicalHistoryEntry> readHistory(NodeStateView state) {
        return state.get(CanonicalHistoryChannel.DEFAULT_NAME) instanceof List<?> list
                ? (List<CanonicalHistoryEntry>) list
                : List.of();
    }

    private static int intValue(Map<String, Object> map, String key, int fallback) {
        if (map == null || !(map.get(key) instanceof Number num)) {
            return fallback;
        }
        return num.intValue();
    }

    private static long longValue(Map<String, Object> map, String key, long fallback) {
        if (map == null || !(map.get(key) instanceof Number num)) {
            return fallback;
        }
        return num.longValue();
    }

    private static List<Map<String, Object>> encodeToolCalls(List<LlmToolCall> toolCalls) {
        return toolCalls.stream()
                .map(tc -> Map.<String, Object>of(
                        "id", tc.id(),
                        "type", "function",
                        "function", Map.of("name", tc.name(), "arguments", tc.argumentsJson())))
                .toList();
    }

    private static long nextSeq(List<CanonicalHistoryEntry> history) {
        long max = 0L;
        for (CanonicalHistoryEntry entry : history) {
            if (entry.seq() > max) {
                max = entry.seq();
            }
        }
        return max + 1L;
    }
}
