package com.athena.knowledge.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.properties.RerankProperties;
import com.athena.knowledge.client.RemoteRerankClient;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.knowledge.service.KnowledgeSearchService.RerankPackRequest;
import com.athena.knowledge.service.KnowledgeSearchService.RerankPackResult;
import com.athena.llm.client.TokenCounter;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

class AdminRagEvalControllerIntegrationTest {

    @Test
    void enforcesAuthRoleAndBeanValidationOnExecuteEndpoint() throws Exception {
        MockMvc mvc = buildMockMvc(new AdminRagEvalController(null));

        // 401 未认证
        mvc.perform(
                        post("/api/v1/admin/graphs/rag/execute")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"user_query\":\"年假天数\"}"))
                .andExpect(status().isUnauthorized());

        // 403 非超级管理员
        AuthContext deptAdmin = authContext("usr_dept", UserRole.DEPT_ADMIN);
        mvc.perform(
                        post("/api/v1/admin/graphs/rag/execute")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, deptAdmin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"user_query\":\"年假天数\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("super_admin_required"));

        // 422 空查询
        AuthContext superAdmin = authContext("usr_super", UserRole.SUPER_ADMIN);
        mvc.perform(
                        post("/api/v1/admin/graphs/rag/execute")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, superAdmin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"user_query\":\"   \"}"))
                .andExpect(status().isUnprocessableEntity());

