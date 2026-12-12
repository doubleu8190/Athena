package com.athena.run.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.run.enums.RunRequestOperation;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

/**
 * Run 命令幂等请求记录实体（对应 run_requests 表）。
 */
@TableName(value = "run_requests", autoResultMap = true)
public class RunRequestEntity {

    @TableId
    private String id;

    private String ownerId;
    private String sessionId;
    private RunRequestOperation operation;
    private String idempotencyKey;
    private String requestFingerprint;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> result;

    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public RunRequestOperation getOperation() {
        return operation;
    }

    public void setOperation(RunRequestOperation operation) {
        this.operation = operation;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public void setRequestFingerprint(String requestFingerprint) {
        this.requestFingerprint = requestFingerprint;
    }

    public Map<String, Object> getResult() {
        return result;
    }

    public void setResult(Map<String, Object> result) {
        this.result = result;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
