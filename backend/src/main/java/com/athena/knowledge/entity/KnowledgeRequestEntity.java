package com.athena.knowledge.entity;

import com.athena.knowledge.enums.KnowledgeRequestOperation;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 知识库导入幂等请求记录实体（映射 knowledge_requests 表，复合主键 owner_id + operation + request_key）。
 */
@TableName("knowledge_requests")
public class KnowledgeRequestEntity {

    private String ownerId;
    private KnowledgeRequestOperation operation;
    private String idempotencyKey;
    private String requestFingerprint;
    private String documentId;
    private String versionId;
    private Instant createdAt;

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public KnowledgeRequestOperation getOperation() {
        return operation;
    }

    public void setOperation(KnowledgeRequestOperation operation) {
        this.operation = operation;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public void setRequestFingerprint(String requestFingerprint) {
        this.requestFingerprint = requestFingerprint;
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

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
