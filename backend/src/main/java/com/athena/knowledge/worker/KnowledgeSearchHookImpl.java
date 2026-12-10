package com.athena.knowledge.worker;

import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinToolOutcome;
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
 * 内置知识库检索工具钩子实现：将 builtin_knowledge_search 接入 KnowledgeSearchService 三层权限隔离混合检索。
 */
@Component
@Primary
public class KnowledgeSearchHookImpl implements KnowledgeSearchHook {

    private final KnowledgeSearchService searchService;

    public KnowledgeSearchHookImpl(KnowledgeSearchService searchService) {
        this.searchService = searchService;
    }

    @Override
    public BuiltinToolOutcome search(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (context == null || context.ownerId() == null || context.ownerId().isBlank()) {
            return BuiltinToolOutcome.error("tool_context_invalid", "执行上下文缺少有效用户标识。");
        }
        Object rawQuery = arguments != null ? arguments.get("query") : null;
        if (!(rawQuery instanceof String queryStr) || queryStr.trim().isEmpty()) {
            return BuiltinToolOutcome.error("tool_arguments_invalid", "query 必须是非空字符串。");
        }
        int limit = 5;
        Object rawLimit = arguments.get("limit");
        if (rawLimit != null) {
            if (!(rawLimit instanceof Number num)
                    || rawLimit instanceof Double
                    || rawLimit instanceof Float) {
                return BuiltinToolOutcome.error("tool_arguments_invalid", "limit 必须是 1 到 8 之间的整数。");
            }
            int parsed = num.intValue();
            if (parsed < 1 || parsed > 8) {
                return BuiltinToolOutcome.error("tool_arguments_invalid", "limit 必须是 1 到 8 之间的整数。");
            }
            limit = parsed;
        }

        // 显式传 [] 时直接跳过检索；未显式指定（null）时自动检索当前用户可读的项目库 + 部门库 + 公司公共库
        if (context.knowledgeBaseIds() != null && context.knowledgeBaseIds().isEmpty()) {
            return BuiltinToolOutcome.error("knowledge_unavailable", "当前对话已关闭知识库检索。");
        }

        Optional<List<String>> resolvedIds;
        try {
            resolvedIds =
                    searchService.resolveSearchableBaseIds(
                            context.ownerId(), context.projectId(), context.knowledgeBaseIds());
        } catch (DomainException e) {
            return BuiltinToolOutcome.error(e.getCode(), "知识库查询范围不可用。");
        } catch (Exception e) {
            return BuiltinToolOutcome.error("knowledge_unavailable", "知识库权限范围暂时不可用。");
        }

        if (resolvedIds.isEmpty() || resolvedIds.get().isEmpty()) {
            return BuiltinToolOutcome.error("knowledge_unavailable", "当前对话没有可查询的知识库。");
        }

        List<String> baseIds = resolvedIds.get();
        try {
            var retrieval = context.retrieval();
            int effectiveLimit = retrieval.topK() != null ? retrieval.topK() : limit;
            SearchResult result = retrieval.rerankEnabled() != null || retrieval.scoreThreshold() != null
                    ? searchService.search(context.ownerId(), baseIds, queryStr.trim(), effectiveLimit,
                            2000, true, !Boolean.FALSE.equals(retrieval.rerankEnabled()), retrieval.scoreThreshold())
                    : searchService.search(context.ownerId(), baseIds, queryStr.trim(), effectiveLimit, 2000, true);
            List<Map<String, Object>> hitMaps =
                    result.hits().stream().map(KnowledgeSearchHookImpl::hitToMap).toList();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("hits", hitMaps);
            data.put("channels", result.channels());
            data.put("degraded_reasons", result.degradedReasons());
            data.put("searched_base_ids", baseIds);

            boolean degraded =
                    result.degradedReasons() != null && !result.degradedReasons().isEmpty();
            String code = degraded ? "knowledge_degraded" : "knowledge_search_ok";
            String msg =
                    degraded ? "已完成知识库检索（部分通道降级）。" : "已完成知识库检索。";
            return BuiltinToolOutcome.ok(code, msg, data);
        } catch (DomainException e) {
            return BuiltinToolOutcome.error(e.getCode(), "知识检索暂时不可用。");
        } catch (Exception e) {
            return BuiltinToolOutcome.error("knowledge_unavailable", "知识检索暂时不可用。");
        }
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
        map.put(
                "locators",
                hit.locators() == null
                        ? List.of()
                        : hit.locators().stream().map(ChunkLocator::toMap).toList());
        map.put("channels", hit.channels());
        return map;
    }
}
