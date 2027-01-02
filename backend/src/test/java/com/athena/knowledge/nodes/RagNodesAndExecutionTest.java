package com.athena.knowledge.nodes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.common.execution.ExecutionControl;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.DataBoundary;
import com.athena.common.store.StoreAccessContext;
import com.athena.config.TestProperties;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.OtlpTracingProperties;
import com.athena.config.properties.RagExecutionProperties;
import com.athena.conversation.nodes.LlmNodeExecutor;
import com.athena.conversation.nodes.LlmNodeRuntime;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.NodeTaskAddress;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.runtime.ExecutionIdentity;
import com.athena.graph.runtime.ExecutionLifecycle;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.knowledge.controller.AdminRagEvalController;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.knowledge.service.KnowledgeSearchService.AccessCheckMode;
import com.athena.knowledge.service.KnowledgeSearchService.RecallResult;
import com.athena.knowledge.service.KnowledgeSearchService.RerankPackRequest;
import com.athena.knowledge.service.KnowledgeSearchService.RerankPackResult;
import com.athena.knowledge.service.RagGraphModels.RagExecuteRequest;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.web.DomainException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

class RagNodesAndExecutionTest {

    @Test
    @SuppressWarnings("unchecked")
    void retrieveNodePropagatesExecutionRuntimeScopeAndHandlesErrors() {
        List<Boolean> scopePresent = new CopyOnWriteArrayList<>();
        List<List<String>> requestedBaseLists = new CopyOnWriteArrayList<>();
        KnowledgeSearchService stubSearch =
                new KnowledgeSearchService(
                        null,
                        null,
                        null,
                        null,
                        null,
                        new TokenCounter(),
                        KnowledgeWorkerProperties.defaults(),
                        null,
                        null,
                        null) {
                    @Override
                    public Optional<List<String>> resolveSearchableBaseIds(
                            String ownerId, String projectId, List<String> requestedBaseIds) {
                        return Optional.of(List.of("kb_allowed", "kb_denied"));
                    }

                    @Override
                    public RecallResult retrieveCandidates(
                            String ownerId,
                            List<String> baseIds,
                            String query,
                            int candidateLimit,
                            AccessCheckMode accessCheckMode) {
                        scopePresent.add(ExecutionRuntimeScope.currentOptional().isPresent());
                        requestedBaseLists.add(baseIds);
                        if ("fail_query".equals(query)) {
                            throw new IllegalStateException("qdrant down");
                        }
                        return new RecallResult(
                                List.of(
                                        new SearchHit(
                                                "c1",
                                                "d1",
                                                "v1",
                                                "Title",
                                                "Content for " + query,
                                                List.of(),
                                                List.of("vector"),
                                                0.9,
                                                0,
                                                List.of("c1"),
                                                "kb_allowed")),
                                baseIds,
                                List.of("vector"),
                                List.of(),
                                5L);
                    }
                };

        io.micrometer.core.instrument.simple.SimpleMeterRegistry retrieveMetrics =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        KnowledgeRetrieveNodeHandlerProvider provider =
                new KnowledgeRetrieveNodeHandlerProvider(
                        stubSearch,
                        TestProperties.ragExecution(),
                        meterProvider(retrieveMetrics));
        NodeSpec spec =
                new NodeSpec(
                        "retrieve_hybrid",
                        KnowledgeRetrieveNodeHandlerProvider.NODE_TYPE,
                        "retrieve",
                        Map.of(
                                "queries_expr",
                                "state.rewritten_queries",
                                "output_channel",
                                "raw_candidates",
                                "increment_channel",
                                "retry_count"),
                        null,
                        List.of());
        NodeAction action = provider.create(spec, new CelExpressionEngine());

        CapabilityPolicy policy =
                CapabilityPolicy.defaults()
                        .withDataBoundary(new DataBoundary(Set.of("kb_allowed"), null));
        ExecutionIdentity identity =
                new ExecutionIdentity("run_1", "thr_1", "br_1", "rag", 1L, null, "gv_1");
        ExecutionSecurity security =
                new ExecutionSecurity(policy, StoreAccessContext.superAdmin("u1", "default"));
        ExecutionResources resources = ExecutionResources.empty(identity);
        ExecutionObservability observability = new ExecutionObservability(GraphStreamSink.NOOP, null);
        ExecutionRuntimeContext runtimeCtx =
                new ExecutionRuntimeContext(
                        identity,
                        ExecutionLifecycle.forIdentity(identity),
                        security,
                        resources,
                        observability,
                        Map.of(KnowledgeSearchService.class, stubSearch));

        NodeStateView state =
                new SimpleNodeStateView(
                        Map.of("rewritten_queries", List.of("ok_query", "fail_query")),
                        Map.of("owner_id", "u1", "user_query", "original"));
        NodeTaskAddress address =
                new NodeTaskAddress("thr_1", "run_1", "rag", null, "retrieve_hybrid", 0);
        NodeContext ctx =
                new NodeContext(
                        address,
                        Map.of(),
                        () -> false,
                        security,
                        resources,
                        observability,
                        Map.of(KnowledgeSearchService.class, stubSearch));

        StateUpdate update =
                (StateUpdate)
                        ExecutionRuntimeScope.supplyWith(
                                runtimeCtx, () -> action.execute(state, ctx));

        assertThat(scopePresent).containsExactly(true, true);
        assertThat(requestedBaseLists)
                .allSatisfy(list -> assertThat(list).containsExactly("kb_allowed"));
        Map<String, Object> payload =
                (Map<String, Object>) update.writes().get("raw_candidates");
        assertThat(payload.get("searched_base_ids")).isEqualTo(List.of("kb_allowed"));
        List<Map<String, Object>> queryResults =
                (List<Map<String, Object>>) payload.get("query_results");
        assertThat(queryResults).hasSize(2);
        assertThat((List<String>) queryResults.get(1).get("degraded_reasons"))
                .containsExactly("knowledge_search_unavailable");
        assertThat(update.writes().get("retry_count")).isEqualTo(1);
        assertThat(
                        retrieveMetrics
                                .find("athena.knowledge.retrieve.queries")
                                .tag("outcome", "success")
                                .counter()
                                .count())
                .isEqualTo(1.0);
        assertThat(
                        retrieveMetrics
                                .find("athena.knowledge.retrieve.queries")
                                .tag("outcome", "failure")
                                .counter()
                                .count())
                .isEqualTo(1.0);
        assertThat(retrieveMetrics.find("athena.knowledge.retrieve.in_flight").gauge().value())
                .isEqualTo(0.0);
    }

