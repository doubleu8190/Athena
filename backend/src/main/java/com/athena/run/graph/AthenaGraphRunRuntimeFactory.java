package com.athena.run.graph;

import com.athena.access.service.AccessPolicyService;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.DataBoundary;
import com.athena.tool.runtime.AthenaToolPolicies;
import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.tool.pipeline.ToolEffectLedgerMapper;
import com.athena.conversation.context.CompactionPolicy;
import com.athena.conversation.context.EpisodeSummarizer;
import com.athena.conversation.context.LlmEpisodeSummarizer;
import com.athena.graph.core.BuiltInGraphIds;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.SubgraphLookup;
import com.athena.graph.core.SubgraphResolver;
import com.athena.tool.pipeline.ToolEffectLedgerSupport;
import com.athena.tool.pipeline.ToolInterceptorChain;
import com.athena.tool.pipeline.ToolNodeRuntime;
import com.athena.conversation.nodes.LlmNodeRuntime;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.run.scheduler.GraphRunRuntimeFactory;
import com.athena.graph.studio.BuiltInCodeGraphBootstrap;
import com.athena.conversation.workflow.ConversationGraphFactory;
import com.athena.conversation.workflow.ConversationGraphFactory.LlmTurnPort;
import com.athena.conversation.workflow.ConversationGraphFactory.ToolCallResolver;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.graph.GraphContextLoader.LoadedPromptContext;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.security.enums.UserRole;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.athena.systemprompt.service.SystemPromptService;
import com.athena.tool.runtime.McpIdentityArgumentBinder;
import com.athena.tool.runtime.ToolArgumentsValidator;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class AthenaGraphRunRuntimeFactory implements GraphRunRuntimeFactory {

        public static final String CONVERSATION_GRAPH_VERSION_ID = BuiltInGraphIds.CONVERSATION_GRAPH_VERSION_ID;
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
        private final RunWorkerProperties workerProperties;
        private final StringRedisTemplate redisTemplate;
        private final GraphVersionResolver graphVersionResolver;
        private final SandboxExecutionClient sandboxClient;
        private final SystemPromptService systemPromptService;
        private final SystemPromptVersionMapper systemPromptVersionMapper;
        private final GraphStore graphStore;
        private final AccessPolicyService accessPolicyService;
        private final KnowledgeBaseMapper knowledgeBaseMapper;
        private final SessionFileMapper sessionFileMapper;
        private final LlmTurnPortFactory llmTurnPortFactory;
        private final SubagentGraphResolverFactory subagentResolverFactory;
        private final GraphVersionMapper graphVersionMapper;
        private final GraphDefinitionMapper graphDefinitionMapper;

        @Autowired
        public AthenaGraphRunRuntimeFactory(
                        ModelProfileService modelProfileService,
                        LlmClient llmClient,
                        ToolExecutionBridge toolBridge,
                        McpIdentityArgumentBinder identityBinder,
                        ToolArgumentsValidator argumentsValidator,
                        GraphArtifactStore artifactStore,
                        ToolEffectLedgerMapper effectLedgerMapper,
                        GraphContextLoader contextLoader,
                        RunWorkerProperties workerProperties,
                        @Nullable StringRedisTemplate redisTemplate,
                        GraphVersionResolver graphVersionResolver,
                        SandboxExecutionClient sandboxClient,
                        SystemPromptService systemPromptService,
                        SystemPromptVersionMapper systemPromptVersionMapper,
                        GraphStore graphStore,
                        AccessPolicyService accessPolicyService,
                        KnowledgeBaseMapper knowledgeBaseMapper,
                        SessionFileMapper sessionFileMapper,
                        LlmTurnPortFactory llmTurnPortFactory,
                        SubagentGraphResolverFactory subagentResolverFactory,
                        GraphVersionMapper graphVersionMapper,
                        GraphDefinitionMapper graphDefinitionMapper) {
                this.modelProfileService = modelProfileService;
                this.llmClient = llmClient;
                this.toolBridge = toolBridge;
                this.identityBinder = identityBinder;
                this.argumentsValidator = argumentsValidator;
                this.artifactStore = artifactStore;
                this.effectLedgerMapper = effectLedgerMapper;
                this.contextLoader = contextLoader;
                this.workerProperties = workerProperties != null ? workerProperties : RunWorkerProperties.defaults();
                this.redisTemplate = redisTemplate;
                this.graphVersionResolver = graphVersionResolver;
                this.sandboxClient = sandboxClient;
                this.systemPromptService = systemPromptService;
                this.systemPromptVersionMapper = systemPromptVersionMapper;
                this.graphStore = graphStore;
                this.accessPolicyService = accessPolicyService;
                this.knowledgeBaseMapper = knowledgeBaseMapper;
                this.sessionFileMapper = sessionFileMapper;
                this.llmTurnPortFactory = llmTurnPortFactory;
                this.subagentResolverFactory = subagentResolverFactory;
                this.graphVersionMapper = graphVersionMapper;
                this.graphDefinitionMapper = graphDefinitionMapper;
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

                ResolvedExecution graphVersionExecution = resolveGraphVersionExecution(
                                run, execOptions, streamSink, suppressRealtime).orElse(null);
                if (graphVersionExecution != null) {
                        return graphVersionExecution;
                }

                RuntimeModelProfile modelProfile = modelProfileService
                                .resolveRuntimeCredentials(run.getModelProfileId());
                LoadedPromptContext promptCtx = contextLoader.loadMainContext(run, execOptions.prompts());
                String effectiveSystemPrompt = resolveOverrideSystemPrompt(run, promptCtx.systemPrompt());
                StoreAccessContext accessContext = buildStoreAccessContext(run.getOwnerId());
                CapabilityPolicy userRbacPolicy = buildUserRbacPolicy(run.getOwnerId(), accessContext);
                CapabilityPolicy mainPolicy = userRbacPolicy.intersect(AthenaToolPolicies.mainAgentDefault());
                ToolRunView mainRunView = GraphRunToolRunResolver.from(run, 0, Set.of(), mainPolicy);
                ToolOptions toolOptions = execOptions.tools() != null ? execOptions.tools() : ToolOptions.DEFAULT;
                List<LlmToolDefinition> mainTools = toolBridge.listToolsForRun(mainRunView, toolOptions);

                ToolEffectLedgerSupport effectLedger = new ToolEffectLedgerSupport(effectLedgerMapper, artifactStore);
                AthenaToolInterceptorAdapter adapter = new AthenaToolInterceptorAdapter(
                                toolBridge, identityBinder, argumentsValidator, artifactStore);
                ToolInterceptorChain mainChain = adapter.buildChain(
                                mainRunView,
                                toolOptions,
                                createResourceAccessPort(mainRunView, toolOptions),
                                Set.of(),
                                effectLedger);
                ToolCallResolver mainResolver = (call, seq, state, ctx) -> adapter.buildInvocation(
                                mainRunView, toolOptions, call, seq, ctx.effectivePolicy(), ctx);

                String cacheKey = "athena:thread:" + run.getThreadId();
                LlmTurnPort mainLlmPort = llmTurnPortFactory.build(
                                run.getSessionId(), modelProfile, mainTools, execOptions, cacheKey, true);
                EpisodeSummarizer summarizer = new LlmEpisodeSummarizer(llmClient, modelProfile);
                SubgraphResolver subagentResolver = subagentResolverFactory.build(
                                run, modelProfile, toolOptions, execOptions, adapter, effectLedger,
                                this::createResourceAccessPort, 1);

                String effectiveVersionId = run.getGraphVersionId() != null && !run.getGraphVersionId().isBlank()
                                ? run.getGraphVersionId()
                                : CONVERSATION_GRAPH_VERSION_ID;
                int maxRounds = Math.max(4, workerProperties.subagentDefaultMaxLlmRequests() * 3 + 6);
                CompiledGraph graph = ConversationGraphFactory.build(
                                new ConversationGraphFactory.Config(
                                                effectiveVersionId,
                                                effectiveSystemPrompt,
                                                promptCtx.frozenReference(),
                                                execOptions != null && execOptions.compactionPolicy() != null
                                                                ? execOptions.compactionPolicy()
                                                                : CompactionPolicy.defaults(),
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

                return new ResolvedExecution(
                                graph, streamSink, mainPolicy, accessContext, run.getSessionId(), suppressRealtime);
        }

        private String resolveOverrideSystemPrompt(GraphRunEntity run, String fallbackPrompt) {
                if (run == null || run.getTriggerPayload() == null) {
                        return fallbackPrompt;
                }
                Object rawId = run.getTriggerPayload().get("override_prompt_version_id");
                if (!(rawId instanceof String promptVersionId) || promptVersionId.isBlank()) {
                        return fallbackPrompt;
                }
                var entity = systemPromptVersionMapper.selectById(promptVersionId.trim());
                if (entity != null && entity.getContent() != null && !entity.getContent().isBlank()) {
                        return entity.getContent();
                }
                return fallbackPrompt;
        }

        private StoreAccessContext buildStoreAccessContext(String ownerId) {
                if (ownerId == null || ownerId.isBlank()) {
                        return null;
                }
                try {
                        var snapshot = accessPolicyService.getUserSnapshot(ownerId);
                        if (snapshot == null || !snapshot.isActive()) {
                                return StoreAccessContext.user(ownerId, "default", Set.of(), Set.of());
                        }
                        if (snapshot.role() == UserRole.SUPER_ADMIN) {
                                return StoreAccessContext.superAdmin(ownerId, "default");
                        }
                        java.util.Set<String> depts = new java.util.LinkedHashSet<>();
                        if (snapshot.directDepartmentIds() != null) {
                                depts.addAll(snapshot.directDepartmentIds());
                        }
                        if (snapshot.ancestorDepartmentIds() != null) {
                                depts.addAll(snapshot.ancestorDepartmentIds());
                        }
                        Set<String> roles = snapshot.role() == null ? Set.of() : Set.of(snapshot.role().value());
                        return StoreAccessContext.user(ownerId, "default", depts, roles);
                } catch (RuntimeException e) {
                        return StoreAccessContext.user(ownerId, "default", Set.of(), Set.of());
                }
        }

        private CapabilityPolicy buildUserRbacPolicy(String ownerId, StoreAccessContext access) {
                if (access == null || access.superAdmin() || ownerId == null || ownerId.isBlank()) {
                        return CapabilityPolicy.defaults();
                }
                Set<String> allowedPrefixes = Set.of(
                                "org/default/users/" + ownerId,
                                "org/default/projects",
                                "org/default/knowledge");
                return CapabilityPolicy.defaults()
                                .withDataBoundary(new DataBoundary(null, allowedPrefixes));
        }

        private boolean isConversationCodeGraph(String graphVersionId) {
                if (graphVersionId == null || graphVersionId.isBlank()
                                || CONVERSATION_GRAPH_VERSION_ID.equals(graphVersionId)) {
                        return true;
                }
                GraphVersionEntity version = graphVersionMapper.selectById(graphVersionId);
                if (version == null || version.getGraphId() == null) {
                        return false;
                }
                GraphDefinitionEntity def = graphDefinitionMapper.selectById(version.getGraphId());
                return def != null
                                && def.getKind() == GraphKind.CODE
                                && BuiltInCodeGraphBootstrap.CONVERSATION_GRAPH_SLUG.equals(def.getSlug());
        }

        private Optional<ResolvedExecution> resolveGraphVersionExecution(
                        GraphRunEntity run,
                        RunExecutionOptions execOptions,
                        GraphStreamSink streamSink,
                        boolean suppressRealtime) {
                if (isConversationCodeGraph(run.getGraphVersionId())) {
                        return Optional.empty();
                }
                CompiledGraph target = graphVersionResolver
                                .resolveByVersionId(run.getGraphVersionId())
                                .orElseThrow(() -> new GraphExecutionException(
                                                "graph_version_not_found",
                                                "未找到或无法编译图版本: " + run.getGraphVersionId()));
                StoreAccessContext access = buildStoreAccessContext(run.getOwnerId());
                CapabilityPolicy effectiveRootPolicy = buildUserRbacPolicy(run.getOwnerId(), access)
                                .intersect(target.defaultPolicy());
                ToolOptions toolOptions = execOptions.tools() != null ? execOptions.tools() : ToolOptions.DEFAULT;
                ToolRunView declRunView = GraphRunToolRunResolver.from(run, 0, Set.of(), effectiveRootPolicy);
                ToolEffectLedgerSupport effectLedger = new ToolEffectLedgerSupport(effectLedgerMapper, artifactStore);
                AthenaToolInterceptorAdapter adapter = new AthenaToolInterceptorAdapter(
                                toolBridge, identityBinder, argumentsValidator, artifactStore);
                ToolInterceptorChain declChain = adapter.buildChain(
                                declRunView,
                                toolOptions,
                                createResourceAccessPort(declRunView, toolOptions),
                                Set.of(),
                                effectLedger);
                ToolNodeRuntime toolRuntime = new ToolNodeRuntime(
                                declChain,
                                (callInput, nodeCtx) -> adapter.buildInvocation(
                                                declRunView,
                                                toolOptions,
                                                new LlmToolCall(
                                                                callInput.callId(),
                                                                callInput.toolName(),
                                                                callInput.argumentsJson()),
                                                callInput.seq(),
                                                nodeCtx.effectivePolicy(),
                                                nodeCtx));
                LlmNodeRuntime llmRuntime = new LlmNodeRuntime(
                                run.getSessionId(),
                                run.getModelProfileId(),
                                llmClient,
                                modelProfileService,
                                promptId -> {
                                        var version = systemPromptVersionMapper.selectById(promptId);
                                        return version == null || version.getContent() == null
                                                        || version.getContent().isBlank()
                                                                        ? Optional.empty()
                                                                        : Optional.of(version.getContent());
                                },
                                nodeCtx -> {
                                        ToolRunView scoped = new ToolRunView(
                                                        declRunView.ownerId(),
                                                        declRunView.sessionId(),
                                                        declRunView.depth(),
                                                        declRunView.allowedToolIds(),
                                                        declRunView.selectedSkillIds(),
                                                        declRunView.inputFileIds(),
                                                        declRunView.knowledgeBaseIds(),
                                                        declRunView.evalTrialId(),
                                                        nodeCtx.effectivePolicy());
                                        return toolBridge.listToolsForRun(scoped, toolOptions);
                                });
                Map<Class<?>, Object> nodeExtensions = Map.of(
                                SubgraphLookup.class, (SubgraphLookup) graphVersionResolver::resolve,
                                ToolNodeRuntime.class, toolRuntime,
                                LlmNodeRuntime.class, llmRuntime);
                return Optional.of(new ResolvedExecution(
                                target,
                                streamSink,
                                effectiveRootPolicy,
                                access,
                                run.getSessionId(),
                                suppressRealtime,
                                nodeExtensions));
        }

        private AthenaResourceAccessPort createResourceAccessPort(
                        ToolRunView runView, ToolOptions toolOptions) {
                return new AthenaResourceAccessPort(
                                toolBridge,
                                runView,
                                toolOptions,
                                accessPolicyService,
                                knowledgeBaseMapper,
                                sessionFileMapper);
        }
}
