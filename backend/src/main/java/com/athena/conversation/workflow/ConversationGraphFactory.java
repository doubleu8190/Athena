package com.athena.conversation.workflow;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.config.JacksonConfig;
import com.athena.conversation.context.CanonicalHistoryChannel;
import com.athena.conversation.context.CanonicalHistoryEntry;
import com.athena.conversation.context.CompactionPolicy;
import com.athena.conversation.context.ContextCompactionNode;
import com.athena.conversation.context.ContextProjector;
import com.athena.conversation.context.EpisodeSummarizer;
import com.athena.conversation.context.WorkingContextView;
import com.athena.graph.core.ActionNodeDefinition;
import com.athena.graph.core.BuiltInGraphIds;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.DynamicSubgraphNodeDefinition;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeDefinition;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.ResolvedSubgraph;
import com.athena.graph.core.Send;
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.core.SubgraphResolver;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.middleware.ToolAuditRecord;
import com.athena.graph.runtime.StreamMode;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.client.TokenCounter;
import com.athena.tool.pipeline.CircuitBreakerChannel;
import com.athena.tool.pipeline.CircuitBreakerDelta;
import com.athena.tool.pipeline.CircuitBreakerState;
import com.athena.tool.pipeline.ToolEffectLedgerSupport;
import com.athena.tool.pipeline.ToolExecutionOutcome;
import com.athena.tool.pipeline.ToolExecutionPipeline;
import com.athena.tool.pipeline.ToolInvocation;
import com.athena.tool.pipeline.ToolInvocationResolver;
import com.athena.tool.pipeline.ToolInvocationResult;
import com.athena.tool.pipeline.ToolNodeRuntime;
import com.athena.tool.pipeline.ToolResumeSupport;
import com.athena.tool.pipeline.ToolResumeSupport.ResolvedToolResume;
import com.athena.tool.pipeline.ToolResumeSupport.TerminalDecision;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public final class ConversationGraphFactory {

    private static final Logger log = LoggerFactory.getLogger(ConversationGraphFactory.class);

    public static final String FINAL_ANSWER_CHANNEL =
            BuiltInGraphIds.CONVERSATION_FINAL_ANSWER_CHANNEL;
    public static final String PLAN_CHANNEL = BuiltInGraphIds.CONVERSATION_PLAN_CHANNEL;
    public static final String REQUEST_USER_INPUT_TOOL = "request_user_input";
    public static final String PROPOSE_PLAN_TOOL = "propose_execution_plan";
    public static final String DISPATCH_SUBAGENTS_TOOL = "dispatch_subagents";

    // 集中收敛节点名、角色名与载荷键名，消除跨方法散落的魔法字面量
    private static final String NODE_INGEST_INPUT = "ingest_input";
    private static final String NODE_COMPACT_CONTEXT = "compact_context";
    private static final String NODE_LLM = "llm_node";
    private static final String NODE_TOOL_EXEC = "tool_exec";
    private static final String NODE_HUMAN_INPUT = "human_input";
    private static final String NODE_PLAN_REVIEW = "plan_review";
    private static final String NODE_DISPATCH_SUBAGENT = "dispatch_subagent";

    private static final String ROLE_USER = "user";
    private static final String ROLE_ASSISTANT = "assistant";
    private static final String ROLE_TOOL = "tool";

    private static final String KEY_CALL_ID = "call_id";
    private static final String KEY_NAME = "name";
    private static final String KEY_ARGUMENTS_JSON = "arguments_json";
    private static final String KEY_TOOL_CALL_SEQ = "tool_call_seq";
    private static final String KEY_RESULT_SEQ = "result_seq";
    private static final String KEY_PROTOCOL_TOOL_CALL_ID = "protocol_tool_call_id";

    // 前缀与截断长度共同保证中断票据 ID 维持 28 字符定长（9+19 / 7+21），与既有持久化契约兼容
    private static final String PLAN_INTERRUPT_PREFIX = "tkt_plan_";
    private static final int PLAN_INTERRUPT_HASH_LENGTH = 19;
    private static final String USER_INPUT_INTERRUPT_PREFIX = "tkt_in_";
    private static final int USER_INPUT_INTERRUPT_HASH_LENGTH = 21;

    private static final int MIN_RECURSION_LIMIT = 4;

    private static final String STATIC_TEMPLATE_ID = "conversation_graph_static_template";
    private static final ContextProjector PROJECTOR = new ContextProjector();
    private static final TokenCounter TOKEN_COUNTER = new TokenCounter();
    private static final CompiledGraph STATIC_GRAPH_WITH_SUBAGENT = compileStaticTemplate(true);
    private static final CompiledGraph STATIC_GRAPH_WITHOUT_SUBAGENT = compileStaticTemplate(false);
    private static final String EMPTY_JSON_OBJECT = "{}";
    private static final String EMPTY_JSON_ARRAY = "[]";
    private static final Map<String, Object> SESSION_OWNER_ROUTING =
            Map.of("mode", "SESSION_OWNER");
    private static final Map<String, Object> PLAN_REVIEW_EDITABLE_SCHEMA =
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "plan",
                            Map.of(
                                    "type", "array",
                                    "description", "可增删改与排序的执行步骤列表")));

    public record LlmTurnResponse(
            String content,
            String reasoningContent,
            List<LlmToolCall> toolCalls,
            LlmUsage usage,
            Long ttftMs) {

        public LlmTurnResponse(
                String content, List<LlmToolCall> toolCalls, LlmUsage usage, Long ttftMs) {
            this(content, null, toolCalls, usage, ttftMs);
        }

        public LlmTurnResponse {
            content = content == null ? "" : content;
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        }
    }

    public interface LlmTurnPort {
        LlmTurnResponse invoke(List<LlmMessage> messages, NodeContext context);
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
            ToolInvocationResolver toolInvocationResolver,
            ToolExecutionPipeline toolExecutionPipeline,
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
                ToolInvocationResolver toolInvocationResolver,
                ToolExecutionPipeline toolExecutionPipeline,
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
                    toolInvocationResolver,
                    toolExecutionPipeline,
                    subgraphs,
                    null,
                    null,
                    1,
                    null);
        }

        public Config {
            Objects.requireNonNull(graphVersionId, "graphVersionId");
            Objects.requireNonNull(llmPort, "llmPort");
            compactionPolicy =
                    compactionPolicy == null ? CompactionPolicy.defaults() : compactionPolicy;
            summarizer = summarizer == null ? EpisodeSummarizer.DETERMINISTIC : summarizer;
            policy = policy == null ? CapabilityPolicy.defaults() : policy;
            recursionLimit = Math.max(MIN_RECURSION_LIMIT, recursionLimit);
            subgraphs = subgraphs == null ? Map.of() : Map.copyOf(subgraphs);
            maxEmptyRetries = Math.max(0, maxEmptyRetries);
        }
    }

    // 统一封装单个工具/交互节点所需的调用上下文，消除各节点重复解包
    private record ToolCallTask(LlmToolCall call, int seq, long resultSeq) {}

    private ConversationGraphFactory() {}

    /**
     * 获取包含动态子代理派发节点的静态会话图实例。
     *
     * @param graphVersionId 图版本标识
     * @param policy 根级能力策略
     * @param recursionLimit 最大递归步数上限
     * @return 绑定指定版本、策略与递归限制的编译图
     */
    public static CompiledGraph staticGraphWithSubagent(
            String graphVersionId, CapabilityPolicy policy, int recursionLimit) {
        return instantiateStaticGraph(
                STATIC_GRAPH_WITH_SUBAGENT, graphVersionId, policy, recursionLimit);
    }

    /**
     * 获取不含动态子代理派发节点的静态会话图实例。
     *
     * @param graphVersionId 图版本标识
     * @param policy 根级能力策略
     * @param recursionLimit 最大递归步数上限
     * @return 绑定指定版本、策略与递归限制的编译图
     */
    public static CompiledGraph staticGraphWithoutSubagent(
            String graphVersionId, CapabilityPolicy policy, int recursionLimit) {
        return instantiateStaticGraph(
                STATIC_GRAPH_WITHOUT_SUBAGENT, graphVersionId, policy, recursionLimit);
    }

    private static CompiledGraph instantiateStaticGraph(
            CompiledGraph template,
            String graphVersionId,
            CapabilityPolicy policy,
            int recursionLimit) {
        return new CompiledGraph(
                graphVersionId,
                template.entryNode(),
                template.nodes(),
                template.channels(),
                template.edges(),
                policy,
                Math.max(MIN_RECURSION_LIMIT, recursionLimit),
                template.irSha256(),
                template.nodeDescriptors(),
                template.edgeDescriptors());
    }

    public static CompiledGraph build(Config config) {
        boolean hasSubagent = config.subagentResolver() != null;
        CompiledGraph template =
                hasSubagent ? STATIC_GRAPH_WITH_SUBAGENT : STATIC_GRAPH_WITHOUT_SUBAGENT;
        Map<String, NodeDefinition> nodes = new LinkedHashMap<>(template.nodes());
        nodes.put(
                NODE_COMPACT_CONTEXT,
                new ActionNodeDefinition(
                        NODE_COMPACT_CONTEXT,
                        (state, ctx) -> runCompactContext(resolveConfig(ctx, config), state, ctx),
                        Set.of(),
                        CapabilityPolicy.defaults()));
        nodes.put(
                NODE_LLM,
                new ActionNodeDefinition(
                        NODE_LLM,
                        (state, ctx) ->
                                runLlmNode(resolveConfig(ctx, config), PROJECTOR, state, ctx),
                        Set.of(),
                        CapabilityPolicy.defaults()));
        nodes.put(
                NODE_TOOL_EXEC,
                new ActionNodeDefinition(
                        NODE_TOOL_EXEC,
                        (state, ctx) -> runSingleToolExec(resolveConfig(ctx, config), state, ctx),
                        Set.of(),
                        CapabilityPolicy.defaults()));
        if (hasSubagent) {
            nodes.put(
                    NODE_DISPATCH_SUBAGENT,
                    new DynamicSubgraphNodeDefinition(
                            NODE_DISPATCH_SUBAGENT,
                            (parentState, ctx) ->
                                    resolveSubagent(resolveConfig(ctx, config), parentState, ctx),
                            ConversationGraphFactory::mapDynamicSubagentOutput,
                            Set.of(),
                            config.policy()));
        }
        return new CompiledGraph(
                config.graphVersionId(),
                template.entryNode(),
                nodes,
                template.channels(),
                template.edges(),
                config.policy(),
                config.recursionLimit(),
                template.irSha256(),
                template.nodeDescriptors(),
                template.edgeDescriptors());
    }

    private static CompiledGraph compileStaticTemplate(boolean withSubagent) {
        StateGraphBuilder builder =
                new StateGraphBuilder()
                        .channel(CanonicalHistoryChannel.create())
                        .channel(
                                LastValueChannel.of(
                                        ContextCompactionNode.WORKING_CONTEXT_CHANNEL,
                                        WorkingContextView.class,
                                        WorkingContextView.empty()))
                        .channel(CircuitBreakerChannel.create())
                        .channel(LastValueChannel.of(FINAL_ANSWER_CHANNEL, String.class, ""))
                        .channel(LastValueChannel.of(PLAN_CHANNEL, List.class, List.of()))
                        .defaultPolicy(CapabilityPolicy.defaults())
                        .recursionLimit(MIN_RECURSION_LIMIT)
                        .addNode(NODE_INGEST_INPUT, ConversationGraphFactory::runIngestInput)
                        .addNode(
                                NODE_COMPACT_CONTEXT,
                                (state, ctx) ->
                                        runCompactContext(resolveConfig(ctx, null), state, ctx))
                        .addNode(
                                NODE_LLM,
                                (state, ctx) ->
                                        runLlmNode(resolveConfig(ctx, null), PROJECTOR, state, ctx))
                        .addNode(
                                NODE_TOOL_EXEC,
                                (state, ctx) ->
                                        runSingleToolExec(resolveConfig(ctx, null), state, ctx))
                        .addNode(NODE_HUMAN_INPUT, ConversationGraphFactory::runHumanInputNode)
                        .addNode(NODE_PLAN_REVIEW, ConversationGraphFactory::runPlanReviewNode)
                        .addEdge(NODE_INGEST_INPUT, NODE_COMPACT_CONTEXT)
                        .addEdge(NODE_COMPACT_CONTEXT, NODE_LLM)
                        .addEdge(NODE_TOOL_EXEC, NODE_COMPACT_CONTEXT)
                        .addEdge(NODE_HUMAN_INPUT, NODE_COMPACT_CONTEXT)
                        .addEdge(NODE_PLAN_REVIEW, NODE_COMPACT_CONTEXT)
                        .entryPoint(NODE_INGEST_INPUT);

        if (withSubagent) {
            builder.addDynamicSubgraphNode(
                    NODE_DISPATCH_SUBAGENT,
                    (parentState, ctx) ->
                            resolveSubagent(resolveConfig(ctx, null), parentState, ctx),
                    ConversationGraphFactory::mapDynamicSubagentOutput,
                    Set.of(),
                    CapabilityPolicy.defaults());
            builder.addEdge(NODE_DISPATCH_SUBAGENT, NODE_COMPACT_CONTEXT);
        }

        Set<String> llmTargets = new LinkedHashSet<>();
        llmTargets.add(NODE_TOOL_EXEC);
        llmTargets.add(NODE_HUMAN_INPUT);
        llmTargets.add(NODE_PLAN_REVIEW);
        llmTargets.add(GraphConstants.END);
        if (withSubagent) {
            llmTargets.add(NODE_DISPATCH_SUBAGENT);
        }
        // 有工具调用时 runLlmNode 直接返回 SendBatch 派发到 llmTargets 中对应节点；
        // 无工具调用时返回 StateUpdate，由条件边路由至 END 结束当前轮次。
        builder.addConditionalEdge(NODE_LLM, state -> List.of(GraphConstants.END), llmTargets);
        return builder.compile(STATIC_TEMPLATE_ID + (withSubagent ? "_sub" : "_leaf"));
    }

    private static Config resolveConfig(@Nullable NodeContext ctx, @Nullable Config fallback) {
        if (ctx != null) {
            Config ext = ctx.extension(Config.class).orElse(null);
            if (ext != null) {
                return ext;
            }
        }
        if (fallback != null) {
            return fallback;
        }
        throw new IllegalStateException("ConversationGraphFactory.Config 未注入到 nodeExtensions");
    }

    private static NodeOutcome runCompactContext(
            Config config, NodeStateView state, NodeContext ctx) {
        return new ContextCompactionNode(
                        config.compactionPolicy(),
                        TOKEN_COUNTER,
                        PROJECTOR,
                        ctx.artifactStore(),
                        config.summarizer(),
                        config.systemPrompt(),
                        config.frozenReference())
                .execute(state, ctx);
    }

    private static ResolvedSubgraph resolveSubagent(
            Config config, NodeStateView parentState, NodeContext ctx) {
        SubgraphResolver resolver = config.subagentResolver();
        if (resolver == null) {
            return ResolvedSubgraph.notFound();
        }
        return resolver.resolve(parentState, ctx);
    }

    private static NodeOutcome runIngestInput(NodeStateView state, NodeContext ctx) {
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(CircuitBreakerChannel.DEFAULT_NAME, CircuitBreakerDelta.reset());

        // 使用卫语句提前返回，将三层嵌套展平为线性控制流
        Map<String, Object> input = state.inputPayload();
        if (input == null || input.isEmpty()) {
            return StateUpdate.of(updates);
        }
        if (!(input.get("user_text") instanceof String userText) || userText.isBlank()) {
            return StateUpdate.of(updates);
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        if (input.get("metadata") instanceof Map<?, ?> rawMetadata) {
            rawMetadata.forEach((key, value) -> metadata.put(String.valueOf(key), value));
        }
        if (input.get("parts") instanceof List<?> parts) {
            metadata.put("parts", parts);
        }

        long nextSeq = nextSeq(readHistory(state));
        CanonicalHistoryEntry userEntry =
                new CanonicalHistoryEntry(nextSeq, ROLE_USER, userText, null, null, null, metadata);
        updates.put(CanonicalHistoryChannel.DEFAULT_NAME, List.of(userEntry));
        return StateUpdate.of(updates);
    }

    private static NodeOutcome runLlmNode(
            Config config, ContextProjector projector, NodeStateView state, NodeContext ctx) {
        List<CanonicalHistoryEntry> history = readHistory(state);
        WorkingContextView workingContext =
                state.get(ContextCompactionNode.WORKING_CONTEXT_CHANNEL)
                                instanceof WorkingContextView existing
                        ? existing
                        : WorkingContextView.empty();
        List<LlmMessage> messages =
                projector.project(
                        config.systemPrompt(), config.frozenReference(), workingContext, history);

        LlmTurnResponse response = invokeLlmWithEmptyRetry(config, messages, ctx);
        recordLlmUsage(ctx, response);

        long assistantSeq = nextSeq(history);
        CanonicalHistoryEntry assistantEntry = buildAssistantHistoryEntry(assistantSeq, response);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(CanonicalHistoryChannel.DEFAULT_NAME, List.of(assistantEntry));

        if (response.toolCalls().isEmpty()) {
            updates.put(FINAL_ANSWER_CHANNEL, response.content());
            return StateUpdate.of(updates);
        }

        List<Send> sends = buildToolSends(config, response.toolCalls(), assistantSeq);
        return new SendBatch(sends, updates);
    }

    private static CanonicalHistoryEntry buildAssistantHistoryEntry(
            long assistantSeq, LlmTurnResponse response) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (!response.toolCalls().isEmpty()) {
            metadata.put("tool_calls", encodeToolCalls(response.toolCalls()));
        }
        if (response.reasoningContent() != null && !response.reasoningContent().isBlank()) {
            metadata.put("reasoning_content", response.reasoningContent());
        }
        return new CanonicalHistoryEntry(
                assistantSeq, ROLE_ASSISTANT, response.content(), null, null, null, metadata);
    }

    private static LlmTurnResponse invokeLlmWithEmptyRetry(
            Config config, List<LlmMessage> messages, NodeContext ctx) {
        int maxAttempts = config.maxEmptyRetries() + 1;
        LlmTurnResponse lastResponse = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            ctx.checkCancelled();
            LlmTurnResponse response = config.llmPort().invoke(messages, ctx);
            lastResponse = response;
            if (!response.toolCalls().isEmpty() || !response.content().isBlank()) {
                return response;
            }
        }
        return lastResponse == null
                ? new LlmTurnResponse("", null, List.of(), null, null)
                : lastResponse;
    }

    private static List<Send> buildToolSends(
            Config config, List<LlmToolCall> toolCalls, long assistantSeq) {
        List<Send> sends = new ArrayList<>(toolCalls.size());
        for (int index = 0; index < toolCalls.size(); index++) {
            LlmToolCall call = toolCalls.get(index);
            long resultSeq = assistantSeq + 1L + index;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put(KEY_CALL_ID, Objects.requireNonNullElse(call.id(), ""));
            payload.put(KEY_NAME, Objects.requireNonNullElse(call.name(), ""));
            payload.put(
                    KEY_ARGUMENTS_JSON,
                    Objects.requireNonNullElse(call.argumentsJson(), EMPTY_JSON_OBJECT));
            payload.put(KEY_TOOL_CALL_SEQ, index);
            payload.put(KEY_RESULT_SEQ, resultSeq);

            String targetNode = routeToolTarget(config, call.name());
            sends.add(new Send(targetNode, payload));
        }
        return sends;
    }

    // Checkstyle 10.26.1 解析器不支持常量 case 后接 when 守卫，因此将守卫放在分支体内
    private static String routeToolTarget(Config config, String toolName) {
        return switch (toolName) {
            case REQUEST_USER_INPUT_TOOL -> NODE_HUMAN_INPUT;
            case PROPOSE_PLAN_TOOL -> NODE_PLAN_REVIEW;
            case DISPATCH_SUBAGENTS_TOOL ->
                    config.subagentResolver() != null ? NODE_DISPATCH_SUBAGENT : NODE_TOOL_EXEC;
            case null, default -> NODE_TOOL_EXEC;
        };
    }

    private static NodeOutcome runSingleToolExec(
            Config config, NodeStateView state, NodeContext ctx) {
        Optional<ToolCallTask> taskOpt = parseToolCallTask(state);
        if (taskOpt.isEmpty()
                || config.toolInvocationResolver() == null
                || config.toolExecutionPipeline() == null) {
            return StateUpdate.empty();
        }
        ToolCallTask task = taskOpt.get();
        LlmToolCall call = task.call();

        CircuitBreakerState circuitBreakerState =
                state.get(CircuitBreakerChannel.DEFAULT_NAME)
                                instanceof CircuitBreakerState existing
                        ? existing
                        : CircuitBreakerState.empty();

        ToolInvocation resolved =
                config.toolInvocationResolver()
                        .resolve(
                                new ToolNodeRuntime.ToolCallInput(
                                        call.id(), call.name(), call.argumentsJson(), task.seq()),
                                ctx);
        ResolvedToolResume resume =
                ToolResumeSupport.resolve(resolved, ctx, task.seq(), call.name(), call.id());
        if (resume.terminalDecision() != TerminalDecision.NONE) {
            return handleTerminalToolDecision(ctx, task, resume.terminalDecision());
        }

        ToolInvocation invocation =
                resume.invocation().withCircuitBreakerState(circuitBreakerState);
        ToolExecutionOutcome outcome = config.toolExecutionPipeline().execute(invocation);
        return switch (outcome) {
            case ToolExecutionOutcome.Interrupted interrupted ->
                    new InterruptSignal(List.of(interrupted.interruptSpec()), Map.of());
            case ToolExecutionOutcome.Completed completed -> {
                ToolInvocationResult result = completed.result();
                recordResolvedApprovalAuditIfApplicable(
                        ctx, invocation, resume.effectiveResumeRaw(), result);
                emitToolCompleted(ctx, call, result);

                CanonicalHistoryEntry toolEntry =
                        new CanonicalHistoryEntry(
                                task.resultSeq(),
                                ROLE_TOOL,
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
                yield StateUpdate.of(writes);
            }
        };
    }

    private static NodeOutcome handleTerminalToolDecision(
            NodeContext ctx, ToolCallTask task, TerminalDecision decision) {
        LlmToolCall call = task.call();
        // 保持既有审计行为：拒绝与过期均写入审批拒绝审计记录
        recordRejectedAudit(ctx, call, task.seq());
        return switch (decision) {
            case REJECTED ->
                    buildToolHistoryUpdate(
                            task,
                            "工具调用已被审批拒绝: " + call.name(),
                            Map.of("success", false, "rejected", true));
            case EXPIRED ->
                    buildToolHistoryUpdate(
                            task,
                            "工具调用审批已超时过期: " + call.name(),
                            Map.of("success", false, "expired", true));
            case NONE -> StateUpdate.empty();
        };
    }

    private static NodeOutcome runHumanInputNode(NodeStateView state, NodeContext ctx) {
        Optional<ToolCallTask> taskOpt = parseToolCallTask(state);
        if (taskOpt.isEmpty()) {
            return StateUpdate.empty();
        }
        ToolCallTask task = taskOpt.get();
        String interruptId =
                buildInterruptId(
                        ctx,
                        USER_INPUT_INTERRUPT_PREFIX,
                        USER_INPUT_INTERRUPT_HASH_LENGTH,
                        task.seq(),
                        task.call().id());

        Object resumeRaw = findResumePayload(ctx, interruptId, task.call().id());
        if (resumeRaw == null) {
            return buildHumanInputInterrupt(interruptId, task);
        }
        if (ToolResumeSupport.isExpiredDecision(resumeRaw)) {
            return buildToolHistoryUpdate(
                    task,
                    "用户输入等待已超时过期。",
                    Map.of("success", false, "expired", true, "interaction", true));
        }

        return buildToolHistoryUpdate(
                task, extractAnswerText(resumeRaw), Map.of("success", true, "interaction", true));
    }

    private static InterruptSignal buildHumanInputInterrupt(String interruptId, ToolCallTask task) {
        LlmToolCall call = task.call();
        Map<String, Object> args = parseJsonObject(call.argumentsJson());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("question", args.getOrDefault("question", ""));
        payload.put("options", args.getOrDefault("options", List.of()));
        payload.put("allow_multiple", Boolean.TRUE.equals(args.get("allow_multiple")));
        payload.put(KEY_PROTOCOL_TOOL_CALL_ID, call.id());
        payload.put("tool_kind", "builtin");
        payload.put("ordinal", task.seq());
        InterruptSpec spec =
                new InterruptSpec(
                        interruptId,
                        InterruptType.USER_INPUT,
                        payload,
                        Map.of(),
                        SESSION_OWNER_ROUTING);
        return new InterruptSignal(List.of(spec), Map.of());
    }

    private static NodeOutcome runPlanReviewNode(NodeStateView state, NodeContext ctx) {
        Optional<ToolCallTask> taskOpt = parseToolCallTask(state);
        if (taskOpt.isEmpty()) {
            return StateUpdate.empty();
        }
        ToolCallTask task = taskOpt.get();
        String interruptId =
                buildInterruptId(
                        ctx,
                        PLAN_INTERRUPT_PREFIX,
                        PLAN_INTERRUPT_HASH_LENGTH,
                        task.seq(),
                        task.call().id());

        Object resumeRaw = findResumePayload(ctx, interruptId, task.call().id());
        if (resumeRaw == null) {
            return buildPlanReviewInterrupt(interruptId, task);
        }
        if (ToolResumeSupport.isExpiredDecision(resumeRaw)) {
            return buildToolHistoryUpdate(
                    task,
                    "执行计划审阅已超时过期。",
                    Map.of("success", false, "expired", true, "plan_review", true));
        }
        // 复用 ToolResumeSupport.isRejectedDecision，移除类内重复实现
        if (ToolResumeSupport.isRejectedDecision(resumeRaw)) {
            return buildToolHistoryUpdate(
                    task,
                    formatPlanRejectionMessage(resumeRaw),
                    Map.of("success", false, "rejected", true, "plan_review", true));
        }

        List<?> revisedPlan =
                extractRevisedPlan(resumeRaw, parseJsonObject(task.call().argumentsJson()));
        String planJson = serializePlanJson(revisedPlan);
        CanonicalHistoryEntry entry =
                new CanonicalHistoryEntry(
                        task.resultSeq(),
                        ROLE_TOOL,
                        "执行计划已确认: " + planJson,
                        task.call().id(),
                        task.call().name(),
                        null,
                        Map.of("success", true, "plan_review", true));
        return StateUpdate.of(
                Map.of(
                        CanonicalHistoryChannel.DEFAULT_NAME,
                        List.of(entry),
                        PLAN_CHANNEL,
                        revisedPlan));
    }

    private static InterruptSignal buildPlanReviewInterrupt(String interruptId, ToolCallTask task) {
        LlmToolCall call = task.call();
        Map<String, Object> args = parseJsonObject(call.argumentsJson());
        Object steps = args.getOrDefault("plan", args.getOrDefault("steps", List.of()));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", args.getOrDefault("title", "执行计划审阅"));
        payload.put("plan", steps);
        payload.put(KEY_PROTOCOL_TOOL_CALL_ID, call.id());
        payload.put("ordinal", task.seq());
        InterruptSpec spec =
                new InterruptSpec(
                        interruptId,
                        InterruptType.PLAN_REVIEW,
                        payload,
                        PLAN_REVIEW_EDITABLE_SCHEMA,
                        SESSION_OWNER_ROUTING);
        return new InterruptSignal(List.of(spec), Map.of());
    }

    private static String formatPlanRejectionMessage(Object resumeRaw) {
        String comment =
                resumeRaw instanceof Map<?, ?> map && map.get("comment") instanceof String text
                        ? text
                        : "";
        return comment.isBlank() ? "执行计划已被驳回，请重新规划。" : "执行计划已被驳回: " + comment;
    }

    private static String serializePlanJson(List<?> revisedPlan) {
        try {
            return JacksonConfig.sharedJsonMapper().writeValueAsString(revisedPlan);
        } catch (JsonProcessingException ex) {
            log.warn("执行计划序列化失败，降级为空数组", ex);
            return EMPTY_JSON_ARRAY;
        }
    }

    private static List<?> extractRevisedPlan(Object resumeRaw, Map<String, Object> fallbackArgs) {
        if (resumeRaw instanceof Map<?, ?> map) {
            if (map.get("plan") instanceof List<?> plan) {
                return plan;
            }
            if (map.get("edited_arguments") instanceof Map<?, ?> edited
                    && edited.get("plan") instanceof List<?> plan) {
                return plan;
            }
        }
        Object fallback =
                fallbackArgs.getOrDefault("plan", fallbackArgs.getOrDefault("steps", List.of()));
        return fallback instanceof List<?> list ? list : List.of();
    }

    private static Object findResumePayload(NodeContext ctx, String interruptId, String callId) {
        Object resumeRaw = ctx.resumePayloadFor(interruptId);
        if (resumeRaw == null && callId != null && !callId.isBlank()) {
            resumeRaw = ctx.resumePayloadFor(callId);
        }
        return resumeRaw;
    }

    private static String buildInterruptId(
            NodeContext ctx, String prefix, int hashLength, int seq, String callId) {
        String contextSeed =
                ctx == null ? "" : ctx.threadId() + "|" + ctx.checkpointNs() + "|" + ctx.taskId();
        String seed = contextSeed + "|" + seq + "|" + Objects.requireNonNullElse(callId, "");
        return prefix + Hashes.sha256Hex(seed).substring(0, hashLength);
    }

    private static StateUpdate buildToolHistoryUpdate(
            ToolCallTask task, String content, Map<String, Object> metadata) {
        CanonicalHistoryEntry entry =
                new CanonicalHistoryEntry(
                        task.resultSeq(),
                        ROLE_TOOL,
                        content,
                        task.call().id(),
                        task.call().name(),
                        null,
                        metadata);
        return StateUpdate.of(Map.of(CanonicalHistoryChannel.DEFAULT_NAME, List.of(entry)));
    }

    private static void recordResolvedApprovalAuditIfApplicable(
            NodeContext ctx,
            ToolInvocation invocation,
            Object resumeRaw,
            ToolInvocationResult result) {
        // ToolAuditRecorder 已在身份参数重绑定完成后写入包含 ticket_id 与真实 approved_arguments 的审计记录，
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
        String ticketId = map.get("ticket_id") instanceof String value ? value : null;
        if (ticketId == null || ticketId.isBlank()) {
            return;
        }
        collector.recordToolAudit(
                new ToolAuditRecord(
                        Ids.newId("aud"),
                        ctx.checkpointNs(),
                        invocation.toolId() == null
                                ? invocation.functionName()
                                : invocation.toolId(),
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
        long resultSeq =
                longValue(
                        parentState.inputPayload(),
                        KEY_RESULT_SEQ,
                        nextSeq(readHistory(parentState)));
        String callId = call == null ? "" : call.id();
        String callName = call == null ? DISPATCH_SUBAGENTS_TOOL : call.name();

        String errorCode = childState.get("error_code") instanceof String value ? value : null;
        String finalAnswer =
                childState.get(FINAL_ANSWER_CHANNEL) instanceof String value ? value : "";
        boolean success = errorCode == null || errorCode.isBlank();
        String content = success ? finalAnswer : "子智能体执行失败: " + errorCode;

        CanonicalHistoryEntry entry =
                new CanonicalHistoryEntry(
                        resultSeq,
                        ROLE_TOOL,
                        content,
                        callId,
                        callName,
                        null,
                        Map.of("success", success, "subagent", true));
        return Map.of(CanonicalHistoryChannel.DEFAULT_NAME, List.of(entry));
    }

    private static String extractAnswerText(Object resumeRaw) {
        return switch (resumeRaw) {
            case String text -> text;
            case Map<?, ?> map when map.get("answer") instanceof String answer -> answer;
            case Map<?, ?> map when map.get("text") instanceof String text -> text;
            case null, default -> String.valueOf(resumeRaw);
        };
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
        ctx.streamSink()
                .emit(
                        StreamMode.UPDATES,
                        "tool_completed",
                        ctx.checkpointNs(),
                        ctx.superstep(),
                        NODE_TOOL_EXEC,
                        Map.of(
                                KEY_CALL_ID,
                                Objects.requireNonNullElse(call.id(), ""),
                                "tool_name",
                                Objects.requireNonNullElse(call.name(), ""),
                                "success",
                                result.success()));
    }

    private static void recordLlmUsage(NodeContext ctx, LlmTurnResponse response) {
        StepTelemetryCollector collector = ctx.telemetryCollector();
        if (collector == null) {
            return;
        }
        LlmUsage usage = response.usage();
        if (usage != null) {
            int cachedTokens = usage.cachedInputTokens() == null ? 0 : usage.cachedInputTokens();
            collector.recordLlmUsage(
                    ctx.telemetryTaskKey(),
                    response.ttftMs(),
                    usage.inputTokens(),
                    cachedTokens,
                    usage.outputTokens());
        }
        if (response.reasoningContent() != null && !response.reasoningContent().isBlank()) {
            collector.recordReasoning(ctx.telemetryTaskKey(), response.reasoningContent());
        }
    }

    private static Optional<ToolCallTask> parseToolCallTask(NodeStateView state) {
        Map<String, Object> payload = state.inputPayload();
        LlmToolCall call = parseSingleCall(payload);
        if (call == null) {
            return Optional.empty();
        }
        int seq = intValue(payload, KEY_TOOL_CALL_SEQ, 0);
        long resultSeq = longValue(payload, KEY_RESULT_SEQ, nextSeq(readHistory(state)));
        return Optional.of(new ToolCallTask(call, seq, resultSeq));
    }

    private static LlmToolCall parseSingleCall(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return null;
        }
        String id = payload.get(KEY_CALL_ID) instanceof String value ? value : "";
        String name = payload.get(KEY_NAME) instanceof String value ? value : "";
        String args =
                payload.get(KEY_ARGUMENTS_JSON) instanceof String value ? value : EMPTY_JSON_OBJECT;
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
        } catch (JsonProcessingException ex) {
            log.warn("工具参数 JSON 解析失败，降级为空对象", ex);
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
        if (map == null || !(map.get(key) instanceof Number number)) {
            return fallback;
        }
        return number.intValue();
    }

    private static long longValue(Map<String, Object> map, String key, long fallback) {
        if (map == null || !(map.get(key) instanceof Number number)) {
            return fallback;
        }
        return number.longValue();
    }

    // 与 buildToolSends 保持一致的空值兜底，避免 Map.of 在字段为 null 时抛出 NPE
    private static List<Map<String, Object>> encodeToolCalls(List<LlmToolCall> toolCalls) {
        return toolCalls.stream()
                .map(toolCall ->
                        Map.<String, Object>of(
                                "id", Objects.requireNonNullElse(toolCall.id(), ""),
                                "type", "function",
                                "function",
                                        Map.of(
                                                "name",
                                                        Objects.requireNonNullElse(
                                                                toolCall.name(), ""),
                                                "arguments",
                                                        Objects.requireNonNullElse(
                                                                toolCall.argumentsJson(),
                                                                EMPTY_JSON_OBJECT))))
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
