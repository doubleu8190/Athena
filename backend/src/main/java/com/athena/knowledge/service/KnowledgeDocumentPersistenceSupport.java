package com.athena.knowledge.service;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.entity.KnowledgeJobEntity;
import com.athena.knowledge.entity.KnowledgeRequestEntity;
import com.athena.knowledge.entity.KnowledgeSourceEntity;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.enums.KnowledgeJobKind;
import com.athena.knowledge.enums.KnowledgeJobState;
import com.athena.knowledge.enums.KnowledgeRequestOperation;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeRequestMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeImportResponse;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 知识库文档落库、原件上传、幂等校验与输入归一化辅助类（由 {@link KnowledgeDocumentService} 复用）。
 */
final class KnowledgeDocumentPersistenceSupport {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeDocumentPersistenceSupport.class);
    private static final ObjectMapper CANONICAL_MAPPER = JacksonConfig.sharedJsonMapper();

    private final KnowledgeSourceMapper sourceMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentVersionMapper versionMapper;
    private final KnowledgeJobMapper jobMapper;
    private final KnowledgeRequestMapper requestMapper;
    private final ObjectStorageService objectStorageService;
    private final RemoteEmbeddingClient embeddingClient;

    KnowledgeDocumentPersistenceSupport(
            KnowledgeSourceMapper sourceMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeDocumentVersionMapper versionMapper,
            KnowledgeJobMapper jobMapper,
            KnowledgeRequestMapper requestMapper,
            ObjectStorageService objectStorageService,
            RemoteEmbeddingClient embeddingClient) {
        this.sourceMapper = sourceMapper;
        this.documentMapper = documentMapper;
        this.versionMapper = versionMapper;
        this.jobMapper = jobMapper;
        this.requestMapper = requestMapper;
        this.objectStorageService = objectStorageService;
        this.embeddingClient = embeddingClient;
    }

    KnowledgeImportResponse checkIdempotentReplay(
            String owner,
            String baseId,
            KnowledgeRequestOperation operation,
            String key,
            String requestHash) {
        KnowledgeRequestEntity existing = requestMapper.findByKey(owner, operation, key);
        if (existing == null) {
            return null;
        }
        if (!requestHash.equals(existing.getRequestFingerprint())) {
            throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
        }
        return new KnowledgeImportResponse(
                existing.getDocumentId(),
                existing.getVersionId(),
                DocumentState.QUEUED,
                statusUrl(baseId, existing.getDocumentId()));
    }

    void checkOwnerQuota(String ownerId, long additionalBytes, int additionalDocs) {
        long activeDocs = documentMapper.countActiveByOwnerId(ownerId);
        if (activeDocs + additionalDocs > KnowledgeDocumentService.MAX_OWNER_DOCUMENTS) {
            throw new DomainException(
                    HttpStatus.TOO_MANY_REQUESTS, "knowledge_document_quota_exceeded");
        }
        long usedBytes = sourceMapper.sumBytesByOwnerId(ownerId);
        if (usedBytes + additionalBytes > KnowledgeDocumentService.MAX_OWNER_STORAGE_BYTES) {
            throw new DomainException(
                    HttpStatus.TOO_MANY_REQUESTS, "knowledge_storage_quota_exceeded");
        }
    }

    String storeFileSource(
            String owner,
            String safeFilename,
            String mediaType,
            byte[] content,
            String sha256,
            Instant now) {
        String sourceId = Ids.newId("ksrc");
        String ownerScope = KnowledgeService.sha256Hex(owner.getBytes(StandardCharsets.UTF_8));
        String storageKey = "knowledge/" + ownerScope + "/" + sourceId + "/" + sha256.substring(0, 2) + "/" + sha256;
        objectStorageService.putBytes(storageKey, content, mediaType);
        registerRollbackCleanup(sourceId, storageKey);

        KnowledgeSourceEntity src = new KnowledgeSourceEntity();
        src.setId(sourceId);
        src.setOwnerId(owner);
        src.setObjectKey(storageKey);
        src.setFilename(safeFilename);
        src.setMimeType(mediaType);
        src.setSizeBytes(content.length);
        src.setContentSha256(sha256);
        src.setCreatedAt(now);
        try {
            sourceMapper.insert(src);
        } catch (RuntimeException | Error ex) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                deleteUploadedObjectQuietly(storageKey);
            }
            throw ex;
        }
        return sourceId;
    }

    private void registerRollbackCleanup(String sourceId, String storageKey) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        cleanupUploadedObjectAfterCompletion(status, sourceId, storageKey);
                    }
                });
    }

    void cleanupUploadedObjectAfterCompletion(int status, String sourceId, String storageKey) {
        if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
            deleteUploadedObjectQuietly(storageKey);
            return;
        }
        if (status == TransactionSynchronization.STATUS_UNKNOWN) {
            log.warn(
                    "knowledge_source_tx_status_unknown_preserved source_id={} object_key={}",
                    sourceId,
                    storageKey);
        }
    }

    private void deleteUploadedObjectQuietly(String storageKey) {
        try {
            objectStorageService.delete(storageKey);
        } catch (Exception e) {
            log.warn(
                    "knowledge_source_rollback_cleanup_failed object_key={} error={}",
                    storageKey,
                    e.getMessage(),
                    e);
        }
    }

    KnowledgeDocumentEntity lockVisibleDocumentForReplace(String baseId, String documentId) {
        KnowledgeDocumentEntity doc = documentMapper.lockActiveById(documentId);
        if (doc == null || !baseId.equals(doc.getKnowledgeBaseId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
        }
        if (doc.getPendingVersionId() != null) {
            throw new DomainException(HttpStatus.CONFLICT, "document_update_in_progress");
        }
        return doc;
    }

    void insertDocumentAndVersionAndJob(
            String owner,
            String baseId,
            String docId,
            String verId,
            String title,
            String sourceId,
            String sourceText,
            String contentHash,
            KnowledgeRequestOperation operation,
            String requestKey,
            String requestHash,
            Instant now) {
        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId(docId);
        doc.setOwnerId(owner);
        doc.setKnowledgeBaseId(baseId);
        doc.setTitle(title);
        doc.setActiveVersionId(null);
        doc.setPendingVersionId(verId);
        doc.setCreatedAt(now);
        doc.setUpdatedAt(now);
        documentMapper.insert(doc);

        insertVersion(verId, docId, owner, sourceId, sourceText, contentHash, now);
        enqueueIngestJob(owner, verId, now);
        recordIdempotentRequest(owner, operation, requestKey, requestHash, docId, verId, now);
    }

    void appendVersionAndJob(
            String owner,
            KnowledgeDocumentEntity doc,
            String verId,
            String sourceId,
            String sourceText,
            String contentHash,
            KnowledgeRequestOperation operation,
            String requestKey,
            String requestHash,
            Instant now) {
        insertVersion(verId, doc.getId(), owner, sourceId, sourceText, contentHash, now);
        doc.setPendingVersionId(verId);
        doc.setUpdatedAt(now);
        documentMapper.updateById(doc);

        enqueueIngestJob(owner, verId, now);
        recordIdempotentRequest(
                owner, operation, requestKey, requestHash, doc.getId(), verId, now);
    }

    void insertVersion(
            String verId,
            String docId,
            String owner,
            String sourceId,
            String sourceText,
            String contentHash,
            Instant now) {
        KnowledgeDocumentVersionEntity version = new KnowledgeDocumentVersionEntity();
        version.setId(verId);
        version.setDocumentId(docId);
        version.setOwnerId(owner);
        version.setSourceId(sourceId);
        version.setSourceText(sourceText);
        version.setContentSha256(contentHash);
        version.setEmbeddingProfileId(embeddingClient.profileId());
        version.setStatus(DocumentState.QUEUED);
        version.setErrorCode(null);
        version.setWarnings(List.of());
        version.setChunkCount(0);
        version.setCreatedAt(now);
        version.setCompletedAt(null);
        versionMapper.insert(version);
    }

    void enqueueIngestJob(String ownerId, String versionId, Instant now) {
        KnowledgeJobEntity job = new KnowledgeJobEntity();
        job.setId(Ids.newId("kjob"));
        job.setOwnerId(ownerId);
        job.setKind(KnowledgeJobKind.INGEST);
        job.setTargetId(versionId);
        job.setStatus(KnowledgeJobState.QUEUED);
        job.setAttemptCount(0);
        job.setExecutionEpoch(0);
        job.setNextAttemptAt(now);
        job.setCreatedAt(now);
        job.setUpdatedAt(now);
        jobMapper.insert(job);
    }

    private void recordIdempotentRequest(
            String owner,
            KnowledgeRequestOperation operation,
            String requestKey,
            String requestHash,
            String docId,
            String verId,
            Instant now) {
        KnowledgeRequestEntity req = new KnowledgeRequestEntity();
        req.setOwnerId(owner);
        req.setOperation(operation);
        req.setIdempotencyKey(requestKey);
        req.setRequestFingerprint(requestHash);
        req.setDocumentId(docId);
        req.setVersionId(verId);
        req.setCreatedAt(now);
        requestMapper.insertRequest(req);
    }

    @SuppressWarnings("null")
    Map<String, KnowledgeDocumentVersionEntity> loadLatestVersions(
            List<KnowledgeDocumentEntity> docs) {
        if (docs.isEmpty()) {
            return Map.of();
        }
        List<String> docIds = docs.stream().map(KnowledgeDocumentEntity::getId).toList();
        List<KnowledgeDocumentVersionEntity> all = versionMapper.selectList(
                new LambdaQueryWrapper<KnowledgeDocumentVersionEntity>()
                        .in(KnowledgeDocumentVersionEntity::getDocumentId, docIds)
                        .orderByDesc(KnowledgeDocumentVersionEntity::getCreatedAt)
                        .orderByDesc(KnowledgeDocumentVersionEntity::getId));
        Map<String, KnowledgeDocumentVersionEntity> latest = new HashMap<>();
        for (KnowledgeDocumentVersionEntity v : all) {
            latest.putIfAbsent(v.getDocumentId(), v);
        }
        return latest;
    }

    static String statusUrl(String baseId, String docId) {
        return "/api/v1/knowledge-bases/" + baseId + "/documents/" + docId;
    }

    static String normalizeTextContent(String text) {
        if (text == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "document_text_invalid");
        }
        String normalized = Normalizer.normalize(text.trim(), Normalizer.Form.NFC);
        if (normalized.isEmpty() || normalized.length() > KnowledgeModels.MAX_TEXT_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "document_text_invalid");
        }
        return normalized;
    }

    static String normalizeFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "document_type_unsupported");
        }
        String replaced = filename.replace('\\', '/');
        int idx = replaced.lastIndexOf('/');
        String base = idx >= 0 ? replaced.substring(idx + 1) : replaced;
        String normalized = Normalizer.normalize(base.trim(), Normalizer.Form.NFC);
        if (normalized.isEmpty() || normalized.length() > 255) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "document_type_unsupported");
        }
        return normalized;
    }

    static String validateRequestKey(String requestKey) {
        if (requestKey == null || requestKey.trim().isEmpty()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_required");
        }
        String key = requestKey.trim();
        if (key.length() > 128) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_invalid");
        }
        return key;
    }

    static String canonicalRequestHash(
            String operation,
            String targetId,
            String title,
            String filename,
            String mediaType,
            String sourceKind,
            String contentHash) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content_sha256", contentHash);
        payload.put("filename", filename);
        payload.put("mime_type", mediaType);
        payload.put("operation", operation);
        payload.put("source_kind", sourceKind);
        payload.put("target_id", targetId);
        payload.put("title", title);
        try {
            String json = CANONICAL_MAPPER.writeValueAsString(payload);
            return KnowledgeService.sha256Hex(json.getBytes(StandardCharsets.UTF_8));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
