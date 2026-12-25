package com.athena.graph.middleware;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class StepTelemetryCollector {

    public record LlmUsageSnapshot(
            Long ttftMs,
            int inputTokens,
            int cachedInputTokens,
            int outputTokens,
            String reasoningText) {

        public LlmUsageSnapshot(
                Long ttftMs, int inputTokens, int cachedInputTokens, int outputTokens) {
            this(ttftMs, inputTokens, cachedInputTokens, outputTokens, null);
        }
    }

    private static final class UsageBucket {
        private final AtomicLong ttftMs = new AtomicLong(-1L);
        private final AtomicInteger inputTokens = new AtomicInteger();
        private final AtomicInteger cachedInputTokens = new AtomicInteger();
        private final AtomicInteger outputTokens = new AtomicInteger();
        private volatile String reasoningText;

        void record(Long ttft, int input, int cached, int output) {
            if (ttft != null && ttft >= 0L) {
                ttftMs.compareAndSet(-1L, ttft);
            }
            if (input > 0) {
                inputTokens.addAndGet(input);
            }
            if (cached > 0) {
                cachedInputTokens.addAndGet(cached);
            }
            if (output > 0) {
                outputTokens.addAndGet(output);
            }
        }

        void recordReasoning(String reasoning) {
            if (reasoning != null && !reasoning.isBlank()) {
                this.reasoningText = reasoning;
            }
        }

        LlmUsageSnapshot snapshot() {
            long firstToken = ttftMs.get();
            return new LlmUsageSnapshot(
                    firstToken >= 0L ? firstToken : null,
                    inputTokens.get(),
                    cachedInputTokens.get(),
                    outputTokens.get(),
                    reasoningText);
        }
    }

    private final ConcurrentLinkedQueue<NodeStepMetricRecord> stepMetrics = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<ToolAuditRecord> toolAudits = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<String, UsageBucket> usageByTask = new ConcurrentHashMap<>();
    private final AtomicInteger totalTokens = new AtomicInteger();
    private final AtomicInteger totalInputTokens = new AtomicInteger();
    private final AtomicInteger totalCachedInputTokens = new AtomicInteger();
    private final AtomicInteger totalOutputTokens = new AtomicInteger();

    public void recordStepMetric(NodeStepMetricRecord metric) {
        if (metric != null) {
            stepMetrics.add(metric);
        }
    }

    public void recordToolAudit(ToolAuditRecord audit) {
        if (audit != null) {
            toolAudits.add(audit);
        }
    }

    public void recordLlmUsage(
            String taskKey, Long ttftMs, int inputTokens, int cachedInputTokens, int outputTokens) {
        int safeIn = Math.max(0, inputTokens);
        int safeCached = Math.max(0, cachedInputTokens);
        int safeOut = Math.max(0, outputTokens);
        totalInputTokens.addAndGet(safeIn);
        totalCachedInputTokens.addAndGet(safeCached);
        totalOutputTokens.addAndGet(safeOut);
        totalTokens.addAndGet(safeIn + safeOut);
        if (taskKey != null && !taskKey.isBlank()) {
            usageByTask.computeIfAbsent(taskKey, ignored -> new UsageBucket())
                    .record(ttftMs, safeIn, safeCached, safeOut);
        }
    }

    public void recordReasoning(String taskKey, String reasoningText) {
        if (taskKey == null || taskKey.isBlank() || reasoningText == null || reasoningText.isBlank()) {
            return;
        }
        usageByTask.computeIfAbsent(taskKey, ignored -> new UsageBucket())
                .recordReasoning(reasoningText);
    }

    public LlmUsageSnapshot consumeTaskUsage(String taskKey) {
        if (taskKey == null || taskKey.isBlank()) {
            return new LlmUsageSnapshot(null, 0, 0, 0, null);
        }
        UsageBucket bucket = usageByTask.remove(taskKey);
        return bucket == null ? new LlmUsageSnapshot(null, 0, 0, 0, null) : bucket.snapshot();
    }

    public int totalTokens() {
        return totalTokens.get();
    }

    public Map<String, Object> totalUsageSummary() {
        int in = totalInputTokens.get();
        int cached = totalCachedInputTokens.get();
        int out = totalOutputTokens.get();
        int total = totalTokens.get();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("input_tokens", in);
        summary.put("cached_input_tokens", cached);
        summary.put("output_tokens", out);
        summary.put("total_tokens", total);
        summary.put("complete", true);
        return summary;
    }

    public List<NodeStepMetricRecord> drainStepMetrics() {
        return drain(stepMetrics);
    }

    public List<ToolAuditRecord> drainToolAudits() {
        return drain(toolAudits);
    }

    private static <T> List<T> drain(ConcurrentLinkedQueue<T> queue) {
        List<T> drained = new ArrayList<>();
        T item;
        while ((item = queue.poll()) != null) {
            drained.add(item);
        }
        return List.copyOf(drained);
    }
}
