package com.athena.graph.checkpoint.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.StringArrayTypeHandler;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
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
    private InterruptType interruptType;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> routingPolicy;
    @TableField(typeHandler = StringArrayTypeHandler.class)
    private List<String> assignedActorIds;
    @TableField(typeHandler = StringArrayTypeHandler.class)
    private List<String> assignedRoleIds;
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

    public Map<String, Object> getRoutingPolicy() {
        return routingPolicy;
    }

    public void setRoutingPolicy(Map<String, Object> routingPolicy) {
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
}
