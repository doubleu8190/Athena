package com.athena.tool.model;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/** 工具副作用对账对外请求与响应模型。 */
public final class ToolEffectModels {

    private ToolEffectModels() {}

    public record ToolEffectReconciliationItemResponse(
            String idempotencyKey,
            String runId,
            String threadId,
            String checkpointNs,
            String checkpointId,
            String taskId,
            int toolCallSeq,
            String protocolToolCallId,
            String toolId,
            String functionName,
            String toolKind,
            String sideEffectLevel,
            JsonNode arguments,
            JsonNode proposedArguments,
            String argumentsSha256,
            String status,
            String resultRef,
            String reconciliationStatus,
            String reconciliationReason,
            String reconciliationAction,
            String resolvedBy,
            Instant resolvedAt,
            String resolutionNote,
            String workerId,
            Long executionEpoch,
            Instant createdAt,
            Instant updatedAt) {}

    public record ToolEffectReconciliationListResponse(
            List<ToolEffectReconciliationItemResponse> items) {}

    public record ToolEffectReconciliationResolveRequest(
            @NotBlank @Size(max = 32) String action,
            @Size(max = 4000) String resultText,
            @Size(max = 2000) String note) {}
}
