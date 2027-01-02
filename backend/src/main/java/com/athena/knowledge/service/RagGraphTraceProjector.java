package com.athena.knowledge.service;

import com.athena.tracing.OtlpTraceExporter;
import com.athena.tracing.OtlpTraceExporter.SpanRecord;
import com.athena.tracing.OtlpTraceExporter.TraceParent;
import com.athena.graph.declarative.RagNodeContract;
import com.athena.graph.middleware.NodeStepMetricRecord;

import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 声明式 RAG 图执行轨迹投影与 OTLP Span 构建协作者。
 */
final class RagGraphTraceProjector {

    private static final String ROOT_SPAN_NAME = "rag_graph.execute";
    private static final String STEP_STATUS_FAILED = "FAILED";
    private static final String STEP_STATUS_FALLBACK_FAILED = "FALLBACK_FAILED";
    private static final String STEP_STATUS_CANCELLED = "CANCELLED";
    private static final String KEY_ROUNDS = "rounds";
    private static final String KEY_STEP_METRICS = "step_metrics";
    private static final String KEY_NODE_ID = "node_id";
    private static final String KEY_SUPERSTEP = "superstep";
    private static final String KEY_DURATION_MS = "duration_ms";
    private static final String KEY_INPUT_TOKENS = "input_tokens";
    private static final String KEY_CACHED_INPUT_TOKENS = "cached_input_tokens";
    private static final String KEY_OUTPUT_TOKENS = "output_tokens";
    private static final String KEY_TTFT_MS = "ttft_ms";
    private static final String KEY_STATUS = "status";
    private static final String KEY_ERROR_CODE = "error_code";
    private static final String ATTR_RUN_ID = "athena.run_id";
    private static final String ATTR_GRAPH_VERSION_ID = "athena.graph_version_id";
    private static final String ATTR_MODEL_PROFILE_ID = "athena.model_profile_id";
    private static final String ATTR_NODE_ID = "athena.node_id";
    private static final String ATTR_SUPERSTEP = "athena.superstep";
    private static final String ATTR_INPUT_TOKENS = "gen_ai.usage.input_tokens";
    private static final String ATTR_CACHED_INPUT_TOKENS = "gen_ai.usage.cached_input_tokens";
    private static final String ATTR_OUTPUT_TOKENS = "gen_ai.usage.output_tokens";
    private static final String ATTR_TTFT_MS = "athena.ttft_ms";
    private static final String ATTR_ERROR_CODE = "error.code";

    private RagGraphTraceProjector() {}

    static Map<String, Object> buildRagTrace(
            Map<String, Object> finalState,
            List<NodeStepMetricRecord> metrics,
            long elapsedMs,
            RawCandidateMode rawCandidateMode) {
        int retryCount =
                finalState.get(RagNodeContract.CHANNEL_RETRY_COUNT) instanceof Number number
                        ? number.intValue()
                        : 1;
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put(KEY_ROUNDS, Math.max(1, retryCount));
        trace.put(RagNodeContract.CHANNEL_RETRY_COUNT, retryCount);
        trace.put(
                RagNodeContract.CHANNEL_REWRITTEN_QUERIES,
                finalState.get(RagNodeContract.CHANNEL_REWRITTEN_QUERIES));
        Object rawCandidates = finalState.get(RagNodeContract.CHANNEL_RAW_CANDIDATES);
        trace.put(
                RagNodeContract.CHANNEL_RAW_CANDIDATES,
                rawCandidateMode == RawCandidateMode.FULL
                        ? rawCandidates
                        : compactRawCandidates(rawCandidates));
        trace.put(
                RagNodeContract.CHANNEL_RERANKED_EVIDENCE,
                finalState.get(RagNodeContract.CHANNEL_RERANKED_EVIDENCE));
        trace.put(
                RagNodeContract.CHANNEL_RERANK_HISTORY,
                finalState.get(RagNodeContract.CHANNEL_RERANK_HISTORY));
        trace.put(
                RagNodeContract.CHANNEL_EVIDENCE_ASSESSMENT,
                finalState.get(RagNodeContract.CHANNEL_EVIDENCE_ASSESSMENT));
        trace.put(RagNodeContract.PAYLOAD_LATENCY_MS_KEY, elapsedMs);
        trace.put(KEY_STEP_METRICS, toStepMetricMaps(metrics));
        return trace;
    }

