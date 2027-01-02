package com.athena.run.graph;

import com.athena.common.BuiltinToolIds;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.conversation.context.CompactionPolicy;
import com.athena.conversation.context.LlmEpisodeSummarizer;
import com.athena.conversation.nodes.LlmNodeRuntime;
import com.athena.conversation.workflow.ConversationGraphFactory;
import com.athena.conversation.workflow.ConversationGraphFactory.LlmTurnPort;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.ResolvedSubgraph;
import com.athena.graph.core.SubgraphLookup;
import com.athena.graph.core.SubgraphResolver;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.declarative.RagNodeContract;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.enums.SubagentExecutionMode;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.service.SubagentService;
import com.athena.tool.pipeline.ToolEffectLedgerSupport;
import com.athena.tool.pipeline.ToolExecutionPipeline;
import com.athena.tool.pipeline.ToolInvocationResolver;
import com.athena.tool.pipeline.ToolNodeRuntime;
import com.athena.tool.runtime.AthenaToolPolicies;
import com.athena.tool.runtime.RetrievalOptions;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import com.fasterxml.jackson.core.type.TypeReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

/** 动态子代理子图解析器，负责按 {@code subagent_slug} 解析启用状态与受限能力策略，并装配子图运行配置。 */
public final class SubagentGraphResolver implements SubgraphResolver {

    private static final Logger log = LoggerFactory.getLogger(SubagentGraphResolver.class);

    private static final String KEY_ARGUMENTS_JSON = "arguments_json";
    private static final String KEY_SUBAGENT_SLUG = "subagent_slug";
    private static final String KEY_TASK = "task";
    private static final String KEY_USER_TEXT = "user_text";
    private static final String CACHE_KEY_PREFIX = "athena:thread:";
    private static final String CACHE_KEY_SUB_SEGMENT = ":sub:";
    private static final String SUBAGENT_GRAPH_PREFIX = "subagent_";
    private static final int MIN_RECURSION_LIMIT = 4;
    private static final int STEPS_PER_ROUND = 3;
    private static final int RECURSION_BUFFER_STEPS = 4;

    private final Dependencies dependencies;
    private final Context context;

    /**
     * 构造子代理子图解析器实例。
     *
     * @param dependencies 共享依赖协作者集合
     * @param context 当前父级运行上下文
     */
    public SubagentGraphResolver(Dependencies dependencies, Context context) {
        this.dependencies = dependencies;
        this.context = context;
    }

    /**
     * 根据父节点派发载荷解析目标子代理并构建受限子图运行描述。
     *
     * @param parentState 父节点状态视图
     * @param ctx 父节点执行上下文
     * @return 解析得到的子图与扩展配置；未命中或参数缺失时返回 {@link ResolvedSubgraph#notFound()}
     */
    @Override
    public ResolvedSubgraph resolve(NodeStateView parentState, NodeContext ctx) {
        String argsJson =
                parentState.inputPayload().get(KEY_ARGUMENTS_JSON) instanceof String s ? s : "{}";
        Map<String, Object> args = parseArgs(argsJson);
        String slug = args.get(KEY_SUBAGENT_SLUG) instanceof String s ? s.trim() : "";
        String task = args.get(KEY_TASK) instanceof String s ? s.trim() : "";
        if (slug.isEmpty() || task.isEmpty()) {
            return ResolvedSubgraph.notFound();
        }
        SubagentEntity subagent = findSubagent(slug).orElse(null);
        if (subagent == null) {
            return ResolvedSubgraph.notFound();
        }
        int maxDepth = SubagentModels.resolveMaxSubagentDepth(ctx.effectivePolicy());
        Set<String> allowedIds =
                subagent.getAllowedToolIds() == null
                        ? Set.of()
                        : Set.copyOf(subagent.getAllowedToolIds());
        Set<String> forbidden =
                context.nextDepth() >= maxDepth ? SubagentModels.FORBIDDEN_TOOL_IDS : Set.of();
        CapabilityPolicy subPolicy =
                AthenaToolPolicies.deriveSubagentPolicy(
                        ctx.effectivePolicy(),
                        allowedIds,
                        BuiltinToolIds.SUBAGENT_DEFAULT_TOOL_IDS,
                        forbidden);
        SubagentSpec spec = new SubagentSpec(subagent, allowedIds, subPolicy, maxDepth, task);
        return buildSubagentGraph(spec);
    }

