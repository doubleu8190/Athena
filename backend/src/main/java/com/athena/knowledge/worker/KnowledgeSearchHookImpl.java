package com.athena.knowledge.worker;

import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.BuiltinToolExecutor;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.BuiltinToolExecutor.KnowledgeSearchHook;
import com.athena.web.DomainException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import com.athena.knowledge.service.KnowledgeSearchService;

/**
 * 内置知识库检索工具钩子实现：将 builtin_knowledge_search 接入 KnowledgeSearchService
 * 三层权限隔离混合检索。
 */
@Component
@Primary
public class KnowledgeSearchHookImpl implements KnowledgeSearchHook {

    private final KnowledgeSearchService searchService;

    public KnowledgeSearchHookImpl(KnowledgeSearchService searchService) {
        this.searchService = searchService;
    }

    @Override
    public ToolExecutionResult search(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (context == null || context.ownerId() == null || context.ownerId().isBlank()) {
            return ToolExecutionResult.error("tool_context_invalid", "执行上下文缺少有效用户标识。");
        }
        Object rawQuery = arguments != null ? arguments.get("query") : null;
        if (!(rawQuery instanceof String queryStr) || queryStr.trim().isEmpty()) {
            return ToolExecutionResult.error("tool_arguments_invalid", "query 必须是非空字符串。");
        }
        Integer limit = parseLimit(arguments.get("limit"));
        if (limit == null) {
            return ToolExecutionResult.error("tool_arguments_invalid", "limit 必须是 1 到 8 之间的整数。");
        }
        // 显式传 [] 时直接跳过检索；未显式指定（null）时自动检索当前用户可读的项目库 + 部门库 + 公司公共库
        if (context.knowledgeBaseIds() != null && context.knowledgeBaseIds().isEmpty()) {
            return ToolExecutionResult.error("knowledge_unavailable", "当前对话已关闭知识库检索。");
        }
        return resolveAndExecute(context, queryStr.trim(), limit);
    }

    private static Integer parseLimit(Object rawLimit) {
        if (rawLimit == null) {
            return 5;
        }
        if (!(rawLimit instanceof Number num)
                || rawLimit instanceof Double
                || rawLimit instanceof Float) {
            return null;
        }
        int parsed = num.intValue();
        return parsed >= 1 && parsed <= 8 ? parsed : null;
    }

    private ToolExecutionResult resolveAndExecute(
            BuiltinExecutionContext context, String query, int limit) {
        Optional<List<String>> resolvedIds;
        try {
            resolvedIds = searchService.resolveSearchableBaseIds(
                    context.ownerId(), context.projectId(), context.knowledgeBaseIds());
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), "知识库查询范围不可用。");
        } catch (Exception e) {
            return ToolExecutionResult.error("knowledge_unavailable", "知识库权限范围暂时不可用。");
        }
        if (resolvedIds.isEmpty() || resolvedIds.get().isEmpty()) {
            return ToolExecutionResult.error("knowledge_unavailable", "当前对话没有可查询的知识库。");
        }
        return executeSearch(context, resolvedIds.get(), query, limit);
    }

    private ToolExecutionResult executeSearch(
            BuiltinExecutionContext context, List<String> baseIds, String query, int limit) {
        try {
            var retrieval = context.retrieval();
            int effectiveLimit = retrieval.topK() != null ? retrieval.topK() : limit;
            SearchResult result = retrieval.rerankEnabled() != null || retrieval.scoreThreshold() != null
                    ? searchService.search(context.ownerId(), baseIds, query, effectiveLimit,
                            2000, true, !Boolean.FALSE.equals(retrieval.rerankEnabled()), retrieval.scoreThreshold())
                    : searchService.search(context.ownerId(), baseIds, query, effectiveLimit, 2000, true);
            return buildOkResult(result, baseIds);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), "知识检索暂时不可用。");
        } catch (Exception e) {
            return ToolExecutionResult.error("knowledge_unavailable", "知识检索暂时不可用。");
        }
    }

    private static ToolExecutionResult buildOkResult(SearchResult result, List<String> baseIds) {
        List<Map<String, Object>> hitMaps = result.hits().stream().map(KnowledgeSearchHookImpl::hitToMap).toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("hits", hitMaps);
        data.put("channels", result.channels());
        data.put("degraded_reasons", result.degradedReasons());
        data.put("searched_base_ids", baseIds);

        boolean degraded = result.degradedReasons() != null && !result.degradedReasons().isEmpty();
        String code = degraded ? "knowledge_degraded" : "knowledge_search_ok";
        String msg = degraded ? "已完成知识库检索（部分通道降级）。" : "已完成知识库检索。";
        return BuiltinToolExecutor.okResult(code, msg, data);
    }

    private static Map<String, Object> hitToMap(SearchHit hit) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("chunk_id", hit.chunkId());
        map.put("chunk_ids", hit.chunkIds());
        map.put("document_id", hit.documentId());
        map.put("version_id", hit.versionId());
        map.put("knowledge_base_id", hit.knowledgeBaseId());
        map.put("title", hit.title());
        map.put("text", hit.text());
        map.put("locators", hit.locators() == null ? List.of() : hit.locators());
        map.put("channels", hit.channels());
        return map;
    }
}
