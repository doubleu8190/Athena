package com.athena.knowledge.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 项目与知识库绑定关系实体（映射 project_knowledge_bases 表，复合主键 project_id + knowledge_base_id）。
 */
@TableName("project_knowledge_bases")
public class ProjectKnowledgeBaseEntity {

    private String projectId;
    private String knowledgeBaseId;
    private String ownerId;
    private Instant createdAt;

    public String getProjectId() {
        return projectId;
    }

    public void setProjectId(String projectId) {
        this.projectId = projectId;
    }

    public String getKnowledgeBaseId() {
        return knowledgeBaseId;
    }

    public void setKnowledgeBaseId(String knowledgeBaseId) {
        this.knowledgeBaseId = knowledgeBaseId;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