    private Optional<SubagentEntity> findSubagent(String slug) {
        List<String> kbIds = resolveParentKnowledgeBaseIds(context.parentRun());
        boolean knowledgeDisabled = kbIds != null && kbIds.isEmpty();
        if (knowledgeDisabled && SubagentModels.BUILTIN_RAG_SUBAGENT_SLUG.equals(slug)) {
            return Optional.empty();
        }
        return dependencies
                .subagentService()
                .listEnabledSubagentsForUser(context.parentRun().getOwnerId())
                .stream()
                .filter(s ->
                        slug.equals(s.getSlug()) && context.toolOptions().allowsSubagent(s.getId()))
                .findFirst();
    }

    @Nullable
    private static List<String> resolveParentKnowledgeBaseIds(@Nullable GraphRunEntity run) {
        if (run == null) {
            return null;
        }
        ToolRunView view = GraphRunToolRunResolver.from(run, 0, Set.of(), null);
        return view != null ? view.knowledgeBaseIds() : null;
    }

    private ResolvedSubgraph buildSubagentGraph(SubagentSpec spec) {
        if (spec.subagent().getExecutionMode() == SubagentExecutionMode.DECLARATIVE_GRAPH) {
            return buildDeclarativeSubagentGraph(spec);
        }
        GraphRunEntity parentRun = context.parentRun();
        ToolRunView subRunView =
                GraphRunToolRunResolver.from(
                        parentRun, context.nextDepth(), spec.allowedIds(), spec.policy());
        RuntimeModelProfile subProfile =
                resolveSubagentProfile(spec.subagent(), context.defaultProfile());
        String subCacheKey =
                CACHE_KEY_PREFIX
                        + parentRun.getThreadId()
                        + CACHE_KEY_SUB_SEGMENT
                        + spec.subagent().getSlug();
        boolean allowNestedSubagent = context.nextDepth() < spec.maxDepth();
        SubgraphResolver nestedResolver =
                allowNestedSubagent
                        ? new SubagentGraphResolver(dependencies, context.withNextDepth(subProfile))
                        : null;
        ConversationGraphFactory.Config subConfig =
                buildSubagentConfig(
                        spec,
                        subRunView,
                        subProfile,
                        new SubagentRuntimeContext(subCacheKey, nestedResolver));
        CompiledGraph subGraph =
                allowNestedSubagent
                        ? ConversationGraphFactory.staticGraphWithSubagent(
                                subConfig.graphVersionId(),
                                spec.policy(),
                                subConfig.recursionLimit())
                        : ConversationGraphFactory.staticGraphWithoutSubagent(
                                subConfig.graphVersionId(),
                                spec.policy(),
                                subConfig.recursionLimit());
        return new ResolvedSubgraph(
                subGraph,
                Map.of(KEY_USER_TEXT, spec.task()),
                spec.policy(),
                Map.of(ConversationGraphFactory.Config.class, subConfig),
                true);
    }

