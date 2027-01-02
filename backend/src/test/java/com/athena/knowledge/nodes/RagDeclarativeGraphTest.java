package com.athena.knowledge.nodes;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.StoreAccessContext;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.entity.CheckpointWriteEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.LoadedCheckpoint;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.checkpoint.model.TaskWriteRecord;
import com.athena.graph.core.ActionNodeDefinition;
import com.athena.graph.core.Channel;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.NodeDefinition;
import com.athena.graph.core.ReducerChannel;
import com.athena.graph.core.StateUpdate;
import com.athena.config.TestProperties;
import com.athena.graph.declarative.BuiltInReducers;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeGraphCompiler;
import com.athena.graph.declarative.GraphReferenceLookup;
import com.athena.graph.declarative.GraphSpecModels.ChannelSpec;
import com.athena.graph.declarative.GraphSpecModels.CompileResult;
import com.athena.graph.declarative.GraphSpecModels.DiagnosticSeverity;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.graph.nodes.StandardNodeCatalog;
import com.athena.graph.runtime.DefaultPregelRunner;
import com.athena.graph.runtime.ExecutionIdentity;
import com.athena.graph.runtime.ExecutionLifecycle;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.RunExecutionResult;
import com.athena.graph.runtime.RunTrigger;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

class RagDeclarativeGraphTest {

    @Test
    void defaultCorrectiveRagGraphCompilesInStrictPublishMode() {
        GraphSpec spec = BuiltInRagGraphBootstrap.defaultCorrectiveRagSpec(TestProperties.ragExecution());
        DeclarativeGraphCompiler compiler =
                new DeclarativeGraphCompiler(
                        new CelExpressionEngine(), new DeclarativeNodeActionRegistry(List.of()));

        CompileResult result =
                compiler.compile(
                        BuiltInRagGraphBootstrap.RAG_GRAPH_VERSION_ID,
                        spec,
                        GraphReferenceLookup.permissive(),
                        true);

        assertThat(
                        result.diagnostics().stream()
                                .filter(d -> d.severity() == DiagnosticSeverity.ERROR)
                                .toList())
                .isEmpty();
        assertThat(result.valid()).isTrue();
        assertThat(result.compiledGraph()).isNotNull();
        assertThat(result.compiledGraph().entryNode()).isEqualTo("query_rewrite");
        assertThat(result.compiledGraph().nodes().keySet())
                .containsExactlyInAnyOrder(
                        "query_rewrite",
                        "retrieve_hybrid",
                        "rerank_and_pack",
                        "grade_evidence",
                        "route_after_grade",
                        "synthesize_answer");
        assertThat(result.compiledGraph().channels().keySet())
                .contains(
                        "user_query",
                        "rewritten_queries",
                        "raw_candidates",
                        "reranked_evidence",
                        "rerank_history",
                        "evidence_assessment",
                        "retry_count",
                        "final_answer");
    }

    @Test
    void intSumReducerAccumulatesIntegers() {
        Channel<?, ?> channel =
                BuiltInReducers.buildChannel(
                        "retry_count", new ChannelSpec("reducer", "int_sum", null, null, 1));
        assertThat(channel).isInstanceOf(ReducerChannel.class);
        @SuppressWarnings("unchecked")
        ReducerChannel<Integer, Object> reducer = (ReducerChannel<Integer, Object>) channel;
        assertThat(reducer.initialValue()).isEqualTo(0);
        assertThat(reducer.apply(0, List.of(1, 1))).isEqualTo(2);
        assertThat(reducer.apply(1, List.of(2))).isEqualTo(3);
    }

    @Test
    void standardNodeCatalogIncludesRagNodes() {
        List<String> nodeTypes =
                StandardNodeCatalog.entries().stream()
                        .map(StandardNodeCatalog.NodeCatalogEntry::type)
                        .toList();
        assertThat(nodeTypes)
                .contains("knowledge_retrieve_node", "knowledge_rerank_node");
    }

