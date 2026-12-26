package com.athena.run.graph;

import com.athena.common.BuiltinToolIds;
import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.mapper.ToolEffectLedgerMapper;
import com.athena.graph.context.CompactionPolicy;
import com.athena.graph.context.EpisodeSummarizer;
import com.athena.graph.context.LlmEpisodeSummarizer;
import com.athena.graph.core.CapabilityPolicy;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.ResolvedSubgraph;
import com.athena.graph.core.SubgraphResolver;
import com.athena.graph.middleware.tool.ToolEffectLedgerSupport;
import com.athena.graph.middleware.tool.ToolInterceptorChain;
import com.athena.graph.nodes.NodeExecutionServices;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.GraphVersionResolver;
import com.athena.graph.runtime.StreamMode;
import com.athena.graph.scheduler.GraphRunRuntimeFactory;
import com.athena.graph.store.GraphStore;
import com.athena.graph.store.StoreAccessContext;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.athena.systemprompt.service.SystemPromptService;
import com.athena.graph.topology.ConversationGraphFactory;
import com.athena.graph.topology.ConversationGraphFactory.LlmTurnPort;
import com.athena.graph.topology.ConversationGraphFactory.LlmTurnResponse;
import com.athena.graph.topology.ConversationGraphFactory.ToolCallResolver;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolChoice;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.graph.GraphContextLoader.LoadedPromptContext;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.service.SubagentService;
import com.athena.tool.runtime.McpIdentityArgumentBinder;
import com.athena.tool.runtime.ToolArgumentsValidator;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class AthenaGraphRunRuntimeFactory implements GraphRunRuntimeFactory {

        public static final String CONVERSATION_GRAPH_VERSION_ID = "gv_athena_conversation_v1";
        public static final String OPT_EXECUTION_OPTIONS = "execution_options";
        public static final String OPT_SUPPRESS_REALTIME = "suppress_realtime";

        private final ModelProfileService modelProfileService;
        private final LlmClient llmClient;
        private final ToolExecutionBridge toolBridge;
        private final McpIdentityArgumentBinder identityBinder;
        private final ToolArgumentsValidator argumentsValidator;
        private final GraphArtifactStore artifactStore;
        private final ToolEffectLedgerMapper effectLedgerMapper;
        private final GraphContextLoader contextLoader;
        private final SubagentService subagentService;
        private final RunWorkerProperties workerProperties;
        private final StringRedisTemplate redisTemplate;
        private GraphVersionResolver graphVersionResolver;
        private SandboxExecutionClient sandboxClient;
        private SystemPromptService systemPromptService;
        private SystemPromptVersionMapper systemPromptVersionMapper;
        private GraphStore graphStore;

        @Autowired(required = false)
        public void setDeclarativeServices(
                        @Nullable GraphVersionResolver graphVersionResolver,
                        @Nullable SandboxExecutionClient sandboxClient,
                        @Nullable SystemPromptService systemPromptService,
                        @Nullable SystemPromptVersionMapper systemPromptVersionMapper,
                        @Nullable GraphStore graphStore) {
                this.graphVersionResolver = graphVersionResolver;
                this.sandboxClient = sandboxClient;
                this.systemPromptService = systemPromptService;
                this.systemPromptVersionMapper = systemPromptVersionMapper;
                this.graphStore = graphStore;
        }

        @Autowired
        public AthenaGraphRunRuntimeFactory(
                        ModelProfileService modelProfileService,
                        LlmClient llmClient,
                        ToolExecutionBridge toolBridge,
                        @Nullable McpIdentityArgumentBinder identityBinder,
                        @Nullable ToolArgumentsValidator argumentsValidator,
                        @Nullable GraphArtifactStore artifactStore,
                        @Nullable ToolEffectLedgerMapper effectLedgerMapper,
                        GraphContextLoader contextLoader,
                        @Nullable SubagentService subagentService,
                        @Nullable RunWorkerProperties workerProperties,
                        @Nullable StringRedisTemplate redisTemplate) {
                this.modelProfileService = modelProfileService;
                this.llmClient = llmClient;
                this.toolBridge = toolBridge;
                this.identityBinder = identityBinder;
                this.argumentsValidator = argumentsValidator;
                this.artifactStore = artifactStore;
                this.effectLedgerMapper = effectLedgerMapper;
                this.contextLoader = contextLoader;
                this.subagentService = subagentService;
                this.workerProperties = workerProperties != null ? workerProperties : RunWorkerProperties.defaults();
                this.redisTemplate = redisTemplate;
        }

        @Override
        public ResolvedExecution resolve(GraphRunEntity run, Map<String, Object> runtimeOptions) {
                RunExecutionOptions execOptions = runtimeOptions != null
                                && runtimeOptions.get(OPT_EXECUTION_OPTIONS) instanceof RunExecutionOptions opt
                                                ? opt
                                                : RunExecutionOptions.DEFAULT;
                boolean suppressRealtime = runtimeOptions != null
                                && Boolean.TRUE.equals(runtimeOptions.get(OPT_SUPPRESS_REALTIME));

                long epoch = run.getExecutionEpoch() == null ? 1L : run.getExecutionEpoch();
                GraphStreamSink streamSink = new RedisGraphStreamSink(
                                run.getId(), run.getBranchId(), epoch, redisTemplate, suppressRealtime);

                Optional<ResolvedExecution> declarative = resolveDeclarativeExecution(
                                run, execOptions, streamSink, suppressRealtime);
                if (declarative.isPresent()) {
                        return declarative.get();
                }

                RuntimeModelProfile modelProfile = modelProfileService
                                .resolveRuntimeCredentials(run.getModelProfileId());
                LoadedPromptContext promptCtx = contextLoader.loadMainContext(run, execOptions.prompts());
                CapabilityPolicy mainPolicy = CapabilityPolicy.mainAgentDefault();
                ToolRunView mainRunView = GraphRunToolRunResolver.from(run, 0, Set.of(), mainPolicy);
                ToolOptions toolOptions = execOptions.tools() != null ? execOptions.tools() : ToolOptions.DEFAULT;
                List<LlmToolDefinition> mainTools = toolBridge.listToolsForRun(mainRunView, toolOptions);

                ToolEffectLedgerSupport effectLedger = effectLedgerMapper == null
                                ? null
                                : new ToolEffectLedgerSupport(effectLedgerMapper, artifactStore);
                AthenaToolInterceptorAdapter adapter = new AthenaToolInterceptorAdapter(
                                toolBridge, identityBinder, argumentsValidator, artifactStore);
                ToolInterceptorChain mainChain = adapter.buildChain(
                                mainRunView, toolOptions, (actor, inv) -> true, Set.of(), effectLedger);
                ToolCallResolver mainResolver = (call, seq, state, ctx) -> adapter.buildInvocation(mainRunView,
                                toolOptions, call, seq, ctx.effectivePolicy(), ctx);

                String cacheKey = "athena:thread:" + run.getThreadId();
                LlmTurnPort mainLlmPort = buildLlmPort(
                                run.getSessionId(), modelProfile, mainTools, execOptions, cacheKey, true);
                EpisodeSummarizer summarizer = new LlmEpisodeSummarizer(llmClient, modelProfile);
                SubgraphResolver subagentResolver = subagentService == null
                                ? null
                                : buildSubagentResolver(run, modelProfile, toolOptions, execOptions, adapter,
                                                effectLedger);

                int maxRounds = Math.max(4, workerProperties.subagentDefaultMaxLlmRequests() * 3 + 6);
                CompiledGraph graph = ConversationGraphFactory.build(
                                new ConversationGraphFactory.Config(
                                                CONVERSATION_GRAPH_VERSION_ID,
                                                promptCtx.systemPrompt(),
                                                promptCtx.frozenReference(),
                                                CompactionPolicy.defaults(),
                                                summarizer,
                                                mainPolicy,
                                                maxRounds,
                                                mainLlmPort,
                                                mainResolver,
                                                mainChain,
                                                Map.of(),
                                                subagentResolver,
                                                effectLedger,
                                                1,
                                                cacheKey));

                StoreAccessContext accessContext = run.getOwnerId() == null
                                ? null
                                : StoreAccessContext.user(run.getOwnerId(), "", Set.of(), Set.of());
                return new ResolvedExecution(
                                graph, streamSink, mainPolicy, accessContext, run.getSessionId(), suppressRealtime);
        }

        private Optional<ResolvedExecution> resolveDeclarativeExecution(
                        GraphRunEntity run,
                        RunExecutionOptions execOptions,
                        GraphStreamSink streamSink,
                        boolean suppressRealtime) {
                if (graphVersionResolver == null
                                || run.getGraphVersionId() == null
                                || CONVERSATION_GRAPH_VERSION_ID.equals(run.getGraphVersionId())) {
                        return Optional.empty();
                }
                Optional<CompiledGraph> declarative = graphVersionResolver.resolve(run.getGraphVersionId());
                if (declarative.isEmpty()) {
                        return Optional.empty();
                }
                CompiledGraph target = declarative.get();
                StoreAccessContext access = run.getOwnerId() == null
                                ? null
                                : StoreAccessContext.user(run.getOwnerId(), "", Set.of(), Set.of());
                ToolOptions toolOptions = execOptions.tools() != null ? execOptions.tools() : ToolOptions.DEFAULT;
                ToolRunView declRunView = GraphRunToolRunResolver.from(run, 0, Set.of(), target.defaultPolicy());
                ToolEffectLedgerSupport effectLedger = effectLedgerMapper == null
                                ? null
                                : new ToolEffectLedgerSupport(effectLedgerMapper, artifactStore);
                AthenaToolInterceptorAdapter adapter = new AthenaToolInterceptorAdapter(
                                toolBridge, identityBinder, argumentsValidator, artifactStore);
                ToolInterceptorChain declChain = adapter.buildChain(
                                declRunView, toolOptions, (actor, inv) -> true, Set.of(), effectLedger);
                NodeExecutionServices.ToolInvocationBuilder invBuilder = (call, seq, nodeCtx) ->
                                adapter.buildInvocation(declRunView, toolOptions, call, seq, nodeCtx.effectivePolicy(), nodeCtx);
                NodeExecutionServices services = new NodeExecutionServices(
                                run,
                                llmClient,
                                modelProfileService,
                                systemPromptService,
                                systemPromptVersionMapper,
                                toolBridge,
                                declChain,
                                invBuilder,
                                declRunView,
                                toolOptions,
                                artifactStore,
                                graphStore,
                                access,
                                sandboxClient,
                                graphVersionResolver::resolve);
                return Optional.of(new ResolvedExecution(
                                target,
                                streamSink,
                                target.defaultPolicy(),
                                access,
                                run.getSessionId(),
                                suppressRealtime,
                                services));
        }

        private SubgraphResolver buildSubagentResolver(
                        GraphRunEntity parentRun,
                        RuntimeModelProfile defaultProfile,
                        ToolOptions toolOptions,
                        RunExecutionOptions execOptions,
                        AthenaToolInterceptorAdapter adapter,
                        ToolEffectLedgerSupport effectLedger) {
                return (parentState, ctx) -> {
                        String argsJson = parentState.inputPayload().get("arguments_json") instanceof String s
                                        ? s
                                        : "{}";
                        Map<String, Object> args = parseArgs(argsJson);
                        String slug = args.get("subagent_slug") instanceof String s ? s.trim() : "";
                        String task = args.get("task") instanceof String s ? s.trim() : "";
                        if (slug.isEmpty() || task.isEmpty()) {
                                return ResolvedSubgraph.notFound();
                        }
                        Optional<SubagentEntity> subOpt = subagentService
                                        .listEnabledSubagentsForUser(parentRun.getOwnerId())
                                        .stream()
                                        .filter(s -> slug.equals(s.getSlug()) && toolOptions.allowsSubagent(s.getId()))
                                        .findFirst();
                        if (subOpt.isEmpty()) {
                                return ResolvedSubgraph.notFound();
                        }
                        SubagentEntity subagent = subOpt.get();
                        Set<String> allowedIds = subagent.getAllowedToolIds() == null
                                        ? Set.of()
                                        : Set.copyOf(subagent.getAllowedToolIds());
                        CapabilityPolicy subPolicy = CapabilityPolicy.subagentRestricted(
                                        allowedIds,
                                        BuiltinToolIds.SUBAGENT_DEFAULT_TOOL_IDS,
                                        SubagentModels.FORBIDDEN_TOOL_IDS);
                        ToolRunView subRunView = GraphRunToolRunResolver.from(parentRun, 1, allowedIds, subPolicy);
                        List<LlmToolDefinition> subTools = toolBridge.listToolsForRun(subRunView, toolOptions);
                        RuntimeModelProfile subProfile = resolveSubagentProfile(subagent, defaultProfile);
                        String subCacheKey = "athena:thread:" + parentRun.getThreadId() + ":sub:" + subagent.getSlug();
                        LlmTurnPort subLlmPort = buildLlmPort(
                                        parentRun.getSessionId(), subProfile, subTools, execOptions, subCacheKey,
                                        false);
                        ToolInterceptorChain subChain = adapter.buildChain(
                                        subRunView, toolOptions, (actor, inv) -> true, Set.of(), effectLedger);
                        ToolCallResolver subResolver = (call, seq, state, nodeCtx) -> adapter.buildInvocation(
                                        subRunView, toolOptions, call, seq, nodeCtx.effectivePolicy(), nodeCtx);
                        int maxRounds = subagent.getMaxLlmRequests() != null && subagent.getMaxLlmRequests() > 0
                                        ? subagent.getMaxLlmRequests()
                                        : workerProperties.subagentDefaultMaxLlmRequests();
                        CompiledGraph subGraph = ConversationGraphFactory.build(
                                        new ConversationGraphFactory.Config(
                                                        "subagent_" + subagent.getId(),
                                                        contextLoader.loadSubagentSystemPrompt(
                                                                        subagent.getSystemPrompt()),
                                                        "",
                                                        CompactionPolicy.defaults(),
                                                        new LlmEpisodeSummarizer(llmClient, subProfile),
                                                        subPolicy,
                                                        Math.max(4, maxRounds * 3 + 4),
                                                        subLlmPort,
                                                        subResolver,
                                                        subChain,
                                                        Map.of(),
                                                        null,
                                                        effectLedger,
                                                        1,
                                                        subCacheKey));
                        return new ResolvedSubgraph(subGraph, Map.of("user_text", task), subPolicy);
                };
        }

        private RuntimeModelProfile resolveSubagentProfile(
                        SubagentEntity subagent, RuntimeModelProfile fallback) {
                if (subagent.getModelProfileId() == null || subagent.getModelProfileId().isBlank()) {
                        return fallback;
                }
                try {
                        return modelProfileService.resolveRuntimeCredentials(subagent.getModelProfileId());
                } catch (Exception e) {
                        return fallback;
                }
        }

        private LlmTurnPort buildLlmPort(
                        String sessionId,
                        RuntimeModelProfile profile,
                        List<LlmToolDefinition> tools,
                        RunExecutionOptions options,
                        String promptCacheKey,
                        boolean emitDeltas) {
                return (messages, ctx) -> {
                        long startNs = System.nanoTime();
                        long[] ttftMs = { -1L };
                        LlmRequest request = LlmRequest.builder()
                                        .messages(messages)
                                        .tools(tools)
                                        .toolChoice(tools.isEmpty() ? LlmToolChoice.NONE : LlmToolChoice.AUTO)
                                        .maxTokens(options.model().maxTokens())
                                        .temperature(options.model().temperature())
                                        .topP(options.model().topP())
                                        .reasoningEffort(options.model().reasoningEffort())
                                        .promptCacheKey(promptCacheKey)
                                        .sessionId(sessionId)
                                        .build();
                        LlmStreamListener listener = emitDeltas
                                        ? new LlmStreamListener() {
                                                @Override
                                                public void onContentDelta(String delta) {
                                                        if (ttftMs[0] < 0L) {
                                                                ttftMs[0] = TimeUnit.NANOSECONDS
                                                                                .toMillis(System.nanoTime() - startNs);
                                                        }
                                                        ctx.streamSink().emit(
                                                                        StreamMode.MESSAGES,
                                                                        "text_delta",
                                                                        ctx.checkpointNs(),
                                                                        ctx.superstep(),
                                                                        "llm_node",
                                                                        Map.of("text", delta));
                                                }

                                                @Override
                                                public void onReasoningDelta(String delta) {
                                                        ctx.streamSink().emit(
                                                                        StreamMode.MESSAGES,
                                                                        "reasoning_delta",
                                                                        ctx.checkpointNs(),
                                                                        ctx.superstep(),
                                                                        "llm_node",
                                                                        Map.of("text", delta));
                                                }
                                        }
                                        : new LlmStreamListener() {
                                        };
                        ExecutionControl executionControl = new ExecutionControl() {
                                @Override
                                public boolean isCancelled() {
                                        return ctx.isCancelled();
                                }

                                @Override
                                public ExecutionStopReason stopReason() {
                                        return ctx.isCancelled() ? ExecutionStopReason.USER_CANCELLED
                                                        : ExecutionStopReason.NONE;
                                }

                                @Override
                                public AutoCloseable bind(Runnable abortAction) {
                                        return ExecutionControl.NOOP_CLOSEABLE;
                                }
                        };
                        LlmStreamResult result = llmClient.stream(profile, request, listener, executionControl);
                        return new LlmTurnResponse(
                                        result.content(),
                                        result.reasoningContent(),
                                        result.toolCalls(),
                                        result.usage(),
                                        ttftMs[0] >= 0L ? ttftMs[0] : null);
                };
        }

        private static Map<String, Object> parseArgs(String json) {
                if (json == null || json.isBlank()) {
                        return Map.of();
                }
                try {
                        return JacksonConfig.sharedJsonMapper().readValue(json, new TypeReference<>() {
                        });
                } catch (Exception e) {
                        return Map.of();
                }
        }
}
