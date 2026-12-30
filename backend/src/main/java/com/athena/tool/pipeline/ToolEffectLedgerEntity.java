package com.athena.tool.pipeline;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.Instant;

@TableName(value = "tool_effect_ledger", autoResultMap = true)
public class ToolEffectLedgerEntity {

    @TableId private String idempotencyKey;
    private String threadId;
    private String runId;
    private String checkpointNs;
    private String checkpointId;
    private String taskId;
    private Integer toolCallSeq;
    private String protocolToolCallId;
    private String toolId;
    private String functionName;
    private String toolKind;
    private String sideEffectLevel;
    private String argumentsJson;
    private String proposedArgumentsJson;
    private String argumentsSha256;
    private String workerId;
    private Long executionEpoch;
    private ToolEffectStatus status;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String resultRef;

    private ToolEffectReconciliationStatus reconciliationStatus;
    private String reconciliationReason;
    private ToolEffectReconciliationAction reconciliationAction;
    private String resolvedBy;
    private Instant resolvedAt;
    private String resolutionNote;
    private Instant createdAt;
    private Instant updatedAt;

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getThreadId() {
        return threadId;
    }

    public void setThreadId(String threadId) {
        this.threadId = threadId;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getCheckpointNs() {
        return checkpointNs;
    }

    public void setCheckpointNs(String checkpointNs) {
        this.checkpointNs = checkpointNs;
    }

    public String getCheckpointId() {
        return checkpointId;
    }

    public void setCheckpointId(String checkpointId) {
        this.checkpointId = checkpointId;
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public Integer getToolCallSeq() {
        return toolCallSeq;
    }

    public void setToolCallSeq(Integer toolCallSeq) {
        this.toolCallSeq = toolCallSeq;
    }

    public String getProtocolToolCallId() {
        return protocolToolCallId;
    }

    public void setProtocolToolCallId(String protocolToolCallId) {
        this.protocolToolCallId = protocolToolCallId;
    }

    public String getToolId() {
        return toolId;
    }

    public void setToolId(String toolId) {
        this.toolId = toolId;
    }

    public String getFunctionName() {
        return functionName;
    }

    public void setFunctionName(String functionName) {
        this.functionName = functionName;
    }

    public String getToolKind() {
        return toolKind;
    }

    public void setToolKind(String toolKind) {
        this.toolKind = toolKind;
    }

    public String getSideEffectLevel() {
        return sideEffectLevel;
    }

    public void setSideEffectLevel(String sideEffectLevel) {
        this.sideEffectLevel = sideEffectLevel;
    }

    public String getArgumentsJson() {
        return argumentsJson;
    }

    public void setArgumentsJson(String argumentsJson) {
        this.argumentsJson = argumentsJson;
    }

    public String getProposedArgumentsJson() {
        return proposedArgumentsJson;
    }

    public void setProposedArgumentsJson(String proposedArgumentsJson) {
        this.proposedArgumentsJson = proposedArgumentsJson;
    }

    public String getArgumentsSha256() {
        return argumentsSha256;
    }

    public void setArgumentsSha256(String argumentsSha256) {
        this.argumentsSha256 = argumentsSha256;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public Long getExecutionEpoch() {
        return executionEpoch;
    }

    public void setExecutionEpoch(Long executionEpoch) {
        this.executionEpoch = executionEpoch;
    }

    public ToolEffectStatus getStatus() {
        return status;
    }

    public void setStatus(ToolEffectStatus status) {
        this.status = status;
    }

    public String getResultRef() {
        return resultRef;
    }

    public void setResultRef(String resultRef) {
        this.resultRef = resultRef;
    }

    public ToolEffectReconciliationStatus getReconciliationStatus() {
        return reconciliationStatus;
    }

    public void setReconciliationStatus(ToolEffectReconciliationStatus reconciliationStatus) {
        this.reconciliationStatus = reconciliationStatus;
    }

    public String getReconciliationReason() {
        return reconciliationReason;
    }

    public void setReconciliationReason(String reconciliationReason) {
        this.reconciliationReason = reconciliationReason;
    }

    public ToolEffectReconciliationAction getReconciliationAction() {
        return reconciliationAction;
    }

    public void setReconciliationAction(ToolEffectReconciliationAction reconciliationAction) {
        this.reconciliationAction = reconciliationAction;
    }

    public String getResolvedBy() {
        return resolvedBy;
    }

    public void setResolvedBy(String resolvedBy) {
        this.resolvedBy = resolvedBy;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(Instant resolvedAt) {
        this.resolvedAt = resolvedAt;
    }

    public String getResolutionNote() {
        return resolutionNote;
    }

    public void setResolutionNote(String resolutionNote) {
        this.resolutionNote = resolutionNote;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
