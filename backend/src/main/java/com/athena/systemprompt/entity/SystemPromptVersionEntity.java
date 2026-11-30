package com.athena.systemprompt.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 系统提示词不可变版本实体（对应 system_prompt_versions 表）。
 */
@TableName("system_prompt_versions")
public class SystemPromptVersionEntity {

    @TableId
    private String id;

    private String kind;
    private String content;
    private String createdBy;
    private Instant createdAt;
    private String restoredFromVersionId;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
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

    public String getRestoredFromVersionId() {
        return restoredFromVersionId;
    }

    public void setRestoredFromVersionId(String restoredFromVersionId) {
        this.restoredFromVersionId = restoredFromVersionId;
    }
}
