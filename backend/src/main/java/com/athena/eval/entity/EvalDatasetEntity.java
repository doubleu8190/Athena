package com.athena.eval.entity;

import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;

/**
 * 评测集主表实体（映射 eval_datasets）。
 */
@TableName(value = "eval_datasets", autoResultMap = true)
public class EvalDatasetEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String slug;
    private String name;
    private String description;
    private Integer latestVersionNo;
    private Boolean draftDirty;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> tagsJson;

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

    public Integer getLatestVersionNo() {
        return latestVersionNo;
    }

    public void setLatestVersionNo(Integer latestVersionNo) {
        this.latestVersionNo = latestVersionNo;
    }

    public Boolean getDraftDirty() {
        return draftDirty;
    }

    public void setDraftDirty(Boolean draftDirty) {
        this.draftDirty = draftDirty;
    }

    public List<String> getTagsJson() {
        return tagsJson;
    }

    public void setTagsJson(List<String> tagsJson) {
        this.tagsJson = tagsJson;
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
