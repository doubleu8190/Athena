package com.athena.knowledge.worker;

import com.athena.knowledge.enums.ChunkLocatorKind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.run.worker.RunExecutionOptions.RetrievalOptions;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.web.DomainException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class KnowledgeSearchHookImplTest {

    private KnowledgeSearchService searchService;
    private KnowledgeSearchHookImpl hook;

    @BeforeEach
    void setUp() {
        searchService = mock(KnowledgeSearchService.class);
        hook = new KnowledgeSearchHookImpl(searchService);
    }

    private static BuiltinExecutionContext ctx(String ownerId, List<String> kbIds) {
        return new BuiltinExecutionContext(
                ownerId, "ses_1", "proj_1", kbIds, null, RetrievalOptions.DEFAULT);
    }

    @Test
    void search_validatesContextQueryLimitAndExplicitEmptyBases() {
        assertThat(hook.search(null, Map.of("query", "hi")).errorCode()).isEqualTo("tool_context_invalid");
        assertThat(hook.search(ctx("  ", null), Map.of("query", "hi")).errorCode()).isEqualTo("tool_context_invalid");
        assertThat(hook.search(ctx("u1", null), Map.of()).errorCode()).isEqualTo("tool_arguments_invalid");
        assertThat(hook.search(ctx("u1", null), Map.of("query", "  ")).errorCode()).isEqualTo("tool_arguments_invalid");
        assertThat(hook.search(ctx("u1", null), Map.of("query", "ok", "limit", 1.5)).errorCode()).isEqualTo("tool_arguments_invalid");
        assertThat(hook.search(ctx("u1", null), Map.of("query", "ok", "limit", 0)).errorCode()).isEqualTo("tool_arguments_invalid");
        assertThat(hook.search(ctx("u1", null), Map.of("query", "ok", "limit", 9)).errorCode()).isEqualTo("tool_arguments_invalid");
        assertThat(hook.search(ctx("u1", List.of()), Map.of("query", "ok")).errorCode()).isEqualTo("knowledge_unavailable");
    }

    @Test
    void search_handlesResolveErrorsAndEmptyResolution() {
        org.mockito.Mockito.doThrow(new DomainException(HttpStatus.FORBIDDEN, "kb_forbidden"))
                .when(searchService).resolveSearchableBaseIds("u1", "proj_1", null);
        assertThat(hook.search(ctx("u1", null), Map.of("query", "ok")).errorCode()).isEqualTo("kb_forbidden");

        org.mockito.Mockito.doThrow(new RuntimeException("db error"))
                .when(searchService).resolveSearchableBaseIds("u1", "proj_1", null);
        assertThat(hook.search(ctx("u1", null), Map.of("query", "ok")).errorCode()).isEqualTo("knowledge_unavailable");

        org.mockito.Mockito.doReturn(Optional.empty())
                .when(searchService).resolveSearchableBaseIds("u1", "proj_1", null);
        assertThat(hook.search(ctx("u1", null), Map.of("query", "ok")).errorCode()).isEqualTo("knowledge_unavailable");
    }

    @Test
    @SuppressWarnings("unchecked")
    void search_returnsOkDegradedAndErrorOutcomes() {
        when(searchService.resolveSearchableBaseIds("u1", "proj_1", List.of("kb_1")))
                .thenReturn(Optional.of(List.of("kb_1")));

        SearchHit hit = new SearchHit(
                "chk_1", "doc_1", "ver_1", "Guide", "Answer text",
                List.of(new ChunkLocator(ChunkLocatorKind.TEXT)), List.of("semantic"), 0.9, 0, List.of("chk_1"), "kb_1");
        when(searchService.search("u1", List.of("kb_1"), "how to deploy", 3, 2000, true))
                .thenReturn(new SearchResult(List.of(hit), List.of("semantic"), List.of()));

        ToolExecutionResult ok = hook.search(ctx("u1", List.of("kb_1")), Map.of("query", " how to deploy ", "limit", 3));
        assertThat(ok.success()).isTrue();
        assertThat(ok.outcome().get("code")).isEqualTo("knowledge_search_ok");
        assertThat((Map<String, Object>) ok.outcome().get("data"))
                .containsKeys("hits", "channels", "degraded_reasons", "searched_base_ids");

        when(searchService.search("u1", List.of("kb_1"), "fallback", 5, 2000, true))
                .thenReturn(new SearchResult(List.of(hit), List.of("lexical"), List.of("embedding_timeout")));
        ToolExecutionResult deg = hook.search(ctx("u1", List.of("kb_1")), Map.of("query", "fallback"));
        assertThat(deg.success()).isTrue();
        assertThat(deg.outcome().get("code")).isEqualTo("knowledge_degraded");

        when(searchService.search("u1", List.of("kb_1"), "err1", 5, 2000, true))
                .thenThrow(new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "search_down"));
        assertThat(hook.search(ctx("u1", List.of("kb_1")), Map.of("query", "err1")).errorCode()).isEqualTo("search_down");

        when(searchService.search("u1", List.of("kb_1"), "err2", 5, 2000, true))
                .thenThrow(new RuntimeException("boom"));
        assertThat(hook.search(ctx("u1", List.of("kb_1")), Map.of("query", "err2")).errorCode()).isEqualTo("knowledge_unavailable");
    }
}
