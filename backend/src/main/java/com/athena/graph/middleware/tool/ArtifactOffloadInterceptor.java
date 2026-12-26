package com.athena.graph.middleware.tool;

import com.athena.common.Ids;
import com.athena.graph.artifact.ArtifactRef;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.NodeContext;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.middleware.ToolAuditRecord;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

public final class ArtifactOffloadInterceptor implements ToolInterceptor {

    private final GraphArtifactStore fallbackArtifactStore;
    private final int offloadThresholdBytes;

    public ArtifactOffloadInterceptor() {
        this(null, GraphArtifactStore.DEFAULT_OFFLOAD_THRESHOLD_BYTES);
    }

    public ArtifactOffloadInterceptor(GraphArtifactStore artifactStore, int offloadThresholdBytes) {
        this.fallbackArtifactStore = artifactStore;
        this.offloadThresholdBytes = Math.max(128, offloadThresholdBytes);
    }

    @Override
    public ToolInvocationResult intercept(ToolInvocation invocation, ToolInvocationChain next) {
        long startNs = System.nanoTime();
        ToolInvocationResult result = next.proceed(invocation);
        long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
        ToolInvocationResult timed = result.withDurationMs(durationMs);

        NodeContext ctx = invocation.nodeContext();
        GraphArtifactStore store = ctx != null && ctx.artifactStore() != null
                ? ctx.artifactStore()
                : fallbackArtifactStore;

        ToolInvocationResult finalResult = maybeOffload(timed, store, ctx);
        recordAudit(invocation, finalResult, ctx);
        return finalResult;
    }

    private ToolInvocationResult maybeOffload(
            ToolInvocationResult result, GraphArtifactStore store, NodeContext ctx) {
        if (!result.success() || store == null || ctx == null || result.outputText() == null) {
            return result;
        }
        int byteSize = result.outputText().getBytes(StandardCharsets.UTF_8).length;
        if (byteSize <= offloadThresholdBytes) {
            return result;
        }
        ArtifactRef ref = store.storeText(
                ctx.threadId(),
                result.outputText(),
                "text/plain",
                GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
        String condensed = "[artifact:" + ref.artifactId() + "] " + ref.summary();
        return result.withArtifact(ref, condensed);
    }

    private void recordAudit(
            ToolInvocation invocation, ToolInvocationResult result, NodeContext ctx) {
        if (ctx == null) {
            return;
        }
        StepTelemetryCollector collector = ctx.telemetryCollector();
        if (collector == null) {
            return;
        }
        String summaryText = extractSummary(result);
        String outputText = truncateText(result.outputText(), 4000);
        String ticketId = invocation.approvalMetadata().get("ticket_id") instanceof String s && !s.isBlank()
                ? s
                : null;
        collector.recordToolAudit(
                new ToolAuditRecord(
                        Ids.newId("aud"),
                        ctx.checkpointNs(),
                        invocation.toolId() == null ? invocation.functionName() : invocation.toolId(),
                        invocation.protocolToolCallId(),
                        invocation.functionName(),
                        invocation.toolKind(),
                        invocation.ordinal(),
                        invocation.proposedArguments(),
                        invocation.approved() ? invocation.arguments() : null,
                        invocation.approvedBy(),
                        invocation.approvedAt(),
                        ticketId,
                        result.artifactRef() == null ? null : result.artifactRef().artifactId(),
                        summaryText,
                        outputText,
                        result.success() ? "COMPLETED" : "FAILED",
                        result.durationMs(),
                        result.errorCode()));
    }

    private static String extractSummary(ToolInvocationResult result) {
        if (result.outcome() != null && result.outcome().get("summary") instanceof String s && !s.isBlank()) {
            return truncateText(s, 500);
        }
        if (result.artifactRef() != null && result.artifactRef().summary() != null) {
            return truncateText(result.artifactRef().summary(), 500);
        }
        return truncateText(result.outputText(), 300);
    }

    private static String truncateText(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars);
    }
}
