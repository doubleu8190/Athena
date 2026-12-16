package com.athena.skill.entity;

import com.athena.access.enums.VisibilityScope;
import com.athena.skill.enums.SkillFormat;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 技能主表持久化实体（对应 skills 表）。
 */
@TableName(value = "skills", autoResultMap = true)
public class SkillEntity {

    @TableId
    private String id;

    private String slug;
    private VisibilityScope visibilityScope;
    private String ownerId;
    private String ownerDepartmentId;
    private Instant deletedAt;
    private String currentVersionId;
    private Boolean enabled;
    private Boolean scriptRequiresApproval;
    private SkillFormat format;
    private Boolean featured;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String starterPrompt;
    private Integer version;
    private String createdBy;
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

    public VisibilityScope getVisibilityScope() {
        return visibilityScope;
    }

    public void setVisibilityScope(VisibilityScope visibilityScope) {
        this.visibilityScope = visibilityScope;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public String getOwnerDepartmentId() {
        return ownerDepartmentId;
    }

    public void setOwnerDepartmentId(String ownerDepartmentId) {
        this.ownerDepartmentId = ownerDepartmentId;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Instant deletedAt) {
        this.deletedAt = deletedAt;
    }

    public String getCurrentVersionId() {
        return currentVersionId;
    }

    public void setCurrentVersionId(String currentVersionId) {
        this.currentVersionId = currentVersionId;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Boolean getScriptRequiresApproval() {
        return scriptRequiresApproval;
    }

    public void setScriptRequiresApproval(Boolean scriptRequiresApproval) {
        this.scriptRequiresApproval = scriptRequiresApproval;
    }

    public SkillFormat getFormat() {
        return format;
    }

    public void setFormat(SkillFormat format) {
        this.format = format;
    }

    public Boolean getFeatured() {
        return featured;
    }

    public void setFeatured(Boolean featured) {
        this.featured = featured;
    }

    public String getStarterPrompt() {
        return starterPrompt;
    }

    public void setStarterPrompt(String starterPrompt) {
        this.starterPrompt = starterPrompt;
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
