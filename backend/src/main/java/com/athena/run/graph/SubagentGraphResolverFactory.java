package com.athena.run.graph;

import com.athena.common.BuiltinToolIds;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.tool.runtime.AthenaToolPolicies;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.conversation.context.CompactionPolicy;
import com.athena.conversation.context.LlmEpisodeSummarizer;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.ResolvedSubgraph;
import com.athena.graph.core.SubgraphResolver;
import com.athena.tool.pipeline.ToolEffectLedgerSupport;
import com.athena.tool.pipeline.ToolExecutionPipeline;
import com.athena.conversation.workflow.ConversationGraphFactory;
import com.athena.conversation.workflow.ConversationGraphFactory.LlmTurnPort;
import com.athena.conversation.workflow.ConversationGraphFactory.ToolCallResolver;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.service.SubagentService;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class SubagentGraphResolverFactory {

    private final SubagentService subagentService;
    private final ModelProfileService modelProfileService;
    private final ToolExecutionBridge toolBridge;
    private final GraphContextLoader contextLoader;
    private final LlmClient llmClient;
    private final LlmTurnPortFactory llmTurnPortFactory;
    private final RunWorkerProperties workerProperties;

    @Autowired
    public SubagentGraphResolverFactory(
            SubagentService subagentService,
            ModelProfileService modelProfileService,
            ToolExecutionBridge toolBridge,
            GraphContextLoader contextLoader,
            LlmClient llmClient,
            LlmTurnPortFactory llmTurnPortFactory,
            RunWorkerProperties workerProperties) {
        this.subagentService = subagentService;
        this.modelProfileService = modelProfileService;
        this.toolBridge = toolBridge;
        this.contextLoader = contextLoader;
        this.llmClient = llmClient;
        this.llmTurnPortFactory = llmTurnPortFactory;
        this.workerProperties = workerProperties != null ? workerProperties : RunWorkerProperties.defaults();
    }

    public SubgraphResolver build(
            GraphRunEntity parentRun,
            RuntimeModelProfile defaultProfile,
            ToolOptions toolOptions,
            RunExecutionOptions execOptions,
            AthenaToolPipelineFactory pipelineFactory,
            ToolEffectLedgerSupport effectLedger,
            BiFunction<ToolRunView, ToolOptions, AthenaResourceAccessPort> resourceAccessFactory,
            int nextDepth) {
        return (parentState, ctx) -> {
            String argsJson = parentState.inputPayload().get("arguments_json") instanceof String s ? s : "{}";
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
            int maxDepth = SubagentModels.resolveMaxSubagentDepth(ctx.effectivePolicy());
            Set<String> forbidden = nextDepth >= maxDepth ? SubagentModels.FORBIDDEN_TOOL_IDS : Set.of();
            CapabilityPolicy subPolicy = ctx.effectivePolicy().intersect(
                    AthenaToolPolicies.subagentRestricted(
                            allowedIds,
                            BuiltinToolIds.SUBAGENT_DEFAULT_TOOL_IDS,
                            forbidden));
            ToolRunView subRunView = GraphRunToolRunResolver.from(parentRun, nextDepth, allowedIds, subPolicy);
            List<LlmToolDefinition> subTools = toolBridge.listToolsForRun(subRunView, toolOptions);
            RuntimeModelProfile subProfile = resolveSubagentProfile(subagent, defaultProfile);
            String subCacheKey = "athena:thread:" + parentRun.getThreadId() + ":sub:" + subagent.getSlug();
            LlmTurnPort subLlmPort = llmTurnPortFactory.build(
                    parentRun.getSessionId(), subProfile, subTools, execOptions, subCacheKey, false);
            ToolExecutionPipeline subPipeline = pipelineFactory.buildPipeline(
                    subRunView,
                    toolOptions,
                    resourceAccessFactory.apply(subRunView, toolOptions),
                    Set.of(),
                    effectLedger);
            ToolCallResolver subResolver = (call, seq, state, nodeCtx) -> pipelineFactory.buildInvocation(
                    new AthenaToolPipelineFactory.InvocationRequest(
                            subRunView, toolOptions, call, seq, nodeCtx.effectivePolicy(), nodeCtx));
            int maxRounds = subagent.getMaxLlmRequests() != null && subagent.getMaxLlmRequests() > 0
                    ? subagent.getMaxLlmRequests()
                    : workerProperties.subagentDefaultMaxLlmRequests();
            SubgraphResolver nestedResolver = nextDepth < maxDepth
                    ? build(
                            parentRun,
                            subProfile,
                            toolOptions,
                            execOptions,
                            pipelineFactory,
                            effectLedger,
                            resourceAccessFactory,
                            nextDepth + 1)
                    : null;
            CompiledGraph subGraph = ConversationGraphFactory.build(
                    new ConversationGraphFactory.Config(
                            "subagent_" + subagent.getId(),
                            contextLoader.loadSubagentSystemPrompt(subagent.getSystemPrompt()),
                            "",
                            execOptions != null && execOptions.compactionPolicy() != null
                                    ? execOptions.compactionPolicy()
                                    : CompactionPolicy.defaults(),
                            new LlmEpisodeSummarizer(llmClient, subProfile),
                            subPolicy,
                            Math.max(4, maxRounds * 3 + 4),
                            subLlmPort,
                            subResolver,
                            subPipeline,
                            Map.of(),
                            nestedResolver,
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
