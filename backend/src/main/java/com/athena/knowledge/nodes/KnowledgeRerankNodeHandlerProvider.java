package com.athena.knowledge.nodes;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.RagExecutionProperties;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeNodeHandlerProvider;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.declarative.RagNodeContract;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.nodes.KnowledgeRetrieveSupport.IntRange;
import com.athena.knowledge.nodes.KnowledgeRetrieveSupport.LogMeta;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.knowledge.service.KnowledgeSearchService.RerankPackRequest;
import com.athena.knowledge.service.KnowledgeSearchService.RerankPackResult;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 声明式知识库跨路融合、重排与上下文裁剪节点处理器。
 */
@Component
public class KnowledgeRerankNodeHandlerProvider implements DeclarativeNodeHandlerProvider {

    public static final String NODE_TYPE = RagNodeContract.NODE_TYPE_KNOWLEDGE_RERANK;

    private static final String RERANK_DURATION_METRIC_NAME = "athena.knowledge.rerank.duration";
    private static final String RERANK_DEGRADED_METRIC_NAME = "athena.knowledge.rerank.degraded";
    private static final String TAG_RERANK_APPLIED = "rerank_applied";
    private static final String TAG_REASON = "reason";

    private static final Logger log =
            LoggerFactory.getLogger(KnowledgeRerankNodeHandlerProvider.class);

    private final KnowledgeSearchService defaultSearchService;
    private final RagExecutionProperties properties;
    @Nullable private final MeterRegistry meterRegistry;

    @Autowired
    public KnowledgeRerankNodeHandlerProvider(
            KnowledgeSearchService searchService,
            RagExecutionProperties properties,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.defaultSearchService = searchService;
        this.properties = properties;
        this.meterRegistry = meterRegistryProvider.getIfAvailable();
    }

    @Override
    public String nodeType() {
        return NODE_TYPE;
    }

    @Override
    public NodeAction create(NodeSpec spec, CelExpressionEngine celEngine) {
        RerankConfig config = RerankConfig.from(spec.config(), properties);
        String nodeId = spec.id();
        return (state, ctx) -> execute(config, state, ctx, celEngine, nodeId);
    }

    private NodeOutcome execute(
            RerankConfig config,
            NodeStateView state,
            NodeContext context,
            CelExpressionEngine celEngine,
            String nodeId) {
        LogMeta logMeta = new LogMeta(context.runId(), nodeId);
        KnowledgeSearchService searchService =
                context.extension(KnowledgeSearchService.class).orElse(defaultSearchService);
        if (searchService == null) {
            return new StateUpdate(Map.of());
        }

        Map<String, Object> snapshot = state.snapshot();
        Map<String, Object> input = state.inputPayload();
        String query = resolveQuery(config.queryExpr(), snapshot, input, celEngine, logMeta);
        Object rawCandidates = state.get(config.candidatesChannel());
        int round = resolveRound(rawCandidates, state);

        CandidateAccumulator accumulator = new CandidateAccumulator();
        collectCandidateLists(rawCandidates, accumulator, logMeta);

        Map<String, Object> runtimeOptions = asMap(input.get(RagNodeContract.RETRIEVAL_OPTIONS_KEY));
        if (runtimeOptions.isEmpty()) {
            runtimeOptions = asMap(state.get(RagNodeContract.RETRIEVAL_OPTIONS_KEY));
        }
        int topK =
                KnowledgeRetrieveSupport.clampIntOption(
                        runtimeOptions,
                        RagNodeContract.OPT_TOP_K,
                        config.topK(),
                        new IntRange(RagNodeContract.MIN_TOP_K, RagNodeContract.MAX_TOP_K));
        boolean rerankEnabled =
                readBooleanOption(
                        runtimeOptions, RagNodeContract.OPT_RERANK_ENABLED, config.rerankEnabled());
        Double scoreThreshold =
                readDoubleOption(
                        runtimeOptions,
                        RagNodeContract.OPT_SCORE_THRESHOLD,
                        config.scoreThreshold());
        int contextBudgetTokens =
                KnowledgeRetrieveSupport.clampIntOption(
                        runtimeOptions,
                        RagNodeContract.OPT_CONTEXT_BUDGET_TOKENS,
                        config.contextBudgetTokens(),
                        new IntRange(
                                RagNodeContract.MIN_CONTEXT_BUDGET_TOKENS,
                                RagNodeContract.MAX_CONTEXT_BUDGET_TOKENS));

        long startedNanos = System.nanoTime();
        RerankPackResult result =
                searchService.rerankAndPack(
                        new RerankPackRequest(
                                query,
                                accumulator.candidateLists,
                                topK,
                                contextBudgetTokens,
                                rerankEnabled,
                                scoreThreshold,
                                config.mergeAdjacent(),
                                List.copyOf(accumulator.priorChannels),
                                List.copyOf(accumulator.priorDegraded)));
        recordRerankMetrics(result, System.nanoTime() - startedNanos);

        List<Map<String, Object>> items = new ArrayList<>(result.hits().size());
        for (int i = 0; i < result.hits().size(); i++) {
            items.add(toEvidenceItem(i + 1, result.hits().get(i), result.rerankApplied()));
        }

        Map<String, Object> payload = buildOutputPayload(round, accumulator, result, items);
        Map<String, Object> writes = new LinkedHashMap<>();
        writes.put(config.outputChannel(), payload);
        if (!config.historyChannel().isEmpty()) {
            writes.put(config.historyChannel(), payload);
        }
        return new StateUpdate(writes);
    }