    @Test
    void rerankAndPackDoesNotFilterRrfScoresWhenRerankDisabled() {
        KnowledgeSearchService service =
                new KnowledgeSearchService(
                        null,
                        null,
                        null,
                        null,
                        null,
                        new TokenCounter(),
                        KnowledgeWorkerProperties.defaults(),
                        null,
                        null,
                        null);
        SearchHit hit =
                new SearchHit(
                        "c1",
                        "d1",
                        "v1",
                        "Doc",
                        "Relevant content",
                        List.of(),
                        List.of("vector"),
                        0.9,
                        0,
                        List.of("c1"),
                        "kb1");

        RerankPackResult result =
                service.rerankAndPack(
                        new RerankPackRequest(
                                "query",
                                List.of(List.of(hit)),
                                5,
                                2000,
                                false,
                                Double.valueOf(0.82),
                                true,
                                List.of("vector"),
                                List.<String>of()));

        assertThat(result.rerankApplied()).isFalse();
        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().getFirst().chunkId()).isEqualTo("c1");
    }

    @Test
    void adminRagEvalControllerRejectsNonSuperAdmin() {
        AdminRagEvalController controller = new AdminRagEvalController(null);
        MockHttpServletRequest request = new MockHttpServletRequest();
        Instant now = Instant.now();
        AuthUser regularUser =
                new AuthUser(
                        "u_reg",
                        "regular@example.com",
                        "Regular",
                        UserStatus.ACTIVE,
                        UserRole.DEPT_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now);
        request.setAttribute(
                AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                new AuthContext(regularUser, "sess_1"));

        RagExecuteRequest body =
                new RagExecuteRequest(null, null, "hello", null, null, null, null, null);
        assertThatThrownBy(() -> controller.execute(request, null, body))
                .isInstanceOf(DomainException.class)
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @SuppressWarnings("unchecked")
    void llmNodeExecutorParsesJsonFromMarkdownFenceAndFallsBackOnInvalidJson() {
        AtomicReference<LlmRequest> capturedRequest = new AtomicReference<>();
        AtomicReference<String> llmOutput =
                new AtomicReference<>("```json\n{\"queries\":[\"q1\",\"q2\"]}\n```");

        LlmClient stubClient =
                new LlmClient() {
                    @Override
                    public Duration getCancelPollInterval() {
                        return Duration.ofMillis(100);
                    }

                    @Override
                    public LlmCompleteResult complete(
                            RuntimeModelProfile runtime, LlmRequest request) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public LlmStreamResult stream(
                            RuntimeModelProfile profile,
                            LlmRequest request,
                            LlmStreamListener listener,
                            ExecutionControl control) {
                        capturedRequest.set(request);
                        return new LlmStreamResult(
                                llmOutput.get(),
                                "",
                                List.of(),
                                LlmFinishReason.STOP,
                                new LlmUsage(10, 5, 15, 0));
                    }
                };
        ModelProfileService stubProfileService =
                new ModelProfileService(
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        (com.athena.config.properties.McpProperties) null,
                        LlmProperties.defaults(),
                        Clock.systemUTC()) {
                    @Override
                    public RuntimeModelProfile resolveRuntimeCredentials(String profileId) {
                        return new RuntimeModelProfile(
                                profileId,
                                "test",
                                "prov_1",
                                LlmProtocol.CHAT_COMPLETIONS,
                                "http://localhost",
                                "key",
                                "gpt",
                                "gpt",
                                128000,
                                TokenizerEncoding.CL100K_BASE,
                                false,
                                true,
                                false,
                                4096,
                                30,
                                1,
                                60,
                                null,
                                null,
                                false,
                                1);
                    }
                };

        NodeSpec spec =
                new NodeSpec(
                        "query_rewrite",
                        "llm_node",
                        "rewrite",
                        Map.of(
                                "system_prompt_inline",
                                "Rewrite query.",
                                "input_channels",
                                List.of("user_query", "evidence_assessment"),
                                "output_channel",
                                "rewritten_queries",
                                "output_schema",
                                Map.of("type", "object"),
                                "stream_enabled",
                                false),
                        null,
                        List.of());
        NodeAction action = LlmNodeExecutor.create(spec);
        ExecutionIdentity identity =
                new ExecutionIdentity("run_llm", "thr_1", "br_1", "rag", 1L, null, "gv_1");
        LlmNodeRuntime runtime =
                new LlmNodeRuntime(null, "prof_1", stubClient, stubProfileService, null);
        NodeTaskAddress address =
                new NodeTaskAddress("thr_1", "run_llm", "rag", null, "query_rewrite", 0);
        NodeContext ctx =
                new NodeContext(
                        address,
                        Map.of(),
                        () -> false,
                        new ExecutionSecurity(
                                CapabilityPolicy.defaults(),
                                StoreAccessContext.superAdmin("u1", "default")),
                        ExecutionResources.empty(identity),
                        new ExecutionObservability(GraphStreamSink.NOOP, null),
                        Map.of(LlmNodeRuntime.class, runtime));
        NodeStateView state =
                new SimpleNodeStateView(
                        Map.of(
                                "user_query", "报销流程",
                                "evidence_assessment", Map.of("sufficiency", "INSUFFICIENT")),
                        Map.of());

        StateUpdate parsedUpdate = (StateUpdate) action.execute(state, ctx);
        assertThat(capturedRequest.get().messages()).hasSizeGreaterThanOrEqualTo(2);
        Map<String, Object> parsed =
                (Map<String, Object>) parsedUpdate.writes().get("rewritten_queries");
        assertThat(parsed.get("queries")).isEqualTo(List.of("q1", "q2"));

        llmOutput.set("{invalid-json");
        StateUpdate fallbackUpdate = (StateUpdate) action.execute(state, ctx);
        assertThat(fallbackUpdate.writes().get("rewritten_queries")).isEqualTo("{invalid-json");
    }

    @Test
    @SuppressWarnings("unchecked")
    void retrieveNodeRejectsMissingStoreAccessContextEvenWhenInputContainsOwnerId() {
        KnowledgeSearchService stubSearch =
                new KnowledgeSearchService(
                        null,
                        null,
                        null,
                        null,
                        null,
                        new TokenCounter(),
                        KnowledgeWorkerProperties.defaults(),
                        null,
                        null,
                        null);
        KnowledgeRetrieveNodeHandlerProvider provider =
                new KnowledgeRetrieveNodeHandlerProvider(
                        stubSearch, TestProperties.ragExecution(), meterProvider(null));
        NodeSpec spec =
                new NodeSpec(
                        "retrieve_hybrid",
                        KnowledgeRetrieveNodeHandlerProvider.NODE_TYPE,
                        "retrieve",
                        Map.of(
                                "output_channel",
                                "raw_candidates",
                                "increment_channel",
                                "retry_count"),
                        null,
                        List.of());
        NodeAction action = provider.create(spec, new CelExpressionEngine());
        ExecutionIdentity identity =
                new ExecutionIdentity("run_no_actor", "thr_1", "br_1", "rag", 1L, null, "gv_1");
        NodeContext ctx =
                new NodeContext(
                        new NodeTaskAddress("thr_1", "run_no_actor", "rag", null, "retrieve_hybrid", 0),
                        Map.of(),
                        () -> false,
                        new ExecutionSecurity(CapabilityPolicy.defaults(), null),
                        ExecutionResources.empty(identity),
                        new ExecutionObservability(GraphStreamSink.NOOP, null),
                        Map.of(KnowledgeSearchService.class, stubSearch));
        NodeStateView state =
                new SimpleNodeStateView(
                        Map.of("user_query", "报销流程"),
                        Map.of("owner_id", "forged_owner_id", "user_query", "报销流程"));

        StateUpdate update = (StateUpdate) action.execute(state, ctx);
        Map<String, Object> payload = (Map<String, Object>) update.writes().get("raw_candidates");
        assertThat((List<String>) payload.get("degraded_reasons"))
                .containsExactly("owner_id_missing");
        assertThat(payload.get("unrecoverable")).isEqualTo(true);
        assertThat(update.writes().get("retry_count")).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rerankNodeMergesRoundsClampsOptionsAndSkipsInvalidLocator() {
        KnowledgeSearchService stubSearch =
                new KnowledgeSearchService(
                        null,
                        null,
                        null,
                        null,
                        null,
                        new TokenCounter(),
                        KnowledgeWorkerProperties.defaults(),
                        null,
                        null,
                        null);
        io.micrometer.core.instrument.simple.SimpleMeterRegistry rerankMetrics =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        KnowledgeRerankNodeHandlerProvider provider =
                new KnowledgeRerankNodeHandlerProvider(
                        stubSearch,
                        TestProperties.ragExecution(),
                        meterProvider(rerankMetrics));
        NodeSpec spec =
                new NodeSpec(
                        "rerank_and_pack",
                        KnowledgeRerankNodeHandlerProvider.NODE_TYPE,
                        "rerank",
                        Map.of(
                                "query_expr",
                                "state.missing_channel.expr()",
                                "candidates_channel",
                                "raw_candidates",
                                "top_k",
                                6,
                                "rerank_enabled",
                                false,
                                "merge_adjacent",
                                true,
                                "context_budget_tokens",
                                2000,
                                "output_channel",
                                "reranked_evidence"),
                        null,
                        List.of());
        NodeAction action = provider.create(spec, new CelExpressionEngine());

        Map<String, Object> round1 =
                Map.of(
                        "round",
                        1,
                        "searched_base_ids",
                        List.of("kb1"),
                        "query_results",
                        List.of(
                                Map.of(
                                        "channels",
                                        List.of("vector"),
                                        "hits",
                                        List.of(
                                                Map.of(
                                                        "chunk_id",
                                                        "c1",
                                                        "document_id",
                                                        "d1",
                                                        "version_id",
                                                        "v1",
                                                        "knowledge_base_id",
                                                        "kb1",
                                                        "title",
                                                        "Doc 1",
                                                        "text",
                                                        "First paragraph",
                                                        "chunk_ordinal",
                                                        0,
                                                        "retrieval_score",
                                                        0.8,
                                                        "locators",
                                                        List.of(Map.of("kind", "INVALID_KIND")))))));
        Map<String, Object> round2 =
                Map.of(
                        "round",
                        2,
                        "searched_base_ids",
                        List.of("kb1"),
                        "query_results",
                        List.of(
                                Map.of(
                                        "channels",
                                        List.of("keyword"),
                                        "hits",
                                        List.of(
                                                Map.of(
                                                        "chunk_id",
                                                        "c1",
                                                        "document_id",
                                                        "d1",
                                                        "version_id",
                                                        "v1",
                                                        "knowledge_base_id",
                                                        "kb1",
                                                        "title",
                                                        "Doc 1",
                                                        "text",
                                                        "First paragraph",
                                                        "chunk_ordinal",
                                                        0,
                                                        "retrieval_score",
                                                        0.7),
                                                Map.of(
                                                        "chunk_id",
                                                        "c2",
                                                        "document_id",
                                                        "d1",
                                                        "version_id",
                                                        "v1",
                                                        "knowledge_base_id",
                                                        "kb1",
                                                        "title",
                                                        "Doc 1",
                                                        "text",
                                                        "Second paragraph",
                                                        "chunk_ordinal",
                                                        1,
                                                        "retrieval_score",
                                                        0.6)))));

        NodeStateView state =
                new SimpleNodeStateView(
                        Map.of(
                                "user_query",
                                "报销流程",
                                "retry_count",
                                2,
                                "raw_candidates",
                                List.of(round1, round2)),
                        Map.of(
                                "retrieval_options",
                                Map.of(
                                        "top_k",
                                        100,
                                        "rerank_enabled",
                                        false,
                                        "score_threshold",
                                        Double.NaN)));
        ExecutionIdentity identity =
                new ExecutionIdentity("run_rr", "thr_1", "br_1", "rag", 1L, null, "gv_1");
        NodeContext ctx =
                new NodeContext(
                        new NodeTaskAddress("thr_1", "run_rr", "rag", null, "rerank_and_pack", 0),
                        Map.of(),
                        () -> false,
                        new ExecutionSecurity(
                                CapabilityPolicy.defaults(),
                                StoreAccessContext.superAdmin("u1", "default")),
                        ExecutionResources.empty(identity),
                        new ExecutionObservability(GraphStreamSink.NOOP, null),
                        Map.of(KnowledgeSearchService.class, stubSearch));

        StateUpdate update = (StateUpdate) action.execute(state, ctx);
        Map<String, Object> payload =
                (Map<String, Object>) update.writes().get("reranked_evidence");
        assertThat(payload.get("round")).isEqualTo(2);
        assertThat(payload.get("input_candidate_count")).isEqualTo(3);
        assertThat(payload.get("deduped_count")).isEqualTo(2);
        assertThat(payload.get("rerank_applied")).isEqualTo(false);
        assertThat((List<Map<String, Object>>) payload.get("items")).hasSize(1);
        var durationTimer =
                rerankMetrics
                        .find("athena.knowledge.rerank.duration")
                        .tag("rerank_applied", "false")
                        .timer();
        assertThat(durationTimer).isNotNull();
        assertThat(durationTimer.count()).isEqualTo(1L);
    }

    @Test
    void ragGraphExecutionServiceCompactsRawCandidatesRecordsMetricsAndExportsSpans()
            throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> receivedBody =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.CountDownLatch otlpLatch = new java.util.concurrent.CountDownLatch(1);
        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/public/otel/v1/traces",
                exchange -> {
                    receivedBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    java.nio.charset.StandardCharsets.UTF_8));
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                    otlpLatch.countDown();
                });
        server.start();
        try {
            int port = server.getAddress().getPort();
            io.micrometer.core.instrument.simple.SimpleMeterRegistry meterRegistry =
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            com.athena.tracing.OtlpTraceExporter exporter =
                    new com.athena.tracing.OtlpTraceExporter(
                            new OtlpTracingProperties(
                                    true,
                                    "http://127.0.0.1:" + port + "/api/public/otel/v1/traces",
                                    null,
                                    "athena-test",
                                    3000,
                                    64),
                            mapperProvider(),
                            meterProvider(meterRegistry));
            com.athena.graph.nodes.DeclarativeNodeActionRegistry echoRegistry =
                    new com.athena.graph.nodes.DeclarativeNodeActionRegistry(List.of());
            com.athena.graph.declarative.DeclarativeGraphCompiler compiler =
                    new com.athena.graph.declarative.DeclarativeGraphCompiler(
                            new CelExpressionEngine(), echoRegistry);
            com.athena.graph.core.CompiledGraph base =
                    compiler.compile(
                                    "gv_echo_1",
                                    BuiltInRagGraphBootstrap.defaultCorrectiveRagSpec(TestProperties.ragExecution()),
                                    com.athena.graph.declarative.GraphReferenceLookup.permissive(),
                                    true)
                            .compiledGraph();
            Map<String, com.athena.graph.core.NodeDefinition> nodes =
                    new java.util.LinkedHashMap<>(base.nodes());
            nodes.put(
                    "query_rewrite",
                    new com.athena.graph.core.ActionNodeDefinition(
                            "query_rewrite",
                            (s, c) ->
                                    new StateUpdate(
                                            Map.of("rewritten_queries", Map.of("queries", List.of("q")))),
                            Set.of(),
                            CapabilityPolicy.defaults()));
            nodes.put(
                    "retrieve_hybrid",
                    new com.athena.graph.core.ActionNodeDefinition(
                            "retrieve_hybrid",
                            (s, c) ->
                                    new StateUpdate(
                                            Map.of(
                                                    "raw_candidates",
                                                    Map.of(
                                                            "query_results",
                                                            List.of(
                                                                    Map.of(
                                                                            "hits",
                                                                            List.of(
                                                                                    Map.of(
                                                                                            "chunk_id",
                                                                                            "c1",
                                                                                            "text",
                                                                                            "secret body"))))),
                                                    "retry_count",
                                                    1)),
                            Set.of(),
                            CapabilityPolicy.defaults()));
            nodes.put(
                    "rerank_and_pack",
                    new com.athena.graph.core.ActionNodeDefinition(
                            "rerank_and_pack",
                            (s, c) ->
                                    new StateUpdate(
                                            Map.of("reranked_evidence", Map.of("items", List.of()))),
                            Set.of(),
                            CapabilityPolicy.defaults()));
            nodes.put(
                    "grade_evidence",
                    new com.athena.graph.core.ActionNodeDefinition(
                            "grade_evidence",
                            (s, c) ->
                                    new StateUpdate(
                                            Map.of(
                                                    "evidence_assessment",
                                                    Map.of("sufficiency", "SUFFICIENT"))),
                            Set.of(),
                            CapabilityPolicy.defaults()));
            nodes.put(
                    "synthesize_answer",
                    new com.athena.graph.core.ActionNodeDefinition(
                            "synthesize_answer",
                            (s, c) ->
                                    new StateUpdate(
                                            Map.of("final_answer", Map.of("answer", "ok"))),
                            Set.of(),
                            CapabilityPolicy.defaults()));
            com.athena.graph.core.CompiledGraph compiled =
                    new com.athena.graph.core.CompiledGraph(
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
            com.athena.graph.declarative.GraphVersionResolver stubResolver =
                    new com.athena.graph.declarative.GraphVersionResolver(
                            null, new CelExpressionEngine(), echoRegistry) {
                        @Override
                        public Optional<com.athena.graph.core.CompiledGraph> resolve(String slug) {
                            return "rag_echo_test".equals(slug)
                                    ? Optional.of(compiled)
                                    : Optional.empty();
                        }
                    };
            KnowledgeSearchService stubSearch =
                    new KnowledgeSearchService(
                            null,
                            null,
                            null,
                            null,
                            null,
                            new TokenCounter(),
                            KnowledgeWorkerProperties.defaults(),
                            null,
                            null,
                            null) {
                        @Override
                        public Optional<List<String>> resolveSearchableBaseIds(
                                String ownerId, String projectId, List<String> requestedBaseIds) {
                            return Optional.of(List.of());
                        }
                    };
            ModelProfileService stubProfileService =
                    new ModelProfileService(
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            (com.athena.config.properties.McpProperties) null,
                            LlmProperties.defaults(),
                            Clock.systemUTC()) {
                        @Override
                        public RuntimeModelProfile resolveRuntimeCredentials(String profileId) {
                            return new RuntimeModelProfile(
                                    profileId,
                                    "test",
                                    "prov_1",
                                    LlmProtocol.CHAT_COMPLETIONS,
                                    "http://localhost",
                                    "key",
                                    "gpt",
                                    "gpt",
                                    128000,
                                    TokenizerEncoding.CL100K_BASE,
                                    false,
                                    true,
                                    false,
                                    4096,
                                    30,
                                    1,
                                    60,
                                    null,
                                    null,
                                    false,
                                    1);
                        }
                    };
            com.athena.knowledge.service.RagGraphExecutionService execService =
                    new com.athena.knowledge.service.RagGraphExecutionService(
                            stubResolver,
                            stubSearch,
                            null,
                            null,
                            stubProfileService,
                            exporter,
                            com.athena.config.properties.GraphWorkerProperties.defaults(),
                            TestProperties.ragExecution(),
                            meterProvider(meterRegistry));
            try {
                Instant now = Instant.now();
                AuthContext admin =
                        new AuthContext(
                                new AuthUser(
                                        "u_admin",
                                        "admin@example.com",
                                        "Admin",
                                        UserStatus.ACTIVE,
                                        UserRole.SUPER_ADMIN,
                                        AuthProvider.LOCAL,
                                        null,
                                        null,
                                        now,
                                        now),
                                "sess_admin");

                assertThatThrownBy(
                                () ->
                                        execService.execute(
                                                admin,
                                                null,
                                                new RagExecuteRequest(
                                                        "missing_graph",
                                                        null,
                                                        "q",
                                                        null,
                                                        null,
                                                        "prof_1",
                                                        null,
                                                        null)))
                        .isInstanceOf(DomainException.class)
                        .extracting(e -> ((DomainException) e).getStatus())
                        .isEqualTo(HttpStatus.NOT_FOUND);

                var compacted =
                        execService.execute(
                                admin,
                                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                                new RagExecuteRequest(
                                        "rag_echo_test",
                                        null,
                                        "hello",
                                        null,
                                        null,
                                        "prof_1",
                                        null,
                                        false));
                assertThat(compacted.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
                assertThat(compacted.corpusFingerprint()).isNotBlank();
                assertThat(String.valueOf(compacted.ragTrace().get("raw_candidates")))
                        .doesNotContain("secret body");
                assertThat(
                                meterRegistry
                                        .find("athena.rag.graph.execute")
                                        .tag("status", "completed")
                                        .timer())
                        .isNotNull();
                assertThat(otlpLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(receivedBody.get()).contains("rag_graph.execute");

                var full =
                        execService.execute(
                                admin,
                                null,
                                new RagExecuteRequest(
                                        "rag_echo_test",
                                        null,
                                        "hello",
                                        null,
                                        null,
                                        "prof_1",
                                        null,
                                        true));
                assertThat(String.valueOf(full.ragTrace().get("raw_candidates")))
                        .contains("secret body");
            } finally {
                execService.shutdown();
                exporter.close();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void ragGraphExecutionServiceEnforcesBusyAndTimeoutAndHoldsPermitUntilTaskFinishes()
            throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> receivedBody =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.CountDownLatch otlpLatch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch taskStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseTask = new java.util.concurrent.CountDownLatch(1);
        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/public/otel/v1/traces",
                exchange -> {
                    receivedBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    java.nio.charset.StandardCharsets.UTF_8));
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                    otlpLatch.countDown();
                });
        server.start();
        try {
            int port = server.getAddress().getPort();
            io.micrometer.core.instrument.simple.SimpleMeterRegistry meterRegistry =
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            com.athena.tracing.OtlpTraceExporter exporter =
                    new com.athena.tracing.OtlpTraceExporter(
                            new OtlpTracingProperties(
                                    true,
                                    "http://127.0.0.1:" + port + "/api/public/otel/v1/traces",
                                    null,
                                    "athena-timeout-test",
                                    3000,
                                    16),
                            mapperProvider(),
                            meterProvider(meterRegistry));
            com.athena.graph.nodes.DeclarativeNodeActionRegistry registry =
                    new com.athena.graph.nodes.DeclarativeNodeActionRegistry(List.of());
            com.athena.graph.declarative.DeclarativeGraphCompiler compiler =
                    new com.athena.graph.declarative.DeclarativeGraphCompiler(
                            new CelExpressionEngine(), registry);
            com.athena.graph.core.CompiledGraph base =
                    compiler.compile(
                                    "gv_slow_1",
                                    BuiltInRagGraphBootstrap.defaultCorrectiveRagSpec(TestProperties.ragExecution()),
                                    com.athena.graph.declarative.GraphReferenceLookup.permissive(),
                                    true)
                            .compiledGraph();
            Map<String, com.athena.graph.core.NodeDefinition> nodes =
                    new java.util.LinkedHashMap<>(base.nodes());
            nodes.put(
                    "query_rewrite",
                    new com.athena.graph.core.ActionNodeDefinition(
                            "query_rewrite",
                            (s, c) -> {
                                taskStarted.countDown();
                                try {
                                    releaseTask.await(5, java.util.concurrent.TimeUnit.SECONDS);
                                } catch (InterruptedException ignored) {
                                    // Keep waiting until explicitly released by test assertion.
                                    try {
                                        releaseTask.await(5, java.util.concurrent.TimeUnit.SECONDS);
                                    } catch (InterruptedException ignored2) {
                                        Thread.currentThread().interrupt();
                                    }
                                }
                                return new StateUpdate(
                                        Map.of("rewritten_queries", Map.of("queries", List.of("q"))));
                            },
                            Set.of(),
                            CapabilityPolicy.defaults()));
            com.athena.graph.core.CompiledGraph slowGraph =
                    new com.athena.graph.core.CompiledGraph(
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
            com.athena.graph.declarative.GraphVersionResolver resolver =
                    new com.athena.graph.declarative.GraphVersionResolver(
                            null, new CelExpressionEngine(), registry);
            resolver.registerCodeGraph(slowGraph);
            KnowledgeSearchService searchService =
                    new KnowledgeSearchService(
                            null,
                            null,
                            null,
                            null,
                            null,
                            new TokenCounter(),
                            KnowledgeWorkerProperties.defaults(),
                            null,
                            null,
                            null);
            ModelProfileService profileService =
                    new ModelProfileService(
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            (com.athena.config.properties.McpProperties) null,
                            LlmProperties.defaults(),
                            Clock.systemUTC()) {
                        @Override
                        public RuntimeModelProfile resolveRuntimeCredentials(String profileId) {
                            return new RuntimeModelProfile(
                                    profileId,
                                    "test",
                                    "prov_1",
                                    LlmProtocol.CHAT_COMPLETIONS,
                                    "http://localhost",
                                    "key",
                                    "gpt",
                                    "gpt",
                                    128000,
                                    TokenizerEncoding.CL100K_BASE,
                                    false,
                                    true,
                                    false,
                                    4096,
                                    30,
                                    1,
                                    60,
                                    null,
                                    null,
                                    false,
                                    1);
                        }
                    };
            RagExecutionProperties shortProps =
                    new RagExecutionProperties(
                            1L,
                            1,
                            5L,
                            4,
                            RagExecutionProperties.DEFAULT_CANDIDATE_LIMIT_PER_QUERY,
                            RagExecutionProperties.DEFAULT_PARALLEL_QUERIES,
                            RagExecutionProperties.DEFAULT_TOP_K,
                            RagExecutionProperties.DEFAULT_CONTEXT_BUDGET_TOKENS,
                            RagExecutionProperties.DEFAULT_BUILTIN_SUBAGENT_MAX_ITERATIONS,
                            RagExecutionProperties.DEFAULT_BUILTIN_SUBAGENT_TIMEOUT_SECONDS,
                            RagExecutionProperties.DEFAULT_ORG_ID);
            com.athena.knowledge.service.RagGraphExecutionService execService =
                    new com.athena.knowledge.service.RagGraphExecutionService(
                            resolver,
                            searchService,
                            null,
                            null,
                            profileService,
                            exporter,
                            com.athena.config.properties.GraphWorkerProperties.defaults(),
                            shortProps,
                            meterProvider(meterRegistry));
            try {
                Instant now = Instant.now();
                AuthContext admin =
                        new AuthContext(
                                new AuthUser(
                                        "u_admin",
                                        "admin@example.com",
                                        "Admin",
                                        UserStatus.ACTIVE,
                                        UserRole.SUPER_ADMIN,
                                        AuthProvider.LOCAL,
                                        null,
                                        null,
                                        now,
                                        now),
                                "sess_admin");
                RagExecuteRequest req =
                        new RagExecuteRequest(
                                null,
                                "gv_slow_1",
                                "hello",
                                List.of(),
                                null,
                                "prof_1",
                                null,
                                false);
                assertThatThrownBy(() -> execService.execute(admin, null, req))
                        .isInstanceOf(DomainException.class)
                        .satisfies(
                                e -> {
                                    DomainException de = (DomainException) e;
                                    assertThat(de.getStatus())
                                            .isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                                    assertThat(de.getCode()).isEqualTo("rag_execution_timeout");
                                });
                assertThat(taskStarted.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(execService.inFlightExecutions()).isEqualTo(1);
                assertThatThrownBy(() -> execService.execute(admin, null, req))
                        .isInstanceOf(DomainException.class)
                        .satisfies(
                                e -> {
                                    DomainException de = (DomainException) e;
                                    assertThat(de.getStatus())
                                            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                                    assertThat(de.getCode()).isEqualTo("rag_execution_busy");
                                });
                assertThat(otlpLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(receivedBody.get())
                        .contains("STATUS_CODE_ERROR")
                        .contains("rag_execution_timeout");
                releaseTask.countDown();
                long deadline = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < deadline
                        && execService.inFlightExecutions() > 0) {
                    Thread.sleep(20);
                }
                assertThat(execService.inFlightExecutions()).isEqualTo(0);
            } finally {
                releaseTask.countDown();
                execService.shutdown();
                exporter.close();
            }
        } finally {
            server.stop(0);
        }
    }

    private static org.springframework.beans.factory.ObjectProvider<
                    io.micrometer.core.instrument.MeterRegistry>
            meterProvider(@org.springframework.lang.Nullable io.micrometer.core.instrument.MeterRegistry registry) {
        org.springframework.beans.factory.support.StaticListableBeanFactory factory =
                new org.springframework.beans.factory.support.StaticListableBeanFactory();
        if (registry != null) {
            factory.addBean("meterRegistry", registry);
        }
        return factory.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class);
    }

    @Test
    void retrieveSupportFallsBackToUserQueryWhenRewrittenQueryIsUnstructuredText() {
        List<String> resolved =
                com.athena.knowledge.nodes.KnowledgeRetrieveSupport.resolveQueries(
                        "state.rewritten_queries",
                        Map.of(
                                "rewritten_queries", "```json\n{\"queries\": [bad]}\n```",
                                "user_query", "年假天数规定"),
                        Map.of(),
                        new CelExpressionEngine(),
                        new com.athena.knowledge.nodes.KnowledgeRetrieveSupport.LogMeta(
                                "run_fb", "retrieve_hybrid"));
        assertThat(resolved).containsExactly("年假天数规定");
    }

    private static org.springframework.beans.factory.ObjectProvider<
                    com.fasterxml.jackson.databind.ObjectMapper>
            mapperProvider() {
        org.springframework.beans.factory.support.StaticListableBeanFactory factory =
                new org.springframework.beans.factory.support.StaticListableBeanFactory();
        factory.addBean("objectMapper", new com.fasterxml.jackson.databind.ObjectMapper());
        return factory.getBeanProvider(com.fasterxml.jackson.databind.ObjectMapper.class);
    }

    private record SimpleNodeStateView(Map<String, Object> snapshot, Map<String, Object> inputPayload)
            implements NodeStateView {

        @Override
        public Object get(String channelName) {
            return snapshot.get(channelName);
        }

        @Override
        public <T> T get(String channelName, Class<T> type) {
            Object value = snapshot.get(channelName);
            return value == null ? null : type.cast(value);
        }

        @Override
        public long versionOf(String channelName) {
            return snapshot.containsKey(channelName) ? 1L : 0L;
        }
    }
}