    private ResolvedSubgraph buildDeclarativeSubagentGraph(SubagentSpec spec) {
        SubagentEntity subagent = spec.subagent();
        GraphVersionResolver resolver = dependencies.graphVersionResolver();
        CompiledGraph target =
                subagent.getGraphVersionId() != null && !subagent.getGraphVersionId().isBlank()
                        ? resolver.resolveByVersionId(subagent.getGraphVersionId()).orElse(null)
                        : resolver.resolve(subagent.getGraphSlug()).orElse(null);
        if (target == null) {
            log.warn(
                    "declarative_subagent_graph_not_found run_id={} session_id={} subagent={}"
                            + " slug={} versionId={}",
                    context.parentRun().getId(),
                    context.parentRun().getSessionId(),
                    subagent.getSlug(),
                    subagent.getGraphSlug(),
                    subagent.getGraphVersionId());
            return ResolvedSubgraph.notFound();
        }
        GraphRunEntity parentRun = context.parentRun();
        CapabilityPolicy subPolicy = buildDeclarativeSubPolicy(spec, target);
        ToolRunView subRunView =
                GraphRunToolRunResolver.from(
                        parentRun, context.nextDepth(), spec.allowedIds(), subPolicy);
        Map<Class<?>, Object> extensions =
                buildDeclarativeExtensions(subagent, parentRun, subRunView, resolver);
        Map<String, Object> childInput = buildDeclarativeChildInput(spec, parentRun, subRunView);
        return new ResolvedSubgraph(target, childInput, subPolicy, extensions, true);
    }

    private CapabilityPolicy buildDeclarativeSubPolicy(SubagentSpec spec, CompiledGraph target) {
        CapabilityPolicy merged = spec.policy().intersect(target.defaultPolicy());
        Set<String> denied = new LinkedHashSet<>(merged.toolPolicy().deniedTools());
        denied.addAll(SubagentModels.FORBIDDEN_TOOL_IDS);
        return merged.withToolPolicy(merged.toolPolicy().withDeniedTools(denied));
    }

    private Map<Class<?>, Object> buildDeclarativeExtensions(
            SubagentEntity subagent,
            GraphRunEntity parentRun,
            ToolRunView subRunView,
            GraphVersionResolver resolver) {
        RuntimeModelProfile subProfile =
                resolveSubagentProfile(subagent, context.defaultProfile());
        String effectiveProfileId =
                subProfile != null && subProfile.id() != null
                        ? subProfile.id()
                        : parentRun.getModelProfileId();
        LlmNodeRuntime llmRuntime =
                new LlmNodeRuntime(
                        parentRun.getSessionId(),
                        effectiveProfileId,
                        dependencies.llmClient(),
                        dependencies.modelProfileService(),
                        null);
        ToolExecutionPipeline subPipeline = buildSubagentPipeline(subRunView);
        ToolInvocationResolver subResolver =
                dependencies
                        .pipelineFactory()
                        .createInvocationResolver(subRunView, context.toolOptions());
        ToolNodeRuntime toolRuntime = new ToolNodeRuntime(subPipeline, subResolver);
        return Map.of(
                SubgraphLookup.class, (SubgraphLookup) resolver::resolve,
                LlmNodeRuntime.class, llmRuntime,
                ToolNodeRuntime.class, toolRuntime);
    }