    private void recordRerankMetrics(RerankPackResult result, long elapsedNanos) {
        if (meterRegistry == null) {
            return;
        }
        Timer.builder(RERANK_DURATION_METRIC_NAME)
                .tag(TAG_RERANK_APPLIED, String.valueOf(result.rerankApplied()))
                .register(meterRegistry)
                .record(Math.max(0L, elapsedNanos), TimeUnit.NANOSECONDS);
        for (String reason : result.rerankDegradedReasons()) {
            Counter.builder(RERANK_DEGRADED_METRIC_NAME)
                    .tag(TAG_REASON, reason)
                    .register(meterRegistry)
                    .increment();
        }
    }

    private static Map<String, Object> buildOutputPayload(
            int round,
            CandidateAccumulator accumulator,
            RerankPackResult result,
            List<Map<String, Object>> items) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(RagNodeContract.PAYLOAD_ROUND_KEY, round);
        payload.put(
                RagNodeContract.PAYLOAD_SEARCHED_BASE_IDS_KEY,
                List.copyOf(accumulator.searchedBaseIds));
        payload.put(RagNodeContract.PAYLOAD_CHANNELS_KEY, result.channels());
        payload.put(RagNodeContract.PAYLOAD_RERANK_APPLIED_KEY, result.rerankApplied());
        payload.put(RagNodeContract.PAYLOAD_DEGRADED_REASONS_KEY, result.degradedReasons());
        payload.put(
                RagNodeContract.PAYLOAD_INPUT_CANDIDATE_COUNT_KEY, result.inputCandidateCount());
        payload.put(RagNodeContract.PAYLOAD_DEDUPED_COUNT_KEY, result.dedupedCount());
        payload.put(RagNodeContract.PAYLOAD_OUTPUT_COUNT_KEY, items.size());
        payload.put(RagNodeContract.PAYLOAD_TOTAL_TOKENS_KEY, result.totalTokens());
        payload.put(RagNodeContract.PAYLOAD_LATENCY_MS_KEY, result.latencyMs());
        payload.put(RagNodeContract.PAYLOAD_ITEMS_KEY, items);
        return payload;
    }

    private static Map<String, Object> toEvidenceItem(
            int citationIndex, SearchHit hit, boolean rerankApplied) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put(RagNodeContract.PAYLOAD_CITATION_INDEX_KEY, citationIndex);
        item.put(RagNodeContract.PAYLOAD_CHUNK_ID_KEY, hit.chunkId());
        item.put(
                RagNodeContract.PAYLOAD_CHUNK_IDS_KEY,
                hit.chunkIds() == null ? List.of(hit.chunkId()) : hit.chunkIds());
        item.put(RagNodeContract.PAYLOAD_DOCUMENT_ID_KEY, hit.documentId());
        item.put(RagNodeContract.PAYLOAD_VERSION_ID_KEY, hit.versionId());
        item.put(RagNodeContract.PAYLOAD_KNOWLEDGE_BASE_ID_KEY, hit.knowledgeBaseId());
        item.put(RagNodeContract.PAYLOAD_TITLE_KEY, hit.title());
        item.put(RagNodeContract.PAYLOAD_TEXT_KEY, hit.text());
        item.put(
                RagNodeContract.PAYLOAD_LOCATORS_KEY,
                hit.locators() == null ? List.of() : hit.locators());
        item.put(
                RagNodeContract.PAYLOAD_CHANNELS_KEY,
                hit.channels() == null ? List.of() : hit.channels());
        item.put(
                rerankApplied
                        ? RagNodeContract.PAYLOAD_RERANK_SCORE_KEY
                        : RagNodeContract.PAYLOAD_RETRIEVAL_SCORE_KEY,
                hit.rank());
        return item;
    }

    private static void collectCandidateLists(
            @Nullable Object rawCandidates, CandidateAccumulator accumulator, LogMeta logMeta) {
        if (rawCandidates instanceof Map<?, ?> map) {
            extractRoundMap(map, accumulator, logMeta);
        } else if (rawCandidates instanceof List<?> list) {
            for (Object roundObj : list) {
                if (roundObj instanceof Map<?, ?> map) {
                    extractRoundMap(map, accumulator, logMeta);
                }
            }
        }
    }

    private static void extractRoundMap(
            Map<?, ?> roundMap, CandidateAccumulator accumulator, LogMeta logMeta) {
        addStrings(
                roundMap.get(RagNodeContract.PAYLOAD_SEARCHED_BASE_IDS_KEY),
                accumulator.searchedBaseIds);
        addStrings(
                roundMap.get(RagNodeContract.PAYLOAD_DEGRADED_REASONS_KEY),
                accumulator.priorDegraded);
        if (!(roundMap.get(RagNodeContract.PAYLOAD_QUERY_RESULTS_KEY) instanceof List<?> queryResults)) {
            return;
        }
        for (Object queryResultObj : queryResults) {
            if (!(queryResultObj instanceof Map<?, ?> queryResult)) {
                continue;
            }
            addStrings(
                    queryResult.get(RagNodeContract.PAYLOAD_CHANNELS_KEY),
                    accumulator.priorChannels);
            addStrings(
                    queryResult.get(RagNodeContract.PAYLOAD_DEGRADED_REASONS_KEY),
                    accumulator.priorDegraded);
            if (!(queryResult.get(RagNodeContract.PAYLOAD_HITS_KEY) instanceof List<?> rawHits)
                    || rawHits.isEmpty()) {
                continue;
            }
            List<SearchHit> hits = new ArrayList<>(rawHits.size());
            for (Object hitObj : rawHits) {
                SearchHit hit = toSearchHit(hitObj, logMeta);
                if (hit != null) {
                    hits.add(hit);
                }
            }
            if (!hits.isEmpty()) {
                accumulator.candidateLists.add(hits);
            }
        }
    }

    @Nullable
    private static SearchHit toSearchHit(@Nullable Object raw, LogMeta logMeta) {
        if (raw instanceof SearchHit hit) {
            return hit;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        String chunkId = trimOrEmpty(map.get(RagNodeContract.PAYLOAD_CHUNK_ID_KEY));
        if (chunkId.isEmpty()) {
            return null;
        }
        List<String> chunkIds = extractStringList(map.get(RagNodeContract.PAYLOAD_CHUNK_IDS_KEY));
        if (chunkIds.isEmpty()) {
            chunkIds = List.of(chunkId);
        }
        List<ChunkLocator> locators =
                extractLocators(map.get(RagNodeContract.PAYLOAD_LOCATORS_KEY), logMeta);
        List<String> channels = extractStringList(map.get(RagNodeContract.PAYLOAD_CHANNELS_KEY));
        double score =
                map.get(RagNodeContract.PAYLOAD_RETRIEVAL_SCORE_KEY) instanceof Number number
                        ? number.doubleValue()
                        : 0.0;
        int ordinal =
                map.get(RagNodeContract.PAYLOAD_CHUNK_ORDINAL_KEY) instanceof Number number
                        ? number.intValue()
                        : 0;
        return new SearchHit(
                chunkId,
                trimOrEmpty(map.get(RagNodeContract.PAYLOAD_DOCUMENT_ID_KEY)),
                trimOrEmpty(map.get(RagNodeContract.PAYLOAD_VERSION_ID_KEY)),
                trimOrEmpty(map.get(RagNodeContract.PAYLOAD_TITLE_KEY)),
                trimOrEmpty(map.get(RagNodeContract.PAYLOAD_TEXT_KEY)),
                locators,
                channels,
                score,
                ordinal,
                chunkIds,
                trimOrEmpty(map.get(RagNodeContract.PAYLOAD_KNOWLEDGE_BASE_ID_KEY)));
    }

    private static List<ChunkLocator> extractLocators(@Nullable Object raw, LogMeta logMeta) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<ChunkLocator> result = new ArrayList<>(list.size());
        int invalidCount = 0;
        for (Object item : list) {
            if (item instanceof ChunkLocator locator) {
                result.add(locator);
            } else if (item instanceof Map<?, ?>) {
                try {
                    result.add(
                            JacksonConfig.sharedJsonMapper().convertValue(item, ChunkLocator.class));
                } catch (IllegalArgumentException e) {
                    invalidCount++;
                }
            }
        }
        if (invalidCount > 0) {
            log.warn(
                    "knowledge_rerank_locator_invalid run_id={} node_id={} invalid_count={}",
                    logMeta.runId(),
                    logMeta.nodeId(),
                    invalidCount);
        }
        return List.copyOf(result);
    }

    private static String resolveQuery(
            String queryExpr,
            Map<String, Object> snapshot,
            Map<String, Object> input,
            @Nullable CelExpressionEngine celEngine,
            LogMeta logMeta) {
        if (!queryExpr.isEmpty() && celEngine != null) {
            try {
                Object value = celEngine.evalAny(queryExpr, snapshot, input, Map.of());
                if (value instanceof String text && !text.isBlank()) {
                    return text.trim();
                }
            } catch (Exception e) {
                log.warn(
                        "knowledge_rerank_query_expr_failed run_id={} node_id={} expr={}"
                                + " err_type={}",
                        logMeta.runId(),
                        logMeta.nodeId(),
                        queryExpr,
                        e.getClass().getSimpleName(),
                        e);
            }
        }
        String fallback = trimOrEmpty(snapshot.get(RagNodeContract.CHANNEL_USER_QUERY));
        if (fallback.isEmpty()) {
            fallback = trimOrEmpty(input.get(RagNodeContract.CHANNEL_USER_QUERY));
        }
        return fallback.isEmpty()
                ? trimOrEmpty(input.get(RagNodeContract.CHANNEL_USER_TEXT))
                : fallback;
    }

    private static int resolveRound(@Nullable Object rawCandidates, NodeStateView state) {
        if (rawCandidates instanceof Map<?, ?> map
                && map.get(RagNodeContract.PAYLOAD_ROUND_KEY) instanceof Number roundNumber) {
            return Math.max(1, roundNumber.intValue());
        }
        if (rawCandidates instanceof List<?> list && !list.isEmpty()) {
            Object last = list.getLast();
            if (last instanceof Map<?, ?> map
                    && map.get(RagNodeContract.PAYLOAD_ROUND_KEY) instanceof Number roundNumber) {
                return Math.max(1, roundNumber.intValue());
            }
        }
        Object raw = state.get(RagNodeContract.CHANNEL_RETRY_COUNT);
        int retry = raw instanceof Number number ? Math.max(0, number.intValue()) : 0;
        return Math.max(1, retry);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(@Nullable Object raw) {
        return raw instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static boolean readBooleanOption(
            Map<String, Object> options, String key, boolean fallback) {
        if (options.get(key) instanceof Boolean flag) {
            return flag;
        }
        return fallback;
    }

    @Nullable
    private static Double readDoubleOption(
            Map<String, Object> options, String key, @Nullable Double fallback) {
        if (options.get(key) instanceof Number number) {
            double value = number.doubleValue();
            if (Double.isFinite(value)) {
                return value;
            }
        }
        return fallback;
    }

    private static void addStrings(@Nullable Object raw, Set<String> target) {
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String text && !text.isBlank()) {
                    target.add(text.trim());
                }
            }
        }
    }

    private static List<String> extractStringList(@Nullable Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof String text && !text.isBlank()) {
                result.add(text.trim());
            }
        }
        return List.copyOf(result);
    }

    private static String trimOrEmpty(@Nullable Object value) {
        return value instanceof String text ? text.trim() : "";
    }

    private static final class CandidateAccumulator {
        private final List<List<SearchHit>> candidateLists = new ArrayList<>();
        private final Set<String> priorChannels = new LinkedHashSet<>();
        private final Set<String> priorDegraded = new LinkedHashSet<>();
        private final Set<String> searchedBaseIds = new LinkedHashSet<>();
    }

    private record RerankConfig(
            String queryExpr,
            String candidatesChannel,
            int topK,
            boolean rerankEnabled,
            @Nullable Double scoreThreshold,
            boolean mergeAdjacent,
            int contextBudgetTokens,
            String outputChannel,
            String historyChannel) {

        static RerankConfig from(
                @Nullable Map<String, Object> raw, RagExecutionProperties properties) {
            Map<String, Object> config = raw == null ? Map.of() : raw;
            String candidatesChannel =
                    trimOrEmpty(config.get(RagNodeContract.CFG_CANDIDATES_CHANNEL));
            String outputChannel = trimOrEmpty(config.get(RagNodeContract.CFG_OUTPUT_CHANNEL));
            int topK =
                    KnowledgeRetrieveSupport.clampIntOption(
                            config,
                            RagNodeContract.OPT_TOP_K,
                            properties.defaultTopK(),
                            new IntRange(RagNodeContract.MIN_TOP_K, RagNodeContract.MAX_TOP_K));
            boolean rerankEnabled = !Boolean.FALSE.equals(config.get(RagNodeContract.OPT_RERANK_ENABLED));
            Double scoreThreshold =
                    config.get(RagNodeContract.OPT_SCORE_THRESHOLD) instanceof Number number
                                    && Double.isFinite(number.doubleValue())
                            ? number.doubleValue()
                            : null;
            boolean mergeAdjacent =
                    !Boolean.FALSE.equals(config.get(RagNodeContract.CFG_MERGE_ADJACENT));
            int budget =
                    KnowledgeRetrieveSupport.clampIntOption(
                            config,
                            RagNodeContract.OPT_CONTEXT_BUDGET_TOKENS,
                            properties.defaultContextBudgetTokens(),
                            new IntRange(
                                    RagNodeContract.MIN_CONTEXT_BUDGET_TOKENS,
                                    RagNodeContract.MAX_CONTEXT_BUDGET_TOKENS));
            return new RerankConfig(
                    trimOrEmpty(config.get(RagNodeContract.CFG_QUERY_EXPR)),
                    candidatesChannel.isEmpty()
                            ? RagNodeContract.CHANNEL_RAW_CANDIDATES
                            : candidatesChannel,
                    topK,
                    rerankEnabled,
                    scoreThreshold,
                    mergeAdjacent,
                    budget,
                    outputChannel.isEmpty()
                            ? RagNodeContract.CHANNEL_RERANKED_EVIDENCE
                            : outputChannel,
                    trimOrEmpty(config.get(RagNodeContract.CFG_HISTORY_CHANNEL)));
        }
    }
}
