package com.athena.knowledge.worker;


import com.athena.config.TestProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.athena.access.enums.VisibilityScope;
import com.athena.config.properties.QdrantProperties;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.security.enums.UserRole;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.RetrievalOptions;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class KnowledgeSearchHookImplTest {

    private static BuiltinExecutionContext ctx(String ownerId, List<String> kbIds) {
        return new BuiltinExecutionContext(
                ownerId, "ses_1", "proj_1", kbIds, null, RetrievalOptions.DEFAULT);
    }

    @Test
    void search_validatesContextQueryLimitAndExplicitEmptyBases() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_hook_val",
                env -> {
                    KnowledgeSearchHookImpl hook = env.searchHook();
                    assertThat(hook.search(null, Map.of("query", "hi")).errorCode())
                            .isEqualTo("tool_context_invalid");
                    assertThat(hook.search(ctx("  ", null), Map.of("query", "hi")).errorCode())
                            .isEqualTo("tool_context_invalid");
                    assertThat(hook.search(ctx("u1", null), Map.of()).errorCode())
                            .isEqualTo("tool_arguments_invalid");
                    assertThat(hook.search(ctx("u1", null), Map.of("query", "  ")).errorCode())
                            .isEqualTo("tool_arguments_invalid");
                    assertThat(
                                    hook.search(ctx("u1", null), Map.of("query", "ok", "limit", 1.5))
                                            .errorCode())
                            .isEqualTo("tool_arguments_invalid");
                    assertThat(
                                    hook.search(ctx("u1", null), Map.of("query", "ok", "limit", 0))
                                            .errorCode())
                            .isEqualTo("tool_arguments_invalid");
                    assertThat(
                                    hook.search(ctx("u1", null), Map.of("query", "ok", "limit", 9))
                                            .errorCode())
                            .isEqualTo("tool_arguments_invalid");
                    assertThat(hook.search(ctx("u1", List.of()), Map.of("query", "ok")).errorCode())
                            .isEqualTo("knowledge_unavailable");
                });
    }

    @Test
    void search_handlesEmptyResolutionAndScopeOverflow() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_hook_empty",
                env -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            env.jdbc(), "u1", UserRole.MEMBER, env.clock().instant());
                    KnowledgeSearchHookImpl hook = env.searchHook();

                    // 无可读知识库 -> knowledge_unavailable
                    assertThat(hook.search(ctx("u1", null), Map.of("query", "ok")).errorCode())
                            .isEqualTo("knowledge_unavailable");

                    // 显式指定超过上限的知识库数量 -> knowledge_scope_unavailable (DomainException 透传)
                    List<String> tooMany =
                            java.util.stream.IntStream.range(0, 25)
                                    .mapToObj(i -> "kb_" + i)
                                    .toList();
                    assertThat(hook.search(ctx("u1", tooMany), Map.of("query", "ok")).errorCode())
                            .isEqualTo("knowledge_scope_unavailable");
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void search_returnsOkDegradedAndUnavailableOutcomes() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_hook_full",
                false,
                null,
                env -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            env.jdbc(), "u1", UserRole.MEMBER, env.clock().instant());
                    KnowledgeBaseResponse kb =
                            env.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "HookKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeIntegrationTestSupport.seedActiveDocumentWithChunk(
                            env.jdbc(),
                            kb.id(),
                            "doc_1",
                            "ver_1",
                            "chk_1",
                            "u1",
                            "Guide",
                            "how to deploy Athena service",
                            0,
                            "{\"kind\":\"text\"}",
                            env.embeddingClient().profileId(),
                            env.clock().instant());
                    env.indexService()
                            .indexVersion(
                                    "ver_1", kb.id(), "Guide", env.embeddingClient().profileId());

                    // 1. 正常双路检索
                    ToolExecutionResult ok =
                            env.searchHook()
                                    .search(
                                            ctx("u1", List.of(kb.id())),
                                            Map.of("query", " how to deploy ", "limit", 3));
                    assertThat(ok.success()).isTrue();
                    assertThat(ok.outcome().get("code")).isEqualTo("knowledge_search_ok");
                    assertThat((Map<String, Object>) ok.outcome().get("data"))
                            .containsKeys(
                                    "hits", "channels", "degraded_reasons", "searched_base_ids");

                    // 2. Embedding 不可用 -> 降级为纯关键词检索，返回 knowledge_degraded
                    env.embeddingServer().setAlwaysFail(true, 503);
                    try {
                        ToolExecutionResult deg =
                                env.searchHook()
                                        .search(
                                                ctx("u1", List.of(kb.id())),
                                                Map.of("query", "deploy"));
                        assertThat(deg.success()).isTrue();
                        assertThat(deg.outcome().get("code")).isEqualTo("knowledge_degraded");
                    } finally {
                        env.embeddingServer().setAlwaysFail(false, 200);
                    }

                    // 3. Qdrant 不可达 -> DomainException("knowledge_search_unavailable")
                    QdrantProperties brokenQdrantProps =
                            TestProperties.qdrant()
                                    .url("http://localhost:1")
                                    .collection(env.qdrantProperties().collection())
                                    .timeoutSeconds(1)
                                    .build();
                    QdrantClient brokenQdrant =
                            new QdrantClient(
                                    brokenQdrantProps,
                                    env.embeddingProperties(),
                                    env.okHttpClient());
                    KnowledgeSearchService brokenSearch =
                            env.searchServiceWith(brokenQdrant, null, null);
                    KnowledgeSearchHookImpl brokenHook = new KnowledgeSearchHookImpl(brokenSearch);
                    assertThat(
                                    brokenHook
                                            .search(
                                                    ctx("u1", List.of(kb.id())),
                                                    Map.of("query", "deploy"))
                                            .errorCode())
                            .isEqualTo("knowledge_search_unavailable");
                });
    }
}
