package com.athena.graph.checkpoint.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.model.GraphRunUsage;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

@TableName(value = "graph_runs", autoResultMap = true)
public class GraphRunEntity {

    @TableId
    private String id;
    private String threadId;
    private String branchId;
    private String graphVersionId;
    private String sessionId;
    private String ownerId;
    private String origin;
    private String evalTrialId;
    private String modelProfileId;
    private String retryOfRunId;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> metadata;
    private GraphRunTriggerType triggerType;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> triggerPayload;
    private String startCheckpointId;
    private String headCheckpointId;
    private GraphRunStatus status;
    private String workerId;
    private Long executionEpoch;
    private Integer maxAttempts;
    private Instant leaseExpiresAt;
    private Instant executionDeadlineAt;
    private Instant cancelRequestedAt;
    @TableField(typeHandler = JsonbTypeHandler.class)
    private GraphRunUsage usage;
    private String errorCode;
    private Instant queuedAt;
    private Instant startedAt;
    private Instant finishedAt;
    private Instant createdAt;
    private Instant updatedAt;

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

    public String getGraphVersionId() {
        return graphVersionId;
    }

    public void setGraphVersionId(String graphVersionId) {
        this.graphVersionId = graphVersionId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public String getOrigin() {
        return origin;
    }

    public void setOrigin(String origin) {
        this.origin = origin;
    }

    public String getEvalTrialId() {
        return evalTrialId;
    }

    public void setEvalTrialId(String evalTrialId) {
        this.evalTrialId = evalTrialId;
    }

    public String getModelProfileId() {
        return modelProfileId;
    }

    public void setModelProfileId(String modelProfileId) {
        this.modelProfileId = modelProfileId;
    }

    public String getRetryOfRunId() {
        return retryOfRunId;
    }

    public void setRetryOfRunId(String retryOfRunId) {
        this.retryOfRunId = retryOfRunId;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }

    public GraphRunTriggerType getTriggerType() {
        return triggerType;
    }

    public void setTriggerType(GraphRunTriggerType triggerType) {
        this.triggerType = triggerType;
    }

    public Map<String, Object> getTriggerPayload() {
        return triggerPayload;
    }

    public void setTriggerPayload(Map<String, Object> triggerPayload) {
        this.triggerPayload = triggerPayload;
    }

    public String getStartCheckpointId() {
        return startCheckpointId;
    }

    public void setStartCheckpointId(String startCheckpointId) {
        this.startCheckpointId = startCheckpointId;
    }

    public String getHeadCheckpointId() {
        return headCheckpointId;
    }

    public void setHeadCheckpointId(String headCheckpointId) {
        this.headCheckpointId = headCheckpointId;
    }

    public GraphRunStatus getStatus() {
        return status;
    }

    public void setStatus(GraphRunStatus status) {
        this.status = status;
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

    public Integer getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(Integer maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public void setLeaseExpiresAt(Instant leaseExpiresAt) {
        this.leaseExpiresAt = leaseExpiresAt;
    }

    public Instant getExecutionDeadlineAt() {
        return executionDeadlineAt;
    }

    public void setExecutionDeadlineAt(Instant executionDeadlineAt) {
        this.executionDeadlineAt = executionDeadlineAt;
    }

    public Instant getCancelRequestedAt() {
        return cancelRequestedAt;
    }

    public void setCancelRequestedAt(Instant cancelRequestedAt) {
        this.cancelRequestedAt = cancelRequestedAt;
    }

    public GraphRunUsage getUsage() {
        return usage;
    }

    public void setUsage(GraphRunUsage usage) {
        this.usage = usage;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public Instant getQueuedAt() {
        return queuedAt;
    }

    public void setQueuedAt(Instant queuedAt) {
        this.queuedAt = queuedAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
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
