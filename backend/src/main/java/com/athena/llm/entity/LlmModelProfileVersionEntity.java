package com.athena.llm.entity;

import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.LlmSyncSource;
import com.athena.llm.enums.LlmSyncStatus;
import com.athena.llm.enums.TokenizerEncoding;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 模型配置版本持久化实体（对应 llm_model_profile_versions 表）。
 */
@TableName("llm_model_profile_versions")
public class LlmModelProfileVersionEntity {

    @TableId
    private String id;

    private String providerId;
    private String name;
    private LlmProtocol protocol;
    private String baseUrl;
    private String model;
    private Integer contextWindowTokens;
    private TokenizerEncoding tokenizerEncoding;
    private Boolean supportsStream;
    private Boolean supportsTools;
    private Boolean supportsParallelToolCalls;
    private Integer maxOutputTokens;
    private Integer requestTimeoutSeconds;
    private Integer executionTimeoutSeconds;
    private Integer maxConcurrency;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer maxRpm;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Double temperature;

    private Boolean enabled;
    private Boolean visibleToUsers;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String scenarioLabel;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String scenarioDescription;

    private Boolean supportsVision;
    private LlmSyncSource syncSource;
    private LlmSyncStatus syncStatus;
    private Instant lastSyncedAt;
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

    public String getProviderId() {
        return providerId;
    }

    public void setProviderId(String providerId) {
        this.providerId = providerId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public LlmProtocol getProtocol() {
        return protocol;
    }

    public void setProtocol(LlmProtocol protocol) {
        this.protocol = protocol;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public Integer getContextWindowTokens() {
        return contextWindowTokens;
    }

    public void setContextWindowTokens(Integer contextWindowTokens) {
        this.contextWindowTokens = contextWindowTokens;
    }

    public TokenizerEncoding getTokenizerEncoding() {
        return tokenizerEncoding;
    }

    public void setTokenizerEncoding(TokenizerEncoding tokenizerEncoding) {
        this.tokenizerEncoding = tokenizerEncoding;
    }

    public Boolean getSupportsStream() {
        return supportsStream;
    }

    public void setSupportsStream(Boolean supportsStream) {
        this.supportsStream = supportsStream;
    }

    public Boolean getSupportsTools() {
        return supportsTools;
    }

    public void setSupportsTools(Boolean supportsTools) {
        this.supportsTools = supportsTools;
    }

    public Boolean getSupportsParallelToolCalls() {
        return supportsParallelToolCalls;
    }

    public void setSupportsParallelToolCalls(Boolean supportsParallelToolCalls) {
        this.supportsParallelToolCalls = supportsParallelToolCalls;
    }

    public Integer getMaxOutputTokens() {
        return maxOutputTokens;
    }

    public void setMaxOutputTokens(Integer maxOutputTokens) {
        this.maxOutputTokens = maxOutputTokens;
    }

    public Integer getRequestTimeoutSeconds() {
        return requestTimeoutSeconds;
    }

    public void setRequestTimeoutSeconds(Integer requestTimeoutSeconds) {
        this.requestTimeoutSeconds = requestTimeoutSeconds;
    }

    public Integer getExecutionTimeoutSeconds() {
        return executionTimeoutSeconds;
    }

    public void setExecutionTimeoutSeconds(Integer executionTimeoutSeconds) {
        this.executionTimeoutSeconds = executionTimeoutSeconds;
    }

    public Integer getMaxConcurrency() {
        return maxConcurrency;
    }

    public void setMaxConcurrency(Integer maxConcurrency) {
        this.maxConcurrency = maxConcurrency;
    }

    public Integer getMaxRpm() {
        return maxRpm;
    }

    public void setMaxRpm(Integer maxRpm) {
        this.maxRpm = maxRpm;
    }

    public Double getTemperature() {
        return temperature;
    }

    public void setTemperature(Double temperature) {
        this.temperature = temperature;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Boolean getVisibleToUsers() {
        return visibleToUsers;
    }

    public void setVisibleToUsers(Boolean visibleToUsers) {
        this.visibleToUsers = visibleToUsers;
    }

    public String getScenarioLabel() {
        return scenarioLabel;
    }

    public void setScenarioLabel(String scenarioLabel) {
        this.scenarioLabel = scenarioLabel;
    }

    public String getScenarioDescription() {
        return scenarioDescription;
    }

    public void setScenarioDescription(String scenarioDescription) {
        this.scenarioDescription = scenarioDescription;
    }

    public Boolean getSupportsVision() {
        return supportsVision;
    }

    public void setSupportsVision(Boolean supportsVision) {
        this.supportsVision = supportsVision;
    }

    public LlmSyncSource getSyncSource() {
        return syncSource;
    }

    public void setSyncSource(LlmSyncSource syncSource) {
        this.syncSource = syncSource;
    }

    public LlmSyncStatus getSyncStatus() {
        return syncStatus;
    }

    public void setSyncStatus(LlmSyncStatus syncStatus) {
        this.syncStatus = syncStatus;
    }

    public Instant getLastSyncedAt() {
        return lastSyncedAt;
    }

    public void setLastSyncedAt(Instant lastSyncedAt) {
        this.lastSyncedAt = lastSyncedAt;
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
