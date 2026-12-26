package com.athena.graph.checkpoint.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.config.typehandler.StringArrayTypeHandler;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.model.EscalationPolicy;
import com.athena.graph.checkpoint.model.InterruptRoutingPolicy;
import com.athena.graph.core.InterruptType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@TableName(value = "interrupt_tickets", autoResultMap = true)
public class InterruptTicketEntity {

    @TableId
    private String id;
    private String threadId;
    private String runId;
    private String checkpointNs;
    private String checkpointId;
    private String taskId;
    private String initiatorId;
    private InterruptType interruptType;
    @TableField(typeHandler = JsonbTypeHandler.class)
    private InterruptRoutingPolicy routingPolicy;
    @TableField(typeHandler = StringArrayTypeHandler.class)
    private List<String> assignedActorIds;
    @TableField(typeHandler = StringArrayTypeHandler.class)
    private List<String> assignedRoleIds;
    private String approvalMode;
    @TableField(typeHandler = StringArrayTypeHandler.class)
    private List<String> requiredActorIds;
    private String timeoutAction;
    @TableField(typeHandler = JsonbTypeHandler.class)
    private EscalationPolicy escalationPolicy;
    private String summaryForInitiator;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> payload;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> editableSchema;
    private InterruptTicketStatus status;
    private String resolvedBy;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> decision;
    private Instant expiresAt;
    private Instant resolvedAt;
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

    public InterruptType getInterruptType() {
        return interruptType;
    }

    public void setInterruptType(InterruptType interruptType) {
        this.interruptType = interruptType;
    }

    public InterruptRoutingPolicy getRoutingPolicy() {
        return routingPolicy;
    }

    public void setRoutingPolicy(InterruptRoutingPolicy routingPolicy) {
        this.routingPolicy = routingPolicy;
    }

    public List<String> getAssignedActorIds() {
        return assignedActorIds;
    }

    public void setAssignedActorIds(List<String> assignedActorIds) {
        this.assignedActorIds = assignedActorIds;
    }

    public List<String> getAssignedRoleIds() {
        return assignedRoleIds;
    }

    public void setAssignedRoleIds(List<String> assignedRoleIds) {
        this.assignedRoleIds = assignedRoleIds;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public void setPayload(Map<String, Object> payload) {
        this.payload = payload;
    }

    public Map<String, Object> getEditableSchema() {
        return editableSchema;
    }

    public void setEditableSchema(Map<String, Object> editableSchema) {
        this.editableSchema = editableSchema;
    }

    public InterruptTicketStatus getStatus() {
        return status;
    }

    public void setStatus(InterruptTicketStatus status) {
        this.status = status;
    }

    public String getResolvedBy() {
        return resolvedBy;
    }

    public void setResolvedBy(String resolvedBy) {
        this.resolvedBy = resolvedBy;
    }

    public Map<String, Object> getDecision() {
        return decision;
    }

    public void setDecision(Map<String, Object> decision) {
        this.decision = decision;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(Instant resolvedAt) {
        this.resolvedAt = resolvedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public String getInitiatorId() {
        return initiatorId;
    }

    public void setInitiatorId(String initiatorId) {
        this.initiatorId = initiatorId;
    }

    public String getApprovalMode() {
        return approvalMode;
    }

    public void setApprovalMode(String approvalMode) {
        this.approvalMode = approvalMode;
    }

    public List<String> getRequiredActorIds() {
        return requiredActorIds;
    }

    public void setRequiredActorIds(List<String> requiredActorIds) {
        this.requiredActorIds = requiredActorIds;
    }

    public String getTimeoutAction() {
        return timeoutAction;
    }

    public void setTimeoutAction(String timeoutAction) {
        this.timeoutAction = timeoutAction;
    }

    public EscalationPolicy getEscalationPolicy() {
        return escalationPolicy;
    }

    public void setEscalationPolicy(EscalationPolicy escalationPolicy) {
        this.escalationPolicy = escalationPolicy;
    }

    public String getSummaryForInitiator() {
        return summaryForInitiator;
    }

    public void setSummaryForInitiator(String summaryForInitiator) {
        this.summaryForInitiator = summaryForInitiator;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