        // 422 知识库列表超过 20 项
        String tooManyKbIds =
                IntStream.range(0, 21)
                        .mapToObj(i -> "\"kb_" + i + "\"")
                        .reduce((a, b) -> a + "," + b)
                        .orElse("");
        mvc.perform(
                        post("/api/v1/admin/graphs/rag/execute")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, superAdmin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"user_query\":\"年假天数\",\"knowledge_base_ids\":["
                                                + tooManyKbIds
                                                + "]}"))
                .andExpect(status().isUnprocessableEntity());

        // 422 知识库列表包含空白元素
        mvc.perform(
                        post("/api/v1/admin/graphs/rag/execute")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, superAdmin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"user_query\":\"年假天数\",\"knowledge_base_ids\":[\"kb_1\",\"  \"]}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void rerankPackerSupportsRemoteRerankThresholdFilterAndHttp500Fallback() throws Exception {
        AtomicInteger statusToReturn = new AtomicInteger(200);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/rerank",
                exchange -> {
                    int status = statusToReturn.get();
                    byte[] body =
                            status == 200
                                    ? """
                                      {"results":[
                                        {"index":1,"relevance_score":2.0},
                                        {"index":0,"relevance_score":-2.0}
                                      ]}
                                      """
                                            .getBytes(StandardCharsets.UTF_8)
                                    : "upstream error".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(status, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        try {
            int port = server.getAddress().getPort();
            RerankProperties props =
                    new RerankProperties(
                            "http://127.0.0.1:" + port + "/rerank",
                            "",
                            "bge-reranker-test",
                            20,
                            0.5,
                            RerankProperties.ScoreNormalization.SIGMOID,
                            2.0,
                            1);
            RemoteRerankClient rerankClient =
                    new RemoteRerankClient(
                            props,
                            new okhttp3.OkHttpClient(),
                            new org.springframework.beans.factory.support.StaticListableBeanFactory()
                                    .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
            KnowledgeSearchService searchService =
                    new KnowledgeSearchService(
                            null,
                            null,
                            null,
                            null,
                            null,
                            new TokenCounter(),
                            com.athena.config.properties.KnowledgeWorkerProperties.defaults(),
                            rerankClient,
                            null,
                            null);
            List<SearchHit> candidates =
                    List.of(
                            new SearchHit(
                                    "c1",
                                    "d1",
                                    "v1",
                                    "低分文档",
                                    "无关内容",
                                    List.<ChunkLocator>of(),
                                    List.of("vector"),
                                    0.4,
                                    0,
                                    List.of("c1"),
                                    "kb_1"),
                            new SearchHit(
                                    "c2",
                                    "d1",
                                    "v1",
                                    "高分文档",
                                    "年假五天规定",
                                    List.<ChunkLocator>of(),
                                    List.of("vector"),
                                    0.3,
                                    1,
                                    List.of("c2"),
                                    "kb_1"));

            RerankPackResult ok =
                    searchService.rerankAndPack(
                            new RerankPackRequest(
                                    "年假天数",
                                    List.of(candidates),
                                    5,
                                    2000,
                                    true,
                                    0.5,
                                    false,
                                    List.of("vector"),
                                    List.of("upstream_warn")));
            assertTrue(ok.rerankApplied());
            assertEquals(1, ok.hits().size());
            assertEquals("c2", ok.hits().getFirst().chunkId());
            assertTrue(ok.rerankDegradedReasons().isEmpty());
            assertTrue(ok.degradedReasons().contains("upstream_warn"));

            statusToReturn.set(500);
            RerankPackResult fallback =
                    searchService.rerankAndPack(
                            new RerankPackRequest(
                                    "年假天数",
                                    List.of(candidates),
                                    5,
                                    2000,
                                    true,
                                    0.5,
                                    false,
                                    List.of("vector"),
                                    List.of("upstream_warn")));
            assertFalse(fallback.rerankApplied());
            assertEquals(2, fallback.hits().size());
            assertEquals(List.of("rerank_unavailable"), fallback.rerankDegradedReasons());
            assertTrue(fallback.degradedReasons().contains("upstream_warn"));
            assertTrue(fallback.degradedReasons().contains("rerank_unavailable"));

            // 通过 KnowledgeRerankNodeHandlerProvider 验证重排降级指标仅计入 rerank_unavailable
            io.micrometer.core.instrument.simple.SimpleMeterRegistry rerankRegistry =
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            org.springframework.beans.factory.support.StaticListableBeanFactory rerankFactory =
                    new org.springframework.beans.factory.support.StaticListableBeanFactory();
            rerankFactory.addBean("meterRegistry", rerankRegistry);
            var rerankProvider =
                    new com.athena.knowledge.nodes.KnowledgeRerankNodeHandlerProvider(
                            searchService,
                            com.athena.config.TestProperties.ragExecution(),
                            rerankFactory.getBeanProvider(
                                    io.micrometer.core.instrument.MeterRegistry.class));
            var rerankSpec =
                    new com.athena.graph.declarative.GraphSpecModels.NodeSpec(
                            "rerank_test",
                            com.athena.graph.declarative.RagNodeContract.NODE_TYPE_KNOWLEDGE_RERANK,
                            "rerank",
                            java.util.Map.of(
                                    com.athena.graph.declarative.RagNodeContract.OPT_RERANK_ENABLED,
                                    true),
                            null,
                            null);
            var rerankAction =
                    rerankProvider.create(
                            rerankSpec,
                            new com.athena.graph.declarative.CelExpressionEngine());
            var rawCandidateRound =
                    java.util.Map.of(
                            "round",
                            1,
                            "query_results",
                            List.of(
                                    java.util.Map.of(
                                            "query",
                                            "年假天数",
                                            "channels",
                                            List.of("vector"),
                                            "degraded_reasons",
                                            List.of("upstream_warn"),
                                            "hits",
                                            List.of(
                                                    java.util.Map.of(
                                                            "chunk_id",
                                                            "c1",
                                                            "document_id",
                                                            "d1",
                                                            "version_id",
                                                            "v1",
                                                            "knowledge_base_id",
                                                            "kb_1",
                                                            "chunk_ordinal",
                                                            0,
                                                            "title",
                                                            "文档",
                                                            "text",
                                                            "年假五天",
                                                            "retrieval_score",
                                                            0.5,
                                                            "channels",
                                                            List.of("vector"))))));
            var rerankState =
                    new com.athena.graph.core.NodeStateView() {
                        @Override
                        public Object get(String channelName) {
                            return "raw_candidates".equals(channelName)
                                    ? List.of(rawCandidateRound)
                                    : null;
                        }

                        @Override
                        public <T> T get(String channelName, Class<T> type) {
                            return null;
                        }

                        @Override
                        public long versionOf(String channelName) {
                            return 0;
                        }

                        @Override
                        public java.util.Map<String, Object> inputPayload() {
                            return java.util.Map.of("user_query", "年假天数");
                        }

                        @Override
                        public java.util.Map<String, Object> snapshot() {
                            return java.util.Map.of("user_query", "年假天数");
                        }
                    };
            var identity =
                    new com.athena.graph.runtime.ExecutionIdentity(
                            "run_rr", "thr_rr", "br_rr", "worker-test", 1L, null, null);
            var nodeCtx =
                    new com.athena.graph.core.NodeContext(
                            new com.athena.graph.core.NodeTaskAddress(
                                    "thr_rr", "run_rr", "", "ckpt_1", "task_rr", 0),
                            java.util.Map.of(),
                            () -> false,
                            new com.athena.graph.runtime.ExecutionSecurity(
                                    com.athena.common.policy.CapabilityPolicy.defaults(),
                                    com.athena.common.store.StoreAccessContext.superAdmin(
                                            "u1", "default")),
                            com.athena.graph.runtime.ExecutionResources.empty(identity),
                            com.athena.graph.runtime.ExecutionObservability.noop(),
                            java.util.Map.of());
            rerankAction.execute(rerankState, nodeCtx);
            assertEquals(
                    1.0,
                    rerankRegistry
                            .find("athena.knowledge.rerank.degraded")
                            .tag("reason", "rerank_unavailable")
                            .counter()
                            .count());
            assertTrue(
                    rerankRegistry
                                    .find("athena.knowledge.rerank.degraded")
                                    .tag("reason", "upstream_warn")
                                    .counter()
                            == null);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retrieveNodeHandlesBusyAndTimeoutAndReleasesAllPermits() throws Exception {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        org.springframework.beans.factory.support.StaticListableBeanFactory factory =
                new org.springframework.beans.factory.support.StaticListableBeanFactory();
        factory.addBean("meterRegistry", registry);
        var props =
                new com.athena.config.properties.RagExecutionProperties(
                        4L,
                        1,
                        1L,
                        1,
                        com.athena.config.properties.RagExecutionProperties
                                .DEFAULT_CANDIDATE_LIMIT_PER_QUERY,
                        com.athena.config.properties.RagExecutionProperties
                                .DEFAULT_PARALLEL_QUERIES,
                        com.athena.config.properties.RagExecutionProperties.DEFAULT_TOP_K,
                        com.athena.config.properties.RagExecutionProperties
                                .DEFAULT_CONTEXT_BUDGET_TOKENS,
                        com.athena.config.properties.RagExecutionProperties
                                .DEFAULT_BUILTIN_SUBAGENT_MAX_ITERATIONS,
                        com.athena.config.properties.RagExecutionProperties
                                .DEFAULT_BUILTIN_SUBAGENT_TIMEOUT_SECONDS,
                        com.athena.config.properties.RagExecutionProperties.DEFAULT_ORG_ID);
        KnowledgeSearchService slowSearch =
                new KnowledgeSearchService(
                        null,
                        null,
                        null,
                        null,
                        null,
                        new TokenCounter(),
                        com.athena.config.properties.KnowledgeWorkerProperties.defaults(),
                        null,
                        null,
                        null) {
                    @Override
                    public java.util.Optional<List<String>> resolveSearchableBaseIds(
                            String ownerId, String projectId, List<String> requestedBaseIds) {
                        return java.util.Optional.of(List.of("kb_1"));
                    }

                    @Override
                    public KnowledgeSearchService.RecallResult retrieveCandidates(
                            String ownerId,
                            List<String> baseIds,
                            String query,
                            int candidateLimit,
                            KnowledgeSearchService.AccessCheckMode accessCheckMode) {
                        try {
                            Thread.sleep(2500L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return new KnowledgeSearchService.RecallResult(
                                List.of(), baseIds, List.of(), List.of(), 2500L);
                    }
                };
        var provider =
                new com.athena.knowledge.nodes.KnowledgeRetrieveNodeHandlerProvider(
                        slowSearch,
                        props,
                        factory.getBeanProvider(
                                io.micrometer.core.instrument.MeterRegistry.class));
        try {
            var spec =
                    new com.athena.graph.declarative.GraphSpecModels.NodeSpec(
                            "retrieve_test",
                            com.athena.graph.declarative.RagNodeContract
                                    .NODE_TYPE_KNOWLEDGE_RETRIEVE,
                            "retrieve",
                            java.util.Map.of(
                                    com.athena.graph.declarative.RagNodeContract.CFG_QUERIES_EXPR,
                                    "state.rewritten_queries",
                                    com.athena.graph.declarative.RagNodeContract
                                            .CFG_MAX_PARALLEL_QUERIES,
                                    2),
                            null,
                            null);
            var action =
                    provider.create(
                            spec, new com.athena.graph.declarative.CelExpressionEngine());
            var state =
                    new com.athena.graph.core.NodeStateView() {
                        @Override
                        public Object get(String channelName) {
                            return "rewritten_queries".equals(channelName)
                                    ? List.of("q_slow", "q_busy")
                                    : null;
                        }

                        @Override
                        public <T> T get(String channelName, Class<T> type) {
                            return null;
                        }

                        @Override
                        public long versionOf(String channelName) {
                            return 0;
                        }

                        @Override
                        public java.util.Map<String, Object> inputPayload() {
                            return java.util.Map.of("user_query", "q_slow");
                        }

                        @Override
                        public java.util.Map<String, Object> snapshot() {
                            return java.util.Map.of(
                                    "rewritten_queries", List.of("q_slow", "q_busy"));
                        }
                    };
            var identity =
                    new com.athena.graph.runtime.ExecutionIdentity(
                            "run_ret", "thr_ret", "br_ret", "worker-test", 1L, null, null);
            var ctx =
                    new com.athena.graph.core.NodeContext(
                            new com.athena.graph.core.NodeTaskAddress(
                                    "thr_ret", "run_ret", "", "ckpt_1", "task_ret", 0),
                            java.util.Map.of(),
                            () -> false,
                            new com.athena.graph.runtime.ExecutionSecurity(
                                    com.athena.common.policy.CapabilityPolicy.defaults(),
                                    com.athena.common.store.StoreAccessContext.superAdmin(
                                            "u1", "default")),
                            com.athena.graph.runtime.ExecutionResources.empty(identity),
                            com.athena.graph.runtime.ExecutionObservability.noop(),
                            java.util.Map.of());
            var update = (com.athena.graph.core.StateUpdate) action.execute(state, ctx);
            @SuppressWarnings("unchecked")
            var payload =
                    (java.util.Map<String, Object>)
                            update.writes()
                                    .get(
                                            com.athena.graph.declarative.RagNodeContract
                                                    .CHANNEL_RAW_CANDIDATES);
            @SuppressWarnings("unchecked")
            var queryResults = (List<java.util.Map<String, Object>>) payload.get("query_results");
            assertEquals(2, queryResults.size());
            assertEquals(
                    List.of("knowledge_search_timeout"),
                    queryResults.get(0).get("degraded_reasons"));
            assertEquals(
                    List.of("knowledge_search_busy"),
                    queryResults.get(1).get("degraded_reasons"));
            assertEquals(
                    1.0,
                    registry.find("athena.knowledge.retrieve.queries")
                            .tag("outcome", "timeout")
                            .counter()
                            .count());
            assertEquals(
                    1.0,
                    registry.find("athena.knowledge.retrieve.queries")
                            .tag("outcome", "busy")
                            .counter()
                            .count());

            long deadline = System.currentTimeMillis() + 3000;
            while (provider.inFlightRecallTasks() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
            }
            assertEquals(0, provider.inFlightRecallTasks());
        } finally {
            provider.shutdown();
        }
    }

    private static MockMvc buildMockMvc(AdminRagEvalController controller) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    private static AuthContext authContext(String id, UserRole role) {
        Instant now = Instant.parse("2026-12-06T10:00:00Z");
        return new AuthContext(
                new AuthUser(
                        id,
                        id + "@athena.local",
                        id,
                        UserStatus.ACTIVE,
                        role,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "sess_" + id);
    }
}
