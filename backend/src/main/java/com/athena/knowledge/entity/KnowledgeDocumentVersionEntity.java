package com.athena.knowledge.entity;

import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.knowledge.enums.DocumentState;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;

/**
 * 知识库文档版本实体（映射 knowledge_document_versions 表）。
 */
@TableName(value = "knowledge_document_versions", autoResultMap = true)
public class KnowledgeDocumentVersionEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String documentId;
    private String ownerId;
    private String sourceId;
    private String sourceText;
    private String contentSha256;
    private String embeddingProfileId;
    private DocumentState status;
    private String errorCode;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> warnings;

    private Integer chunkCount;
    private Instant createdAt;
    private Instant completedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getDocumentId() {
        return documentId;
    }

    public void setDocumentId(String documentId) {
        this.documentId = documentId;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public String getSourceId() {
        return sourceId;
    }

    public void setSourceId(String sourceId) {
        this.sourceId = sourceId;
    }

    public String getSourceText() {
        return sourceText;
    }

    public void setSourceText(String sourceText) {
        this.sourceText = sourceText;
    }

    public String getContentSha256() {
        return contentSha256;
    }

    public void setContentSha256(String contentSha256) {
        this.contentSha256 = contentSha256;
    }

    public String getEmbeddingProfileId() {
        return embeddingProfileId;
    }

    public void setEmbeddingProfileId(String embeddingProfileId) {
        this.embeddingProfileId = embeddingProfileId;
    }

    public DocumentState getStatus() {
        return status;
    }

    public void setStatus(DocumentState status) {
        this.status = status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public List<String> getWarnings() {
        return warnings;
    }

    public void setWarnings(List<String> warnings) {
        this.warnings = warnings;
    }

    public Integer getChunkCount() {
        return chunkCount;
    }

    public void setChunkCount(Integer chunkCount) {
        this.chunkCount = chunkCount;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public void setCompletedAt(Instant completedAt) {
        this.completedAt = completedAt;
    }
}