    static void exportSpans(OtlpTraceExporter exporter, SpanExportContext context) {
        if (!exporter.isEnabled()) {
            return;
        }
        List<SpanRecord> spans = new ArrayList<>(context.metrics().size() + 1);
        Map<String, Object> rootAttrs = new LinkedHashMap<>();
        rootAttrs.put(ATTR_RUN_ID, context.runId());
        rootAttrs.put(ATTR_GRAPH_VERSION_ID, context.graphVersionId());
        if (context.modelProfileId() != null && !context.modelProfileId().isBlank()) {
            rootAttrs.put(ATTR_MODEL_PROFILE_ID, context.modelProfileId());
        }
        spans.add(
                new SpanRecord(
                        context.traceId(),
                        context.rootSpanId(),
                        context.parent() != null ? context.parent().spanId() : null,
                        ROOT_SPAN_NAME,
                        context.startUnixNano(),
                        Math.max(context.startUnixNano() + 1L, context.endUnixNano()),
                        context.rootStatus(),
                        context.rootStatusMessage(),
                        rootAttrs));
        long cursor = context.startUnixNano();
        for (NodeStepMetricRecord metric : context.metrics()) {
            SpanRecord nodeSpan = toNodeSpan(context, metric, cursor);
            cursor = Math.max(cursor, nodeSpan.endTimeUnixNano());
            spans.add(nodeSpan);
        }
        exporter.exportAsync(spans);
    }

    private static SpanRecord toNodeSpan(
            SpanExportContext context, NodeStepMetricRecord metric, long cursor) {
        boolean hasRealTimestamps =
                metric.startTimeUnixNano() > 0L
                        && metric.endTimeUnixNano() >= metric.startTimeUnixNano();
        long spanStart = hasRealTimestamps ? metric.startTimeUnixNano() : cursor;
        long durationNano = Math.max(1L, TimeUnit.MILLISECONDS.toNanos(metric.durationMs()));
        long spanEnd =
                hasRealTimestamps
                        ? Math.max(spanStart + 1L, metric.endTimeUnixNano())
                        : spanStart + durationNano;
        boolean failed = isErrorStepStatus(metric.status());
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put(ATTR_NODE_ID, metric.nodeId());
        attrs.put(ATTR_SUPERSTEP, metric.superstep());
        attrs.put(ATTR_INPUT_TOKENS, metric.inputTokens());
        attrs.put(ATTR_CACHED_INPUT_TOKENS, metric.cachedInputTokens());
        attrs.put(ATTR_OUTPUT_TOKENS, metric.outputTokens());
        if (metric.ttftMs() != null) {
            attrs.put(ATTR_TTFT_MS, metric.ttftMs());
        }
        if (metric.errorCode() != null) {
            attrs.put(ATTR_ERROR_CODE, metric.errorCode());
        }
        String statusMessage = null;
        if (failed) {
            statusMessage =
                    metric.errorCode() != null && !metric.errorCode().isBlank()
                            ? metric.errorCode()
                            : metric.status();
        }
        return new SpanRecord(
                context.traceId(),
                OtlpTraceExporter.newSpanId(),
                context.rootSpanId(),
                metric.nodeId(),
                spanStart,
                spanEnd,
                failed ? OtlpTraceExporter.SPAN_STATUS_ERROR : OtlpTraceExporter.SPAN_STATUS_OK,
                statusMessage,
                attrs);
    }

