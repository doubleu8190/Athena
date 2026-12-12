package com.athena.file.entity;

import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.enums.SessionFileSource;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 会话文件元数据实体（对应 session_files 表）。
 */
@TableName("session_files")
public class SessionFileEntity {

    @TableId
    private String id;

    private String sessionId;
    private String ownerId;
    private SessionFileSource source;
    private String filename;
    private String label;
    private String mimeType;
    private Long sizeBytes;
    private String contentSha256;
    private String objectKey;
    private String sourceToolCallId;
    private Integer outputIndex;
    private String idempotencyKey;
    private String requestFingerprint;
    private FileExtractionStatus extractionStatus;
    private String extractedTextObjectKey;
    private Long extractedTextBytes;
    private String extractionErrorCode;
    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public SessionFileSource getSource() {
        return source;
    }

    public void setSource(SessionFileSource source) {
        this.source = source;
    }

    public String getFilename() {
        return filename;
    }

    public void setFilename(String filename) {
        this.filename = filename;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public String getMimeType() {
        return mimeType;
    }

    public void setMimeType(String mimeType) {
        this.mimeType = mimeType;
    }

    public Long getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(Long sizeBytes) {
        this.sizeBytes = sizeBytes;
    }

    public String getContentSha256() {
        return contentSha256;
    }

    public void setContentSha256(String contentSha256) {
        this.contentSha256 = contentSha256;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public void setObjectKey(String objectKey) {
        this.objectKey = objectKey;
    }

    public String getSourceToolCallId() {
        return sourceToolCallId;
    }

    public void setSourceToolCallId(String sourceToolCallId) {
        this.sourceToolCallId = sourceToolCallId;
    }

    public Integer getOutputIndex() {
        return outputIndex;
    }

    public void setOutputIndex(Integer outputIndex) {
        this.outputIndex = outputIndex;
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

    public FileExtractionStatus getExtractionStatus() {
        return extractionStatus;
    }

    public void setExtractionStatus(FileExtractionStatus extractionStatus) {
        this.extractionStatus = extractionStatus;
    }

    public String getExtractedTextObjectKey() {
        return extractedTextObjectKey;
    }

    public void setExtractedTextObjectKey(String extractedTextObjectKey) {
        this.extractedTextObjectKey = extractedTextObjectKey;
    }

    public Long getExtractedTextBytes() {
        return extractedTextBytes;
    }

    public void setExtractedTextBytes(Long extractedTextBytes) {
        this.extractedTextBytes = extractedTextBytes;
    }

    public String getExtractionErrorCode() {
        return extractionErrorCode;
    }

    public void setExtractionErrorCode(String extractionErrorCode) {
        this.extractionErrorCode = extractionErrorCode;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
