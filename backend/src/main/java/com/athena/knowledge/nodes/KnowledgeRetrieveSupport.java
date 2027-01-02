package com.athena.knowledge.nodes;

import com.athena.common.Hashes;
import com.athena.config.properties.RagExecutionProperties;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.RagNodeContract;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 声明式知识库召回节点的载荷构建、表达式解析与配置抽取辅助协作者。
 */
final class KnowledgeRetrieveSupport {

    private static final int QUERY_HASH_LENGTH = 12;
    private static final int MAX_REWRITTEN_SINGLE_QUERY_LENGTH = 300;
    private static final String KEY_QUERIES = "queries";

    private static final Logger log = LoggerFactory.getLogger(KnowledgeRetrieveSupport.class);

    private KnowledgeRetrieveSupport() {}

    static StateUpdate unrecoverableEmptyUpdate(RetrieveConfig config, int round, String reason) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(RagNodeContract.PAYLOAD_ROUND_KEY, round);
        payload.put(RagNodeContract.PAYLOAD_SEARCHED_BASE_IDS_KEY, List.of());
        payload.put(RagNodeContract.PAYLOAD_QUERY_RESULTS_KEY, List.of());
        payload.put(RagNodeContract.PAYLOAD_DEGRADED_REASONS_KEY, List.of(reason));
        payload.put(RagNodeContract.PAYLOAD_UNRECOVERABLE_KEY, true);
        Map<String, Object> writes = new LinkedHashMap<>();
        writes.put(config.outputChannel(), payload);
        if (!config.incrementChannel().isEmpty()) {
            writes.put(config.incrementChannel(), 1);
        }
        return new StateUpdate(writes);
    }

    static Map<String, Object> failedQueryEntry(String query, String degradedReason) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put(RagNodeContract.PAYLOAD_QUERY_KEY, query);
        entry.put(RagNodeContract.PAYLOAD_CHANNELS_KEY, List.of());
        entry.put(RagNodeContract.PAYLOAD_DEGRADED_REASONS_KEY, List.of(degradedReason));
        entry.put(RagNodeContract.PAYLOAD_LATENCY_MS_KEY, 0L);
        entry.put(RagNodeContract.PAYLOAD_HITS_KEY, List.of());
        return entry;
    }

    static String queryHash(String query) {
        return Hashes.sha256Hex(query).substring(0, QUERY_HASH_LENGTH);
    }

    static Map<String, Object> hitToMap(SearchHit hit) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(RagNodeContract.PAYLOAD_CHUNK_ID_KEY, hit.chunkId());
        map.put(
                RagNodeContract.PAYLOAD_CHUNK_IDS_KEY,
                hit.chunkIds() == null ? List.of(hit.chunkId()) : hit.chunkIds());
        map.put(RagNodeContract.PAYLOAD_DOCUMENT_ID_KEY, hit.documentId());
        map.put(RagNodeContract.PAYLOAD_VERSION_ID_KEY, hit.versionId());
        map.put(RagNodeContract.PAYLOAD_KNOWLEDGE_BASE_ID_KEY, hit.knowledgeBaseId());
        map.put(RagNodeContract.PAYLOAD_CHUNK_ORDINAL_KEY, hit.chunkOrdinal());
        map.put(RagNodeContract.PAYLOAD_TITLE_KEY, hit.title());
        map.put(RagNodeContract.PAYLOAD_TEXT_KEY, hit.text());
        map.put(
                RagNodeContract.PAYLOAD_LOCATORS_KEY,
                hit.locators() == null ? List.of() : hit.locators());
        map.put(RagNodeContract.PAYLOAD_RETRIEVAL_SCORE_KEY, hit.rank());
        map.put(
                RagNodeContract.PAYLOAD_CHANNELS_KEY,
                hit.channels() == null ? List.of() : hit.channels());
        return map;
    }

    static List<String> resolveQueries(
            String queriesExpr,
            Map<String, Object> snapshot,
            Map<String, Object> input,
            @Nullable CelExpressionEngine celEngine,
            LogMeta logMeta) {
        Object evaluated = null;
        if (!queriesExpr.isEmpty() && celEngine != null) {
            try {
                evaluated = celEngine.evalAny(queriesExpr, snapshot, input, Map.of());
            } catch (Exception e) {
                log.warn(
                        "knowledge_retrieve_queries_expr_failed run_id={} node_id={} expr={}"
                                + " err_type={}",
                        logMeta.runId(),
                        logMeta.nodeId(),
                        queriesExpr,
                        e.getClass().getSimpleName(),
                        e);
            }
        }
        List<String> extracted = extractQueryStrings(evaluated);
        String fallback = trimOrEmpty(snapshot.get(RagNodeContract.CHANNEL_USER_QUERY));
        if (fallback.isEmpty()) {
            fallback = trimOrEmpty(input.get(RagNodeContract.CHANNEL_USER_QUERY));
        }
        if (fallback.isEmpty()) {
            fallback = trimOrEmpty(input.get(RagNodeContract.CHANNEL_USER_TEXT));
        }
        if (extracted.size() == 1 && isUnstructuredFallbackText(extracted.getFirst())) {
            log.warn(
                    "knowledge_retrieve_query_fallback run_id={} node_id={} raw_len={}"
                            + " has_user_query={}",
                    logMeta.runId(),
                    logMeta.nodeId(),
                    extracted.getFirst().length(),
                    !fallback.isEmpty());
            return fallback.isEmpty() ? List.of() : List.of(fallback);
        }
        if (!extracted.isEmpty()) {
            return extracted;
        }
        return fallback.isEmpty() ? List.of() : List.of(fallback);
    }

    static Optional<List<String>> resolveBaseIds(
            String baseIdsExpr,
            Map<String, Object> snapshot,
            Map<String, Object> input,
            @Nullable CelExpressionEngine celEngine,
            LogMeta logMeta) {
        Object raw = null;
        if (!baseIdsExpr.isEmpty() && celEngine != null) {
            try {
                raw = celEngine.evalAny(baseIdsExpr, snapshot, input, Map.of());
            } catch (Exception e) {
                log.warn(
                        "knowledge_retrieve_base_ids_expr_failed run_id={} node_id={} expr={}"
                                + " err_type={}",
                        logMeta.runId(),
                        logMeta.nodeId(),
                        baseIdsExpr,
                        e.getClass().getSimpleName(),
                        e);
            }
        }
        if (raw == null) {
            raw = input.get(RagNodeContract.INPUT_KNOWLEDGE_BASE_IDS_KEY);
        }
        if (raw == null) {
            raw = snapshot.get(RagNodeContract.INPUT_KNOWLEDGE_BASE_IDS_KEY);
        }
        if (!(raw instanceof List<?> list)) {
            return Optional.empty();
        }
        List<String> ids = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String value && !value.isBlank()) {
                ids.add(value.trim());
            }
        }
        return Optional.of(ids);
    }

    static String resolveOwnerId(NodeContext context) {
        if (context.storeAccessContext() != null
                && context.storeAccessContext().actorId() != null
                && !context.storeAccessContext().actorId().isBlank()) {
            return context.storeAccessContext().actorId().trim();
        }
        return "";
    }

    static int currentRound(NodeStateView state) {
        Object raw = state.get(RagNodeContract.CHANNEL_RETRY_COUNT);
        int retry = raw instanceof Number number ? Math.max(0, number.intValue()) : 0;
        return retry + 1;
    }

    static String trimOrEmpty(@Nullable Object value) {
        return value instanceof String text ? text.trim() : "";
    }

    static int clampIntOption(
            Map<String, Object> config, String key, int fallback, IntRange range) {
        if (!(config.get(key) instanceof Number number)) {
            return fallback;
        }
        long val = number.longValue();
        return (int) Math.max(range.min(), Math.min(val, range.max()));
    }

    private static boolean isUnstructuredFallbackText(String query) {
        return query.length() > MAX_REWRITTEN_SINGLE_QUERY_LENGTH
                || query.indexOf('\n') >= 0
                || query.contains("```");
    }

    private static List<String> extractQueryStrings(@Nullable Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof String value) {
            return value.isBlank() ? List.of() : List.of(value.trim());
        }
        if (raw instanceof Map<?, ?> map && map.containsKey(KEY_QUERIES)) {
            return extractQueryStrings(map.get(KEY_QUERIES));
        }
        if (raw instanceof List<?> list) {
            Set<String> deduped = new LinkedHashSet<>();
            for (Object item : list) {
                if (item instanceof String value && !value.isBlank()) {
                    deduped.add(value.trim());
                }
            }
            return List.copyOf(deduped);
        }
        return List.of();
    }

    record IntRange(int min, int max) {}

    record LogMeta(@Nullable String runId, @Nullable String nodeId) {}

    record RetrieveConfig(
            String queriesExpr,
            String baseIdsExpr,
            int candidateLimit,
            int maxParallelQueries,
            String outputChannel,
            String incrementChannel) {

        static RetrieveConfig from(
                @Nullable Map<String, Object> raw, RagExecutionProperties properties) {
            Map<String, Object> config = raw == null ? Map.of() : raw;
            int candidateLimit =
                    clampIntOption(
                            config,
                            RagNodeContract.CFG_CANDIDATE_LIMIT_PER_QUERY,
                            properties.defaultCandidateLimitPerQuery(),
                            new IntRange(
                                    RagNodeContract.MIN_CANDIDATE_LIMIT_PER_QUERY,
                                    RagNodeContract.MAX_CANDIDATE_LIMIT_PER_QUERY));
            int maxParallel =
                    clampIntOption(
                            config,
                            RagNodeContract.CFG_MAX_PARALLEL_QUERIES,
                            properties.defaultParallelQueries(),
                            new IntRange(
                                    RagNodeContract.MIN_PARALLEL_QUERIES,
                                    RagNodeContract.MAX_PARALLEL_QUERIES));
            String outputChannel = trimOrEmpty(config.get(RagNodeContract.CFG_OUTPUT_CHANNEL));
            return new RetrieveConfig(
                    trimOrEmpty(config.get(RagNodeContract.CFG_QUERIES_EXPR)),
                    trimOrEmpty(config.get(RagNodeContract.CFG_BASE_IDS_EXPR)),
                    candidateLimit,
                    maxParallel,
                    outputChannel.isEmpty()
                            ? RagNodeContract.CHANNEL_RAW_CANDIDATES
                            : outputChannel,
                    trimOrEmpty(config.get(RagNodeContract.CFG_INCREMENT_CHANNEL)));
        }
    }
}
