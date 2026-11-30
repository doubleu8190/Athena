package com.athena.auth.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 服务端可撤销登录会话实体（映射 auth_sessions 表）。
 */
@TableName("auth_sessions")
public class AuthSessionEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    private String tokenHash;
    private Instant expiresAt;
    private Instant revokedTime;
    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getTokenHash() {
        return tokenHash;
    }

    public void setTokenHash(String tokenHash) {
        this.tokenHash = tokenHash;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Instant getRevokedTime() {
        return revokedTime;
    }

    public void setRevokedTime(Instant revokedTime) {
        this.revokedTime = revokedTime;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
