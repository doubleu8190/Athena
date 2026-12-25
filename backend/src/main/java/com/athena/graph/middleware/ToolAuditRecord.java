package com.athena.graph.middleware;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record ToolAuditRecord(
        String auditId,
        String checkpointNs,
        String toolId,
        String protocolToolCallId,
        String functionName,
        String toolKind,
        long ordinal,
        Map<String, Object> proposedArguments,
        Map<String, Object> approvedArguments,
        String approvedBy,
        Instant approvedAt,
        String ticketId,
        String resultArtifactId,
        String summaryText,
        String outputText,
        String status,
        Long durationMs,
        String errorCode) {

    public ToolAuditRecord {
        checkpointNs = checkpointNs == null ? "" : checkpointNs;
        toolKind = toolKind == null || toolKind.isBlank() ? "builtin" : toolKind;
        proposedArguments = proposedArguments == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(proposedArguments));
        approvedArguments = approvedArguments == null
                ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(approvedArguments));
        status = status == null || status.isBlank() ? "COMPLETED" : status;
    }

    public ToolAuditRecord(
            String auditId,
            String checkpointNs,
            String toolId,
            String protocolToolCallId,
            String functionName,
            String toolKind,
            long ordinal,
            Map<String, Object> proposedArguments,
            Map<String, Object> approvedArguments,
            String approvedBy,
            Instant approvedAt,
            String resultArtifactId,
            String summaryText,
            String outputText,
            String status,
            Long durationMs,
            String errorCode) {
        this(
                auditId,
                checkpointNs,
                toolId,
                protocolToolCallId,
                functionName,
                toolKind,
                ordinal,
                proposedArguments,
                approvedArguments,
                approvedBy,
                approvedAt,
                null,
                resultArtifactId,
                summaryText,
                outputText,
                status,
                durationMs,
                errorCode);
    }

    public ToolAuditRecord(
            String auditId,
            String checkpointNs,
            String toolId,
            Map<String, Object> proposedArguments,
            Map<String, Object> approvedArguments,
            String approvedBy,
            Instant approvedAt,
            String resultArtifactId,
            String status,
            Long durationMs,
            String errorCode) {
        this(
                auditId,
                checkpointNs,
                toolId,
                null,
                toolId,
                "builtin",
                0L,
                proposedArguments,
                approvedArguments,
                approvedBy,
                approvedAt,
                null,
                resultArtifactId,
                null,
                null,
                status,
                durationMs,
                errorCode);
    }
}