    @Test
    void declarativeNodeConfigValidatorReportsRagNodeDiagnostics() {
        Map<String, Object> specMap = new LinkedHashMap<>();
        specMap.put("schema_version", 1);
        specMap.put("slug", "rag_invalid_diag");
        specMap.put("name", "RAG Invalid Diagnostics");
        specMap.put("entry_node", "retrieve_bad");
        specMap.put("recursion_limit", 10);
        specMap.put("channels", Map.of("user_query", Map.of("type", "last_value")));
        specMap.put(
                "nodes",
                List.of(
                        Map.of(
                                "id",
                                "retrieve_bad",
                                "type",
                                "knowledge_retrieve_node",
                                "label",
                                "retrieve bad",
                                "config",
                                Map.of(
                                        "increment_channel",
                                        "missing_retry_channel",
                                        "queries_expr",
                                        "1 + * invalid",
                                        "candidate_limit_per_query",
                                        999,
                                        "max_parallel_queries",
                                        2.5)),
                        Map.of(
                                "id",
                                "rerank_bad",
                                "type",
                                "knowledge_rerank_node",
                                "label",
                                "rerank bad",
                                "config",
                                Map.of(
                                        "candidates_channel",
                                        "missing_candidates",
                                        "history_channel",
                                        "missing_history",
                                        "top_k",
                                        0,
                                        "context_budget_tokens",
                                        123.4))));
        specMap.put(
                "edges",
                List.of(
                        Map.of("from", "retrieve_bad", "to", "rerank_bad"),
                        Map.of("from", "rerank_bad", "to", "__END__")));

        GraphSpec spec =
                com.athena.config.JacksonConfig.sharedJsonMapper()
                        .convertValue(specMap, GraphSpec.class);
        DeclarativeGraphCompiler compiler =
                new DeclarativeGraphCompiler(
                        new CelExpressionEngine(), new DeclarativeNodeActionRegistry(List.of()));

        CompileResult result =
                compiler.compile(
                        "gver_invalid_rag", spec, GraphReferenceLookup.permissive(), true);

        assertThat(result.valid()).isFalse();
        assertThat(result.diagnostics())
                .extracting(d -> d.field() + ":" + d.code())
                .contains(
                        "candidate_limit_per_query:NODE_CONFIG_OUT_OF_RANGE",
                        "max_parallel_queries:NODE_CONFIG_INVALID",
                        "top_k:NODE_CONFIG_OUT_OF_RANGE",
                        "context_budget_tokens:NODE_CONFIG_INVALID");
    }

    @Test
    void routeAfterGradeFallsBackToSynthesizeOnMalformedAssessmentOrUnrecoverableEmptyRecall() {
        RunExecutionResult nonJsonAssessment =
                executeWithCustomAssessmentAndCandidates(
                        "not a json object",
                        Map.of("round", 1, "query_results", List.of(), "unrecoverable", false));
        assertThat(nonJsonAssessment.finalState().get("retry_count")).isEqualTo(1);
        assertThat(nonJsonAssessment.finalState().get("final_answer")).isInstanceOf(Map.class);

        RunExecutionResult missingKeyAssessment =
                executeWithCustomAssessmentAndCandidates(
                        Map.of("missing_aspects", List.of("something")),
                        Map.of("round", 1, "query_results", List.of(), "unrecoverable", false));
        assertThat(missingKeyAssessment.finalState().get("retry_count")).isEqualTo(1);
        assertThat(missingKeyAssessment.finalState().get("final_answer")).isInstanceOf(Map.class);

        RunExecutionResult unrecoverableShortCircuit =
                executeWithCustomAssessmentAndCandidates(
                        Map.of("sufficiency", "INSUFFICIENT"),
                        Map.of("round", 1, "query_results", List.of(), "unrecoverable", true));
        assertThat(unrecoverableShortCircuit.finalState().get("retry_count")).isEqualTo(1);
        assertThat(unrecoverableShortCircuit.finalState().get("final_answer"))
                .isInstanceOf(Map.class);
    }

