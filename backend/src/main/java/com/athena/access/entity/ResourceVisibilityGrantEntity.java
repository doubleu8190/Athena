package com.athena.access.entity;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 资源可见性授权实体（映射 resource_visibility_grants 表）。
 */
@TableName("resource_visibility_grants")
public class ResourceVisibilityGrantEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private ResourceType resourceType;
    private String resourceId;
    private GrantTargetType targetType;
    private String targetId;
    private Boolean includeSubdepartments;
    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public ResourceType getResourceType() {
        return resourceType;
    }

    public void setResourceType(ResourceType resourceType) {
        this.resourceType = resourceType;
    }

    public String getResourceId() {
        return resourceId;
    }

    public void setResourceId(String resourceId) {
        this.resourceId = resourceId;
    }

    public GrantTargetType getTargetType() {
        return targetType;
    }

    public void setTargetType(GrantTargetType targetType) {
        this.targetType = targetType;
    }

    public String getTargetId() {
        return targetId;
    }

    public void setTargetId(String targetId) {
        this.targetId = targetId;
    }

    public Boolean getIncludeSubdepartments() {
        return includeSubdepartments;
    }

    public void setIncludeSubdepartments(Boolean includeSubdepartments) {
        this.includeSubdepartments = includeSubdepartments;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
