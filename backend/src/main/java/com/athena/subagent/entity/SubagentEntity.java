package com.athena.subagent.entity;

import com.athena.access.enums.VisibilityScope;
import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.subagent.enums.SubagentExecutionMode;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;
import org.springframework.lang.Nullable;

/**
 * 自定义 Subagent 配置持久化实体（对应 subagents 表）。
 */
@TableName(value = "subagents", autoResultMap = true)
public class SubagentEntity {

    @TableId
    private String id;

    private String slug;
    private String name;
    private String description;
    private String systemPrompt;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String modelProfileId;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> allowedToolIds;

    private Boolean enabled;
    private VisibilityScope visibilityScope;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String ownerDepartmentId;
    private Integer maxLlmRequests;
    private Integer timeoutSeconds;
    private SubagentExecutionMode executionMode;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    @Nullable
    private String graphSlug;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    @Nullable
    private String graphVersionId;
    private Boolean isBuiltin;
    private Integer version;
    private String createdBy;
    private Instant deletedAt;
    private Instant createdAt;
    private Instant updatedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getSlug() {
        return slug;
    }

    public void setSlug(String slug) {
        this.slug = slug;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getSystemPrompt() {
        return systemPrompt;
    }

    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    public String getModelProfileId() {
        return modelProfileId;
    }

    public void setModelProfileId(String modelProfileId) {
        this.modelProfileId = modelProfileId;
    }

    public List<String> getAllowedToolIds() {
        return allowedToolIds;
    }

    public void setAllowedToolIds(List<String> allowedToolIds) {
        this.allowedToolIds = allowedToolIds;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public VisibilityScope getVisibilityScope() {
        return visibilityScope;
    }

    public void setVisibilityScope(VisibilityScope visibilityScope) {
        this.visibilityScope = visibilityScope;
    }

    public String getOwnerDepartmentId() {
        return ownerDepartmentId;
    }

    public void setOwnerDepartmentId(String ownerDepartmentId) {
        this.ownerDepartmentId = ownerDepartmentId;
    }

    public Integer getMaxLlmRequests() {
        return maxLlmRequests;
    }

    public void setMaxLlmRequests(Integer maxLlmRequests) {
        this.maxLlmRequests = maxLlmRequests;
    }

    public Integer getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public SubagentExecutionMode getExecutionMode() {
        return executionMode;
    }

    public void setExecutionMode(SubagentExecutionMode executionMode) {
        this.executionMode = executionMode;
    }

    @Nullable
    public String getGraphSlug() {
        return graphSlug;
    }

    public void setGraphSlug(@Nullable String graphSlug) {
        this.graphSlug = graphSlug;
    }

    @Nullable
    public String getGraphVersionId() {
        return graphVersionId;
    }

    public void setGraphVersionId(@Nullable String graphVersionId) {
        this.graphVersionId = graphVersionId;
    }

    public Boolean getIsBuiltin() {
        return isBuiltin;
    }

    public void setIsBuiltin(Boolean isBuiltin) {
        this.isBuiltin = isBuiltin;
    }

    public Integer getVersion() {
        return version;
    }

    public void setVersion(Integer version) {
        this.version = version;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Instant deletedAt) {
        this.deletedAt = deletedAt;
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