    private static RunExecutionResult executeWithCustomAssessmentAndCandidates(
            Object assessmentValue, Map<String, Object> rawCandidatePayload) {
        GraphSpec spec = BuiltInRagGraphBootstrap.defaultCorrectiveRagSpec(TestProperties.ragExecution());
        DeclarativeGraphCompiler compiler =
                new DeclarativeGraphCompiler(
                        new CelExpressionEngine(), new DeclarativeNodeActionRegistry(List.of()));
        CompileResult compiled =
                compiler.compile(
                        BuiltInRagGraphBootstrap.RAG_GRAPH_VERSION_ID,
                        spec,
                        GraphReferenceLookup.permissive(),
                        true);
        CompiledGraph base = compiled.compiledGraph();

        AtomicInteger gradeCalls = new AtomicInteger();
        Map<String, NodeDefinition> nodes = new LinkedHashMap<>(base.nodes());
        nodes.put(
                "query_rewrite",
                new ActionNodeDefinition(
                        "query_rewrite",
                        (s, c) ->
                                new StateUpdate(
                                        Map.of("rewritten_queries", Map.of("queries", List.of("q")))),
                        Set.of(),
                        CapabilityPolicy.defaults()));
        nodes.put(
                "retrieve_hybrid",
                new ActionNodeDefinition(
                        "retrieve_hybrid",
                        (s, c) ->
                                new StateUpdate(
                                        Map.of(
                                                "raw_candidates",
                                                rawCandidatePayload,
                                                "retry_count",
                                                1)),
                        Set.of(),
                        CapabilityPolicy.defaults()));
        nodes.put(
                "rerank_and_pack",
                new ActionNodeDefinition(
                        "rerank_and_pack",
                        (s, c) ->
                                new StateUpdate(
                                        Map.of("reranked_evidence", Map.of("items", List.of()))),
                        Set.of(),
                        CapabilityPolicy.defaults()));
        nodes.put(
                "grade_evidence",
                new ActionNodeDefinition(
                        "grade_evidence",
                        (s, c) -> {
                            gradeCalls.incrementAndGet();
                            return new StateUpdate(Map.of("evidence_assessment", assessmentValue));
                        },
                        Set.of(),
                        CapabilityPolicy.defaults()));
        nodes.put(
                "synthesize_answer",
                new ActionNodeDefinition(
                        "synthesize_answer",
                        (s, c) ->
                                new StateUpdate(
                                        Map.of(
                                                "final_answer",
                                                Map.of(
                                                        "answer", "fallback",
                                                        "sufficiency", "INSUFFICIENT",
                                                        "citations", List.of(),
                                                        "diagnostics",
                                                                Map.of(
                                                                        "rounds",
                                                                        gradeCalls.get())))),
                        Set.of(),
                        CapabilityPolicy.defaults()));

        CompiledGraph executable =
                new CompiledGraph(
                        base.graphVersionId(),
                        base.entryNode(),
                        nodes,
                        base.channels(),
                        base.edges(),
                        base.defaultPolicy(),
                        base.recursionLimit(),
                        base.irSha256(),
                        base.nodeDescriptors(),
                        base.edgeDescriptors());
        ExecutionIdentity identity =
                new ExecutionIdentity(
                        "ragrun_f",
                        "ragthr_f",
                        "ragbr_f",
                        "test-worker",
                        1L,
                        null,
                        base.graphVersionId());
        ExecutionRuntimeContext runtimeCtx =
                new ExecutionRuntimeContext(
                        identity,
                        ExecutionLifecycle.forIdentity(identity),
                        new ExecutionSecurity(
                                CapabilityPolicy.defaults(),
                                StoreAccessContext.superAdmin("u1", "default")),
                        ExecutionResources.empty(identity),
                        new ExecutionObservability(GraphStreamSink.NOOP, new StepTelemetryCollector()),
                        Map.of());
        DefaultPregelRunner runner = new DefaultPregelRunner(GraphWorkerProperties.defaults());
        RunTrigger trigger =
                new RunTrigger.InitialInputTrigger(
                        "ragthr_f", "ragbr_f", null, Map.of("user_query", "测试"));
        return ExecutionRuntimeScope.supplyWith(
                runtimeCtx, () -> runner.execute(executable, trigger, new TestMemoryCheckpointer()));
    }

