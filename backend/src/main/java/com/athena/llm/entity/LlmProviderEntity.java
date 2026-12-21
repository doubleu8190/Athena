package com.athena.llm.entity;

import com.athena.llm.enums.LlmProviderSyncStatus;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * LLM 供应商实例持久化实体（对应 llm_providers 表）。
 */
@TableName("llm_providers")
public class LlmProviderEntity {

    @TableId
    private String id;

    private String name;
    private String driverKey;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String baseUrl;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String catalogBaseUrl;

    private byte[] apiKeyCiphertext;
    private byte[] apiKeyNonce;
    private Integer apiKeyEncryptionKeyVersion;
    private Boolean enabled;
    private Instant lastSyncedAt;
    private LlmProviderSyncStatus lastSyncStatus;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String lastSyncError;

    private Instant deletedAt;
    private Integer version;
    private Instant createdAt;
    private Instant updatedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDriverKey() {
        return driverKey;
    }

    public void setDriverKey(String driverKey) {
        this.driverKey = driverKey;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getCatalogBaseUrl() {
        return catalogBaseUrl;
    }

    public void setCatalogBaseUrl(String catalogBaseUrl) {
        this.catalogBaseUrl = catalogBaseUrl;
    }

    public byte[] getApiKeyCiphertext() {
        return apiKeyCiphertext;
    }

    public void setApiKeyCiphertext(byte[] apiKeyCiphertext) {
        this.apiKeyCiphertext = apiKeyCiphertext;
    }

    public byte[] getApiKeyNonce() {
        return apiKeyNonce;
    }

    public void setApiKeyNonce(byte[] apiKeyNonce) {
        this.apiKeyNonce = apiKeyNonce;
    }

    public Integer getApiKeyEncryptionKeyVersion() {
        return apiKeyEncryptionKeyVersion;
    }

    public void setApiKeyEncryptionKeyVersion(Integer apiKeyEncryptionKeyVersion) {
        this.apiKeyEncryptionKeyVersion = apiKeyEncryptionKeyVersion;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Instant getLastSyncedAt() {
        return lastSyncedAt;
    }

    public void setLastSyncedAt(Instant lastSyncedAt) {
        this.lastSyncedAt = lastSyncedAt;
    }

    public LlmProviderSyncStatus getLastSyncStatus() {
        return lastSyncStatus;
    }

    public void setLastSyncStatus(LlmProviderSyncStatus lastSyncStatus) {
        this.lastSyncStatus = lastSyncStatus;
    }

    public String getLastSyncError() {
        return lastSyncError;
    }

    public void setLastSyncError(String lastSyncError) {
        this.lastSyncError = lastSyncError;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Instant deletedAt) {
        this.deletedAt = deletedAt;
    }

    public Integer getVersion() {
        return version;
    }

    public void setVersion(Integer version) {
        this.version = version;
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
