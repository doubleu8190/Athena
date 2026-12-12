package com.athena.message.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.model.MessagePart;
import com.athena.message.typehandler.MessagePartListTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 内部模型执行轨迹消息持久化实体（对应 execution_messages 表）。
 */
@TableName(value = "execution_messages", autoResultMap = true)
public class ExecutionMessageEntity {

    @TableId
    private String id;

    private String sessionId;
    private String runId;
    private String threadId;
    private Long sequence;
    private ExecutionMessageRole role;

    @TableField(typeHandler = MessagePartListTypeHandler.class)
    private List<MessagePart> parts;

    private String protocolToolCallId;
    private String sourceMessageId;
    private Instant createdAt;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> metadata;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getThreadId() {
        return threadId;
    }

    public void setThreadId(String threadId) {
        this.threadId = threadId;
    }

    public Long getSequence() {
        return sequence;
    }

    public void setSequence(Long sequence) {
        this.sequence = sequence;
    }

    public ExecutionMessageRole getRole() {
        return role;
    }

    public void setRole(ExecutionMessageRole role) {
        this.role = role;
    }

    public List<MessagePart> getParts() {
        return parts;
    }

    public void setParts(List<MessagePart> parts) {
        this.parts = parts;
    }

    public String getProtocolToolCallId() {
        return protocolToolCallId;
    }

    public void setProtocolToolCallId(String protocolToolCallId) {
        this.protocolToolCallId = protocolToolCallId;
    }

    public String getSourceMessageId() {
        return sourceMessageId;
    }

    public void setSourceMessageId(String sourceMessageId) {
        this.sourceMessageId = sourceMessageId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }
}
