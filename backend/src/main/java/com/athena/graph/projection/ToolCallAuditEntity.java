package com.athena.graph.projection;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

@TableName(value = "tool_call_audit", autoResultMap = true)
public class ToolCallAuditEntity {

    @TableId
    private String id;
    private String threadId;
    private String branchId;
    private String runId;
    private String sessionId;
    private String checkpointNs;
    private String checkpointId;
    private String toolId;
    private String protocolToolCallId;
    private String functionName;
    private String toolKind;
    private Long ordinal;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> proposedArguments;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> approvedArguments;
    private String approvedBy;
    private Instant approvedAt;
    private String ticketId;
    private String resultArtifactId;
    private String summaryText;
    private String outputText;
    private String status;
    private Long durationMs;
    private String errorCode;
    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getThreadId() {
        return threadId;
    }

    public void setThreadId(String threadId) {
        this.threadId = threadId;
    }

    public String getBranchId() {
        return branchId;
    }

    public void setBranchId(String branchId) {
        this.branchId = branchId;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getProtocolToolCallId() {
        return protocolToolCallId;
    }

    public void setProtocolToolCallId(String protocolToolCallId) {
        this.protocolToolCallId = protocolToolCallId;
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

    public Long getOrdinal() {
        return ordinal;
    }

    public void setOrdinal(Long ordinal) {
        this.ordinal = ordinal;
    }

    public String getSummaryText() {
        return summaryText;
    }

    public void setSummaryText(String summaryText) {
        this.summaryText = summaryText;
    }

    public String getOutputText() {
        return outputText;
    }

    public void setOutputText(String outputText) {
        this.outputText = outputText;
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

    public String getToolId() {
        return toolId;
    }

    public void setToolId(String toolId) {
        this.toolId = toolId;
    }

    public Map<String, Object> getProposedArguments() {
        return proposedArguments;
    }

    public void setProposedArguments(Map<String, Object> proposedArguments) {
        this.proposedArguments = proposedArguments;
    }

    public Map<String, Object> getApprovedArguments() {
        return approvedArguments;
    }

    public void setApprovedArguments(Map<String, Object> approvedArguments) {
        this.approvedArguments = approvedArguments;
    }

    public String getApprovedBy() {
        return approvedBy;
    }

    public void setApprovedBy(String approvedBy) {
        this.approvedBy = approvedBy;
    }

    public Instant getApprovedAt() {
        return approvedAt;
    }

    public void setApprovedAt(Instant approvedAt) {
        this.approvedAt = approvedAt;
    }

    public String getTicketId() {
        return ticketId;
    }

    public void setTicketId(String ticketId) {
        this.ticketId = ticketId;
    }

    public String getResultArtifactId() {
        return resultArtifactId;
    }

    public void setResultArtifactId(String resultArtifactId) {
        this.resultArtifactId = resultArtifactId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Long getDurationMs() {
        return durationMs;
    }

    public void setDurationMs(Long durationMs) {
        this.durationMs = durationMs;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