    @Test
    void correctiveRagGraphRetriesOnInsufficientAndTerminatesAtMaxRetries() {
        RunExecutionResult retryOnce = executeCorrectiveRagLoop(1);
        assertThat(retryOnce.finalState().get("retry_count")).isEqualTo(2);
        assertThat(retryOnce.finalState().get("final_answer")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> onceOutput = (Map<String, Object>) retryOnce.finalState().get("final_answer");
        assertThat(onceOutput.get("sufficiency")).isEqualTo("SUFFICIENT");

        RunExecutionResult alwaysInsufficient = executeCorrectiveRagLoop(10);
        assertThat(alwaysInsufficient.finalState().get("retry_count")).isEqualTo(3);
        assertThat(alwaysInsufficient.finalState().get("final_answer")).isInstanceOf(Map.class);
    }

    private static RunExecutionResult executeCorrectiveRagLoop(int insufficientRounds) {
        GraphSpec spec = BuiltInRagGraphBootstrap.defaultCorrectiveRagSpec(TestProperties.ragExecution());
        DeclarativeGraphCompiler compiler =
                new DeclarativeGraphCompiler(
                        new CelExpressionEngine(), new DeclarativeNodeActionRegistry(List.of()));
        CompileResult compiled =
                compiler.compile(
                        BuiltInRagGraphBootstrap.RAG_GRAPH_VERSION_ID,
                        spec,
                        GraphReferenceLookup.permissive(),
                        true);
        CompiledGraph base = compiled.compiledGraph();

        AtomicInteger gradeCalls = new AtomicInteger();
        Map<String, NodeDefinition> nodes = new LinkedHashMap<>(base.nodes());
        nodes.put(
                "query_rewrite",
                new ActionNodeDefinition(
                        "query_rewrite",
                        (s, c) -> new StateUpdate(Map.of("rewritten_queries", Map.of("queries", List.of("年假天数")))),
                        Set.of(),
                        CapabilityPolicy.defaults()));
        nodes.put(
                "retrieve_hybrid",
                new ActionNodeDefinition(
                        "retrieve_hybrid",
                        (s, c) ->
                                new StateUpdate(
                                        Map.of(
                                                "raw_candidates",
                                                Map.of("round", gradeCalls.get() + 1, "query_results", List.of()),
                                                "retry_count",
                                                1)),
                        Set.of(),
                        CapabilityPolicy.defaults()));
        nodes.put(
                "rerank_and_pack",
                new ActionNodeDefinition(
                        "rerank_and_pack",
                        (s, c) -> new StateUpdate(Map.of("reranked_evidence", Map.of("items", List.of()))),
                        Set.of(),
                        CapabilityPolicy.defaults()));
        nodes.put(
                "grade_evidence",
                new ActionNodeDefinition(
                        "grade_evidence",
                        (s, c) -> {
                            int call = gradeCalls.incrementAndGet();
                            String suff = call <= insufficientRounds ? "INSUFFICIENT" : "SUFFICIENT";
                            return new StateUpdate(
                                    Map.of(
                                            "evidence_assessment",
                                            Map.of(
                                                    "sufficiency", suff,
                                                    "missing_aspects", List.of(),
                                                    "retry_guidance", "")));
                        },
                        Set.of(),
                        CapabilityPolicy.defaults()));
        nodes.put(
                "synthesize_answer",
                new ActionNodeDefinition(
                        "synthesize_answer",
                        (s, c) ->
                                new StateUpdate(
                                        Map.of(
                                                "final_answer",
                                                Map.of(
                                                        "answer", "测试综合回答",
                                                        "sufficiency", "SUFFICIENT",
                                                        "citations", List.of(),
                                                        "diagnostics", Map.of("rounds", gradeCalls.get())))),
                        Set.of(),
                        CapabilityPolicy.defaults()));

        CompiledGraph executable =
                new CompiledGraph(
                        base.graphVersionId(),
                        base.entryNode(),
                        nodes,
                        base.channels(),
                        base.edges(),
                        base.defaultPolicy(),
                        base.recursionLimit(),
                        base.irSha256(),
                        base.nodeDescriptors(),
                        base.edgeDescriptors());

        ExecutionIdentity identity =
                new ExecutionIdentity("ragrun_t", "ragthr_t", "ragbr_t", "test-worker", 1L, null, base.graphVersionId());
        ExecutionRuntimeContext runtimeCtx =
                new ExecutionRuntimeContext(
                        identity,
                        ExecutionLifecycle.forIdentity(identity),
                        new ExecutionSecurity(CapabilityPolicy.defaults(), StoreAccessContext.superAdmin("u1", "default")),
                        ExecutionResources.empty(identity),
                        new ExecutionObservability(GraphStreamSink.NOOP, new StepTelemetryCollector()),
                        Map.of());
        DefaultPregelRunner runner = new DefaultPregelRunner(GraphWorkerProperties.defaults());
        RunTrigger trigger =
                new RunTrigger.InitialInputTrigger("ragthr_t", "ragbr_t", null, Map.of("user_query", "年假几天"));
        return ExecutionRuntimeScope.supplyWith(
                runtimeCtx, () -> runner.execute(executable, trigger, new TestMemoryCheckpointer()));
    }

    private static final class TestMemoryCheckpointer implements Checkpointer {
        private final Map<String, LoadedCheckpoint> map = new ConcurrentHashMap<>();
        private volatile String latestId;

        @Override
        public void appendWrites(List<TaskWriteRecord> writes) {}

        @Override
        public void commitSuperstep(CompiledGraph graph, SuperstepCommitRequest req) {
            LoadedCheckpoint cp =
                    new LoadedCheckpoint(
                            req.threadId(),
                            req.checkpointNs(),
                            req.checkpointId(),
                            req.parentCheckpointId(),
                            req.graphVersionId(),
                            null,
                            req.superstep(),
                            CheckpointStatus.COMMITTED,
                            new LinkedHashMap<>(req.channelValues()),
                            new LinkedHashMap<>(req.channelVersions()),
                            new LinkedHashMap<>(req.versionsSeen()),
                            req.nextFrontier(),
                            Map.of());
            map.put(req.checkpointId(), cp);
            latestId = req.checkpointId();
        }

        @Override
        public void commitInterrupt(CompiledGraph graph, InterruptCommitRequest request) {}

        @Override
        public Optional<LoadedCheckpoint> loadCheckpoint(
                CompiledGraph graph, String threadId, String checkpointNs, String checkpointId) {
            return Optional.ofNullable(map.get(checkpointId));
        }

        @Override
        public Optional<LoadedCheckpoint> loadLatestCheckpoint(
                CompiledGraph graph, String threadId, String checkpointNs) {
            return latestId == null ? Optional.empty() : Optional.ofNullable(map.get(latestId));
        }

        @Override
        public List<CheckpointWriteEntity> loadWrites(
                String threadId, String checkpointNs, String targetCheckpointId) {
            return List.of();
        }

        @Override
        public List<CheckpointWriteEntity> loadWritesByRunAndSuperstep(
                String runId, String checkpointNs, int superstep) {
            return List.of();
        }
    }

    @Test
    void clampIntOptionClampsLongOverflowToRangeMax() {
        int clamped =
                KnowledgeRetrieveSupport.clampIntOption(
                        Map.of("limit", 4_294_967_297L),
                        "limit",
                        5,
                        new KnowledgeRetrieveSupport.IntRange(1, 20));
        assertThat(clamped).isEqualTo(20);
    }
}