    private Map<String, Object> buildDeclarativeChildInput(
            SubagentSpec spec, GraphRunEntity parentRun, ToolRunView subRunView) {
        Map<String, Object> childInput = new LinkedHashMap<>();
        childInput.put(RagNodeContract.CHANNEL_USER_QUERY, spec.task());
        childInput.put(KEY_USER_TEXT, spec.task());
        if (subRunView.knowledgeBaseIds() != null) {
            childInput.put(
                    RagNodeContract.INPUT_KNOWLEDGE_BASE_IDS_KEY, subRunView.knowledgeBaseIds());
        }
        String sessionProjectId =
                dependencies.contextLoader().resolveSessionProjectId(parentRun.getSessionId());
        if (sessionProjectId != null) {
            childInput.put(RagNodeContract.INPUT_PROJECT_ID_KEY, sessionProjectId);
        }
        Map<String, Object> retrievalOptions = buildRetrievalOptionsMap(context.toolOptions());
        Map<String, Object> metadata = parentRun.getMetadata();
        if (metadata != null) {
            if (sessionProjectId == null
                    && metadata.get(RagNodeContract.INPUT_PROJECT_ID_KEY) instanceof String pid
                    && !pid.isBlank()) {
                childInput.put(RagNodeContract.INPUT_PROJECT_ID_KEY, pid.trim());
            }
            if (metadata.get(RagNodeContract.RETRIEVAL_OPTIONS_KEY) instanceof Map<?, ?> opts) {
                for (Map.Entry<?, ?> entry : opts.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        retrievalOptions.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
            }
        }
        if (!retrievalOptions.isEmpty()) {
            childInput.put(RagNodeContract.RETRIEVAL_OPTIONS_KEY, retrievalOptions);
        }
        return childInput;
    }

    private static Map<String, Object> buildRetrievalOptionsMap(@Nullable ToolOptions toolOptions) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (toolOptions == null || toolOptions.retrieval() == null) {
            return map;
        }
        RetrievalOptions retrieval = toolOptions.retrieval();
        if (retrieval.topK() != null) {
            map.put(RagNodeContract.OPT_TOP_K, retrieval.topK());
        }
        if (retrieval.rerankEnabled() != null) {
            map.put(RagNodeContract.OPT_RERANK_ENABLED, retrieval.rerankEnabled());
        }
        if (retrieval.scoreThreshold() != null) {
            map.put(RagNodeContract.OPT_SCORE_THRESHOLD, retrieval.scoreThreshold());
        }
        return map;
    }

    private ConversationGraphFactory.Config buildSubagentConfig(
            SubagentSpec spec,
            ToolRunView subRunView,
            RuntimeModelProfile subProfile,
            SubagentRuntimeContext runtimeContext) {
        SubagentEntity subagent = spec.subagent();
        ToolOptions toolOptions = context.toolOptions();
        RunExecutionOptions execOptions =
                context.execOptions() != null ? context.execOptions() : RunExecutionOptions.DEFAULT;
        List<LlmToolDefinition> subTools =
                dependencies.toolBridge().listToolsForRun(subRunView, toolOptions);
        LlmTurnPort subLlmPort =
                AthenaLlmTurnPort.silent(
                        dependencies.llmClient(),
                        new AthenaLlmTurnPort.TurnRequestContext(
                                context.parentRun().getSessionId(),
                                subProfile,
                                subTools,
                                execOptions,
                                runtimeContext.cacheKey()));
        ToolExecutionPipeline subPipeline = buildSubagentPipeline(subRunView);
        ToolInvocationResolver subResolver =
                dependencies.pipelineFactory().createInvocationResolver(subRunView, toolOptions);
        int maxRounds =
                subagent.getMaxLlmRequests() != null && subagent.getMaxLlmRequests() > 0
                        ? subagent.getMaxLlmRequests()
                        : dependencies.workerProperties().subagentDefaultMaxLlmRequests();
        int recursionLimit =
                Math.max(MIN_RECURSION_LIMIT, maxRounds * STEPS_PER_ROUND + RECURSION_BUFFER_STEPS);
        CompactionPolicy compactionPolicy =
                execOptions.compactionPolicy() != null
                        ? execOptions.compactionPolicy()
                        : CompactionPolicy.defaults();
        return new ConversationGraphFactory.Config(
                SUBAGENT_GRAPH_PREFIX + subagent.getId(),
                dependencies.contextLoader().loadSubagentSystemPrompt(subagent.getSystemPrompt()),
                "",
                compactionPolicy,
                new LlmEpisodeSummarizer(dependencies.llmClient(), subProfile),
                spec.policy(),
                recursionLimit,
                subLlmPort,
                subResolver,
                subPipeline,
                Map.of(),
                runtimeContext.nestedResolver(),
                context.effectLedger(),
                1,
                runtimeContext.cacheKey());
    }

