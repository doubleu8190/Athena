package com.athena.knowledge.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.PgVectorTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.util.Map;

/**
 * 知识库分片实体（映射 knowledge_chunks 表，含 pgvector 向量与 tsvector 全文索引）。
 */
@TableName(value = "knowledge_chunks", autoResultMap = true)
public class KnowledgeChunkEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String documentId;
    private String versionId;
    private Integer ordinal;
    private String content;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> locator;

    private Integer tokenCount;

    @TableField(exist = false)
    private String searchDocument;

    @TableField(typeHandler = PgVectorTypeHandler.class)
    private float[] embedding;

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

    public String getVersionId() {
        return versionId;
    }

    public void setVersionId(String versionId) {
        this.versionId = versionId;
    }

    public Integer getOrdinal() {
        return ordinal;
    }

    public void setOrdinal(Integer ordinal) {
        this.ordinal = ordinal;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public Map<String, Object> getLocator() {
        return locator;
    }

    public void setLocator(Map<String, Object> locator) {
        this.locator = locator;
    }

    public Integer getTokenCount() {
        return tokenCount;
    }

    public void setTokenCount(Integer tokenCount) {
        this.tokenCount = tokenCount;
    }

    public String getSearchDocument() {
        return searchDocument;
    }

    public void setSearchDocument(String searchDocument) {
        this.searchDocument = searchDocument;
    }

    public float[] getEmbedding() {
        return embedding;
    }

    public void setEmbedding(float[] embedding) {
        this.embedding = embedding;
    }
}
