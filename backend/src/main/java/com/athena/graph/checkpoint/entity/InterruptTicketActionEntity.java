package com.athena.graph.checkpoint.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

@TableName(value = "interrupt_ticket_actions", autoResultMap = true)
public class InterruptTicketActionEntity {

    @TableId
    private String id;
    private String ticketId;
    private String actorId;
    private String actionType;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> editedPayload;
    private String targetActorId;
    private String comment;
    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getTicketId() {
        return ticketId;
    }

    public void setTicketId(String ticketId) {
        this.ticketId = ticketId;
    }

    public String getActorId() {
        return actorId;
    }

    public void setActorId(String actorId) {
        this.actorId = actorId;
    }

    public String getActionType() {
        return actionType;
    }

    public void setActionType(String actionType) {
        this.actionType = actionType;
    }

    public Map<String, Object> getEditedPayload() {
        return editedPayload;
    }

    public void setEditedPayload(Map<String, Object> editedPayload) {
        this.editedPayload = editedPayload;
    }

    public String getTargetActorId() {
        return targetActorId;
    }

    public void setTargetActorId(String targetActorId) {
        this.targetActorId = targetActorId;
    }

    public String getComment() {
        return comment;
    }

    public void setComment(String comment) {
        this.comment = comment;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
