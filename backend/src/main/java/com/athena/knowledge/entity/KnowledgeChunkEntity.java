package com.athena.knowledge.entity;

import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.typehandler.ChunkLocatorTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 知识库分片实体（映射 knowledge_chunks 表，正文与来源定位）。
 */
@TableName(value = "knowledge_chunks", autoResultMap = true)
public class KnowledgeChunkEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String documentId;
    private String versionId;
    private Integer ordinal;
    private String content;

    @TableField(typeHandler = ChunkLocatorTypeHandler.class)
    private ChunkLocator locator;

    private Integer tokenCount;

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

    public ChunkLocator getLocator() {
        return locator;
    }

    public void setLocator(ChunkLocator locator) {
        this.locator = locator;
    }

    public Integer getTokenCount() {
        return tokenCount;
    }

    public void setTokenCount(Integer tokenCount) {
        this.tokenCount = tokenCount;
    }

}