    private ToolExecutionPipeline buildSubagentPipeline(ToolRunView subRunView) {
        ToolOptions toolOptions = context.toolOptions();
        return dependencies
                .pipelineFactory()
                .buildPipeline(
                        subRunView,
                        toolOptions,
                        context.resourceAccessFactory().apply(subRunView, toolOptions),
                        Set.of(),
                        context.effectLedger());
    }

    private RuntimeModelProfile resolveSubagentProfile(
            SubagentEntity subagent, RuntimeModelProfile fallback) {
        if (subagent.getModelProfileId() == null || subagent.getModelProfileId().isBlank()) {
            return fallback;
        }
        try {
            return dependencies
                    .modelProfileService()
                    .resolveRuntimeCredentials(subagent.getModelProfileId());
        } catch (Exception e) {
            log.warn(
                    "subagent_model_profile_fallback subagentId={} profileId={} errorType={}",
                    subagent.getId(),
                    subagent.getModelProfileId(),
                    e.getClass().getSimpleName());
            return fallback;
        }
    }

    private static Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return JacksonConfig.sharedJsonMapper().readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("subagent_arguments_parse_failed errorType={}", e.getClass().getSimpleName());
            return Map.of();
        }
    }

    /**
     * 子代理子图解析器共享的外部服务与配置依赖。
     *
     * @param subagentService 子代理元数据服务
     * @param modelProfileService 模型配置与凭据解析服务
     * @param toolBridge 工具运行桥接器
     * @param contextLoader 提示词上下文加载器
     * @param llmClient LLM 客户端
     * @param pipelineFactory 工具执行流水线工厂
     * @param workerProperties 运行 Worker 配置切片
     * @param graphVersionResolver 声明式图版本解析器
     */
    public record Dependencies(
            SubagentService subagentService,
            ModelProfileService modelProfileService,
            ToolExecutionBridge toolBridge,
            GraphContextLoader contextLoader,
            LlmClient llmClient,
            AthenaToolPipelineFactory pipelineFactory,
            RunWorkerProperties workerProperties,
            GraphVersionResolver graphVersionResolver) {

        /** 校验必需配置切片与依赖非空。 */
        public Dependencies {
            Objects.requireNonNull(workerProperties, "workerProperties");
            Objects.requireNonNull(graphVersionResolver, "graphVersionResolver");
        }
    }

    /**
     * 单次子代理调用链路的父级运行上下文。
     *
     * @param parentRun 父级图运行实体
     * @param defaultProfile 默认模型配置
     * @param toolOptions 工具运行选项
     * @param execOptions 运行执行选项；可为 {@code null}
     * @param effectLedger 副作用幂等账本支持组件
     * @param resourceAccessFactory 资源访问鉴权端口构建器
     * @param nextDepth 目标子代理递归深度
     */
    public record Context(
            GraphRunEntity parentRun,
            RuntimeModelProfile defaultProfile,
            ToolOptions toolOptions,
            @Nullable RunExecutionOptions execOptions,
            ToolEffectLedgerSupport effectLedger,
            BiFunction<ToolRunView, ToolOptions, AthenaResourceAccessPort> resourceAccessFactory,
            int nextDepth) {

        /**
         * 派生下一递归深度的子代理上下文。
         *
         * @param subProfile 当前层子代理解析后的模型配置
         * @return 递归深度加一的新上下文
         */
        public Context withNextDepth(RuntimeModelProfile subProfile) {
            return new Context(
                    parentRun,
                    subProfile,
                    toolOptions,
                    execOptions,
                    effectLedger,
                    resourceAccessFactory,
                    nextDepth + 1);
        }
    }

    private record SubagentSpec(
            SubagentEntity subagent,
            Set<String> allowedIds,
            CapabilityPolicy policy,
            int maxDepth,
            String task) {}

    private record SubagentRuntimeContext(
            String cacheKey, @Nullable SubgraphResolver nestedResolver) {}
}
