package com.athena.message.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.model.MessagePart;
import com.athena.message.typehandler.MessagePartListTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 公开会话消息持久化实体（对应 conversation_messages 表）。
 */
@TableName(value = "conversation_messages", autoResultMap = true)
public class ConversationMessageEntity {

    @TableField(exist = false)
    private boolean hasReasoning;

    public boolean getHasReasoning() {
        return hasReasoning;
    }

    public void setHasReasoning(boolean hasReasoning) {
        this.hasReasoning = hasReasoning;
    }

    @TableId
    private String id;

    private String sessionId;
    private ConversationMessageRole role;
    private ConversationMessageStatus status;
    private Long sequence;

    @TableField(typeHandler = MessagePartListTypeHandler.class)
    private List<MessagePart> parts;

    private String replyToMessageId;
    private String runId;
    private String contextTurnId;
    private String clientMessageId;
    private Instant createdAt;
    private Instant completedAt;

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

    public ConversationMessageRole getRole() {
        return role;
    }

    public void setRole(ConversationMessageRole role) {
        this.role = role;
    }

    public ConversationMessageStatus getStatus() {
        return status;
    }

    public void setStatus(ConversationMessageStatus status) {
        this.status = status;
    }

    public Long getSequence() {
        return sequence;
    }

    public void setSequence(Long sequence) {
        this.sequence = sequence;
    }

    public List<MessagePart> getParts() {
        return parts;
    }

    public void setParts(List<MessagePart> parts) {
        this.parts = parts;
    }

    public String getReplyToMessageId() {
        return replyToMessageId;
    }

    public void setReplyToMessageId(String replyToMessageId) {
        this.replyToMessageId = replyToMessageId;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getContextTurnId() {
        return contextTurnId;
    }

    public void setContextTurnId(String contextTurnId) {
        this.contextTurnId = contextTurnId;
    }

    public String getClientMessageId() {
        return clientMessageId;
    }

    public void setClientMessageId(String clientMessageId) {
        this.clientMessageId = clientMessageId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public void setCompletedAt(Instant completedAt) {
        this.completedAt = completedAt;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }
}
