package com.athena.project.entity;

import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;

/**
 * 项目目录持久化实体（对应 projects 表）。
 */
@TableName(value = "projects", autoResultMap = true)
public class ProjectEntity {

    @TableId
    private String id;

    private String ownerId;
    private String name;
    private String description;
    private String instructions;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> defaultSkillIds;

    private Instant createdAt;
    private Instant updatedAt;
    private Instant deletedTime;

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

    public String getInstructions() {
        return instructions;
    }

    public void setInstructions(String instructions) {
        this.instructions = instructions;
    }

    public List<String> getDefaultSkillIds() {
        return defaultSkillIds;
    }

    public void setDefaultSkillIds(List<String> defaultSkillIds) {
        this.defaultSkillIds = defaultSkillIds;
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

    public Instant getDeletedTime() {
        return deletedTime;
    }

    public void setDeletedTime(Instant deletedTime) {
        this.deletedTime = deletedTime;
    }
}
