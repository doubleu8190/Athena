package com.athena.run.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.run.enums.RunEventType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

/**
 * Run 生命周期事件流实体（对应 run_events 表）。
 */
@TableName(value = "run_events", autoResultMap = true)
public class RunEventEntity {

    @TableId
    private String id;

    private String runId;
    private String sessionId;
    private Long sequence;
    private RunEventType type;
    private Instant createdAt;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> payload;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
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

    public Long getSequence() {
        return sequence;
    }

    public void setSequence(Long sequence) {
        this.sequence = sequence;
    }

    public RunEventType getType() {
        return type;
    }

    public void setType(RunEventType type) {
        this.type = type;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public void setPayload(Map<String, Object> payload) {
        this.payload = payload;
    }
}