    private static boolean isErrorStepStatus(@Nullable String status) {
        return STEP_STATUS_FAILED.equalsIgnoreCase(status)
                || STEP_STATUS_FALLBACK_FAILED.equalsIgnoreCase(status)
                || STEP_STATUS_CANCELLED.equalsIgnoreCase(status);
    }

    @Nullable
    private static Object compactRawCandidates(@Nullable Object rawCandidates) {
        if (rawCandidates instanceof Map<?, ?> roundMap) {
            return compactRoundMap(roundMap);
        }
        if (rawCandidates instanceof List<?> rounds) {
            List<Object> compacted = new ArrayList<>(rounds.size());
            for (Object round : rounds) {
                compacted.add(round instanceof Map<?, ?> map ? compactRoundMap(map) : round);
            }
            return compacted;
        }
        return rawCandidates;
    }

    private static Map<String, Object> compactRoundMap(Map<?, ?> roundMap) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : roundMap.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (RagNodeContract.PAYLOAD_QUERY_RESULTS_KEY.equals(key)
                    && entry.getValue() instanceof List<?> queryResults) {
                List<Object> compactedQueries = new ArrayList<>(queryResults.size());
                for (Object queryObj : queryResults) {
                    compactedQueries.add(
                            queryObj instanceof Map<?, ?> queryMap
                                    ? compactQueryResult(queryMap)
                                    : queryObj);
                }
                copy.put(key, compactedQueries);
            } else {
                copy.put(key, entry.getValue());
            }
        }
        return copy;
    }

    private static Map<String, Object> compactQueryResult(Map<?, ?> queryMap) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : queryMap.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (RagNodeContract.PAYLOAD_HITS_KEY.equals(key)
                    && entry.getValue() instanceof List<?> hits) {
                List<Object> compactedHits = new ArrayList<>(hits.size());
                for (Object hitObj : hits) {
                    compactedHits.add(compactHit(hitObj));
                }
                copy.put(key, compactedHits);
            } else {
                copy.put(key, entry.getValue());
            }
        }
        return copy;
    }

    @Nullable
    private static Object compactHit(@Nullable Object hitObj) {
        if (!(hitObj instanceof Map<?, ?> hitMap)) {
            return hitObj;
        }
        Map<String, Object> hitCopy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> hitEntry : hitMap.entrySet()) {
            String hitKey = String.valueOf(hitEntry.getKey());
            if (!RagNodeContract.PAYLOAD_TEXT_KEY.equals(hitKey)) {
                hitCopy.put(hitKey, hitEntry.getValue());
            }
        }
        return hitCopy;
    }

    private static List<Map<String, Object>> toStepMetricMaps(List<NodeStepMetricRecord> metrics) {
        List<Map<String, Object>> out = new ArrayList<>(metrics.size());
        for (NodeStepMetricRecord metric : metrics) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put(KEY_NODE_ID, metric.nodeId());
            row.put(KEY_SUPERSTEP, metric.superstep());
            row.put(KEY_DURATION_MS, metric.durationMs());
            row.put(KEY_INPUT_TOKENS, metric.inputTokens());
            row.put(KEY_CACHED_INPUT_TOKENS, metric.cachedInputTokens());
            row.put(KEY_OUTPUT_TOKENS, metric.outputTokens());
            if (metric.ttftMs() != null) {
                row.put(KEY_TTFT_MS, metric.ttftMs());
            }
            row.put(KEY_STATUS, metric.status());
            if (metric.errorCode() != null) {
                row.put(KEY_ERROR_CODE, metric.errorCode());
            }
            out.add(row);
        }
        return out;
    }

    enum RawCandidateMode {
        COMPACT,
        FULL
    }

    record SpanExportContext(
            String traceId,
            String rootSpanId,
            @Nullable TraceParent parent,
            String graphVersionId,
            String runId,
            @Nullable String modelProfileId,
            long startUnixNano,
            long endUnixNano,
            String rootStatus,
            @Nullable String rootStatusMessage,
            List<NodeStepMetricRecord> metrics) {}
}
