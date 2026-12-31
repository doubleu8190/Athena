package com.athena.knowledge.service;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.entity.KnowledgeRequestEntity;
import com.athena.knowledge.entity.KnowledgeSourceEntity;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.enums.KnowledgeJobKind;
import com.athena.knowledge.enums.KnowledgeRequestOperation;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeRequestMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeImportResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionChunkListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionResponse;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class KnowledgeDocumentService {

    public static final int MAX_OWNER_DOCUMENTS = 1000;
    public static final long MAX_OWNER_STORAGE_BYTES = 1024L * 1024L * 1024L;

    private static final int MAX_TITLE_LENGTH = 255;
    private static final int MAX_FILENAME_LENGTH = 255;
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    private static final String DOCUMENT_ID_PREFIX = "kdoc";
    private static final String VERSION_ID_PREFIX = "kver";
    private static final String SOURCE_ID_PREFIX = "ksrc";
    private static final String STORAGE_KEY_PREFIX = "knowledge/";
    private static final String STATUS_URL_PREFIX = "/api/v1/knowledge-bases/";
    private static final String CLEANUP_TARGET_PREFIX = "doc:";

    private static final Logger log = LoggerFactory.getLogger(KnowledgeDocumentService.class);
    private static final ObjectMapper CANONICAL_MAPPER = JacksonConfig.sharedJsonMapper();

    private record ImportCommand(
            String ownerId,
            String baseId,
            String documentId,
            String title,
            String text,
            String filename,
            byte[] content,
            String requestKey) {

        boolean isReplace() {
            return documentId != null;
        }

        boolean isFile() {
            return filename != null || content != null;
        }

        int contentLength() {
            return isFile() && content != null ? content.length : 0;
        }
    }

    private record ImportPayload(
            String normalizedTitle,
            String normalizedText,
            String safeFilename,
            String mediaType,
            String idempotencyKey,
            String digest,
            KnowledgeRequestOperation operation,
            String requestHash) {
    }

    private record UploadedSource(
            String sourceId,
            String storageKey,
            String safeFilename,
            String mediaType,
            int sizeBytes,
            String sha256,
            Instant createdAt) {
    }

    // 跟踪事务外已上传对象是否被事务消费或注册了回滚清理回调，避免遗留孤儿对象
    private static final class UploadTracker {
        private final UploadedSource uploadedSource;
        private final AtomicBoolean used = new AtomicBoolean(false);
        private final AtomicBoolean cleanupRegistered = new AtomicBoolean(false);

        UploadTracker(UploadedSource uploadedSource) {
            this.uploadedSource = uploadedSource;
        }

        UploadedSource source() {
            return uploadedSource;
        }

        String sourceId() {
            return uploadedSource != null ? uploadedSource.sourceId() : null;
        }

        void markUsedAndCleanupRegistered(boolean registered) {
            used.set(true);
            cleanupRegistered.set(registered);
        }

        boolean needsPostCommitCleanup() {
            return uploadedSource != null && !used.get();
        }

        boolean needsFailureCleanup() {
            return uploadedSource != null && !cleanupRegistered.get();
        }
    }

    private record VersionWriteSpec(
            String ownerId,
            String baseId,
            String documentId,
            String versionId,
            String sourceId,
            ImportPayload payload,
            Instant createdAt) {
    }

    public record DownloadedSource(String filename, String mediaType, byte[] content) {
    }

    private final KnowledgeService knowledgeService;
    private final KnowledgeSourceMapper sourceMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentVersionMapper versionMapper;
    private final KnowledgeRequestMapper requestMapper;
    private final ObjectStorageService objectStorageService;
    private final DocumentParserService documentParserService;
    private final RemoteEmbeddingClient embeddingClient;
    private final KnowledgeDocumentQueryService queryService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @Autowired
    public KnowledgeDocumentService(
            KnowledgeService knowledgeService,
            KnowledgeSourceMapper sourceMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeDocumentVersionMapper versionMapper,
            KnowledgeJobMapper jobMapper,
            KnowledgeRequestMapper requestMapper,
            ObjectStorageService objectStorageService,
            DocumentParserService documentParserService,
            RemoteEmbeddingClient embeddingClient,
            KnowledgeDocumentQueryService queryService,
            TransactionTemplate transactionTemplate,
            Clock clock) {
        this.knowledgeService = knowledgeService;
        this.sourceMapper = sourceMapper;
        this.documentMapper = documentMapper;
        this.versionMapper = versionMapper;
        this.requestMapper = requestMapper;
        this.objectStorageService = objectStorageService;
        this.documentParserService = documentParserService;
        this.embeddingClient = embeddingClient;
        this.queryService = queryService;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    public KnowledgeImportResponse createTextDocument(
            String ownerId, String baseId, String title, String text, String requestKey) {
        return importDocument(new ImportCommand(
                ownerId, baseId, null, title, text, null, null, requestKey));
    }

    public KnowledgeImportResponse createFileDocument(
            String ownerId, String baseId, String title, String filename, byte[] content, String requestKey) {
        return importDocument(new ImportCommand(
                ownerId, baseId, null, title, null, filename, content, requestKey));
    }

    public KnowledgeImportResponse replaceTextDocument(
            String ownerId, String baseId, String documentId, String text, String requestKey) {
        return importDocument(new ImportCommand(
                ownerId, baseId, documentId, null, text, null, null, requestKey));
    }

    public KnowledgeImportResponse replaceFileDocument(
            String ownerId, String baseId, String documentId, String filename, byte[] content, String requestKey) {
        return importDocument(new ImportCommand(
                ownerId, baseId, documentId, null, null, filename, content, requestKey));
    }

    private KnowledgeImportResponse importDocument(ImportCommand command) {
        String owner = KnowledgeService.requireText(command.ownerId(), "owner_id_required");
        knowledgeService.requireManageableBase(owner, command.baseId());
        ImportPayload payload = prepareImportPayload(command);

        // 先检查幂等重放、替换目标与配额，避免写入孤儿对象到 MinIO
        KnowledgeImportResponse replay = checkIdempotentReplay(owner, command.baseId(), payload);
        if (replay != null) {
            return replay;
        }
        if (command.isReplace()) {
            validateReplaceableDocument(documentMapper.selectById(command.documentId()), command.baseId());
        }
        if (!command.isReplace() || command.isFile()) {
            checkOwnerQuota(owner, command.contentLength(), command.isReplace() ? 0 : 1);
        }
        return executeImport(owner, command, payload);
    }

    private ImportPayload prepareImportPayload(ImportCommand command) {
        boolean isReplace = command.isReplace();
        boolean isFile = command.isFile();
        String normalizedTitle = isReplace
                ? null
                : KnowledgeService.cleanText(command.title(), MAX_TITLE_LENGTH, "document_title_invalid");
        String normalizedText = isFile ? null : normalizeTextContent(command.text());
        String safeFilename = isFile ? normalizeFilename(command.filename()) : null;
        String mediaType = isFile ? validateAndResolveMediaType(safeFilename, command.content()) : null;
        String key = validateRequestKey(command.requestKey());
        byte[] digestBytes = isFile ? command.content() : normalizedText.getBytes(StandardCharsets.UTF_8);
        String digest = KnowledgeService.sha256Hex(digestBytes);
        KnowledgeRequestOperation operation = isReplace
                ? KnowledgeRequestOperation.REPLACE
                : KnowledgeRequestOperation.CREATE;
        String scope = isReplace ? command.baseId() + "/" + command.documentId() : command.baseId();
        String requestHash = canonicalRequestHash(
                isReplace ? "replace" : "create",
                scope,
                normalizedTitle,
                safeFilename,
                mediaType,
                isFile ? "file" : "text",
                digest);
        return new ImportPayload(
                normalizedTitle, normalizedText, safeFilename, mediaType, key, digest, operation, requestHash);
    }

    private String validateAndResolveMediaType(String safeFilename, byte[] content) {
        documentParserService.validateUpload(safeFilename, content);
        return requireMediaType(safeFilename);
    }

    private KnowledgeImportResponse executeImport(
            String owner, ImportCommand command, ImportPayload payload) {
        Instant now = clock.instant();
        UploadedSource uploaded = command.isFile()
                ? uploadFileSource(owner, payload, command.content(), now)
                : null;
        UploadTracker tracker = new UploadTracker(uploaded);
        try {
            KnowledgeImportResponse response = transactionTemplate
                    .execute(status -> persistImport(owner, command, payload, tracker, now));
            if (tracker.needsPostCommitCleanup()) {
                deleteUploadedObjectQuietly(tracker.source().storageKey());
            }
            return response;
        } catch (RuntimeException | Error ex) {
            if (tracker.needsFailureCleanup()) {
                deleteUploadedObjectQuietly(tracker.source().storageKey());
            }
            if (ex instanceof DataIntegrityViolationException) {
                KnowledgeImportResponse replay = checkIdempotentReplay(owner, command.baseId(), payload);
                if (replay != null) {
                    return replay;
                }
            }
            throw ex;
        }
    }

    private KnowledgeImportResponse persistImport(
            String owner,
            ImportCommand command,
            ImportPayload payload,
            UploadTracker tracker,
            Instant now) {
        KnowledgeImportResponse replay = checkIdempotentReplay(owner, command.baseId(), payload);
        if (replay != null) {
            return replay;
        }
        KnowledgeDocumentEntity existingDocument = null;
        if (command.isReplace()) {
            existingDocument = documentMapper.lockActiveById(command.documentId());
            replay = checkIdempotentReplay(owner, command.baseId(), payload);
            if (replay != null) {
                return replay;
            }
            validateReplaceableDocument(existingDocument, command.baseId());
        }
        if (!command.isReplace() || command.isFile()) {
            checkOwnerQuota(owner, command.contentLength(), command.isReplace() ? 0 : 1);
        }
        if (tracker.source() != null) {
            boolean registered = registerRollbackCleanup(
                    tracker.source().sourceId(), tracker.source().storageKey());
            tracker.markUsedAndCleanupRegistered(registered);
            insertSourceRow(owner, tracker.source());
        }
        String versionId = Ids.newId(VERSION_ID_PREFIX);
        String documentId = command.isReplace()
                ? existingDocument.getId()
                : Ids.newId(DOCUMENT_ID_PREFIX);
        VersionWriteSpec spec = new VersionWriteSpec(
                owner, command.baseId(), documentId, versionId, tracker.sourceId(), payload, now);
        if (command.isReplace()) {
            appendVersionAndJob(existingDocument, spec);
        } else {
            insertDocumentAndVersionAndJob(spec);
        }
        return new KnowledgeImportResponse(
                documentId, versionId, DocumentState.QUEUED, statusUrl(command.baseId(), documentId));
    }

    private UploadedSource uploadFileSource(
            String owner, ImportPayload payload, byte[] content, Instant now) {
        String sourceId = Ids.newId(SOURCE_ID_PREFIX);
        String storageKey = buildSourceStorageKey(owner, sourceId, payload.digest());
        objectStorageService.putBytes(storageKey, content, payload.mediaType());
        return new UploadedSource(
                sourceId,
                storageKey,
                payload.safeFilename(),
                payload.mediaType(),
                content.length,
                payload.digest(),
                now);
    }

    private static String buildSourceStorageKey(String owner, String sourceId, String sha256) {
        String ownerScope = KnowledgeService.sha256Hex(owner.getBytes(StandardCharsets.UTF_8));
        return STORAGE_KEY_PREFIX + ownerScope + "/" + sourceId + "/" + sha256.substring(0, 2) + "/" + sha256;
    }

    private void insertSourceRow(String owner, UploadedSource uploaded) {
        KnowledgeSourceEntity source = new KnowledgeSourceEntity();
        source.setId(uploaded.sourceId());
        source.setOwnerId(owner);
        source.setObjectKey(uploaded.storageKey());
        source.setFilename(uploaded.safeFilename());
        source.setMimeType(uploaded.mediaType());
        source.setSizeBytes(uploaded.sizeBytes());
        source.setContentSha256(uploaded.sha256());
        source.setCreatedAt(uploaded.createdAt());
        sourceMapper.insert(source);
    }

    public KnowledgeDocumentListResponse listDocuments(
            String ownerId, String baseId, int page, int pageSize) {
        return queryService.listDocuments(ownerId, baseId, page, pageSize);
    }

    public KnowledgeDocumentListResponse listDocuments(
            String ownerId, String baseId, int page, int pageSize, String query, String status) {
        return queryService.listDocuments(ownerId, baseId, page, pageSize, query, status);
    }

    public KnowledgeDocumentResponse getDocument(
            String ownerId, String baseId, String documentId) {
        return queryService.getDocument(ownerId, baseId, documentId);
    }

    public List<KnowledgeVersionResponse> listVersions(
            String ownerId, String baseId, String documentId) {
        return queryService.listVersions(ownerId, baseId, documentId);
    }

    public KnowledgeVersionChunkListResponse listVersionChunks(
            String ownerId, String baseId, String documentId, String versionId, int page, int pageSize) {
        return queryService.listVersionChunks(ownerId, baseId, documentId, versionId, page, pageSize);
    }

    @Transactional(rollbackFor = Exception.class)
    public KnowledgeVersionResponse retryVersion(
            String ownerId, String baseId, String documentId, String versionId) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        KnowledgeDocumentEntity document = lockManagedDocument(owner, baseId, documentId);
        if (document.getPendingVersionId() != null) {
            throw new DomainException(HttpStatus.CONFLICT, "document_update_in_progress");
        }
        KnowledgeDocumentVersionEntity version = versionMapper.lockByIdAndDocumentId(versionId, documentId);
        if (version == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "version_not_found");
        }
        String latestVersionId = versionMapper.findLatestVersionId(documentId);
        if (version.getStatus() != DocumentState.FAILED || !versionId.equals(latestVersionId)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "version_retry_not_allowed");
        }

        Instant now = clock.instant();
        String profileId = embeddingClient.profileId();
        boolean hasPersistedChunks = version.getChunkCount() != null && version.getChunkCount() > 0;
        version.setStatus(DocumentState.QUEUED);
        version.setErrorCode(null);
        if (!hasPersistedChunks) {
            version.setWarnings(List.of());
            version.setChunkCount(0);
        }
        version.setCompletedAt(null);
        version.setEmbeddingProfileId(profileId);
        versionMapper.resetForRetry(version.getId(), documentId, profileId);

        document.setPendingVersionId(version.getId());
        document.setUpdatedAt(now);
        documentMapper.updateById(document);

        knowledgeService.enqueueIndexJob(owner, KnowledgeJobKind.INGEST, version.getId(), now);
        return KnowledgeVersionResponse.fromEntity(version);
    }

    @Transactional(rollbackFor = Exception.class)
    public KnowledgeDocumentResponse renameDocument(
            String ownerId, String baseId, String documentId, String title) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        String normalized = KnowledgeService.cleanText(title, MAX_TITLE_LENGTH, "document_title_invalid");
        KnowledgeDocumentEntity document = lockManagedDocument(owner, baseId, documentId);
        Instant now = clock.instant();
        document.setTitle(normalized);
        document.setUpdatedAt(now);
        documentMapper.updateById(document);
        if (document.getActiveVersionId() != null) {
            knowledgeService.enqueueIndexJob(
                    owner, KnowledgeJobKind.REINDEX, document.getActiveVersionId(), now);
        }
        Map<String, KnowledgeDocumentVersionEntity> latest = queryService.loadLatestVersions(List.of(document));
        return KnowledgeDocumentResponse.fromEntity(document, latest.get(document.getId()));
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteDocument(String ownerId, String baseId, String documentId) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        KnowledgeDocumentEntity document = lockManagedDocument(owner, baseId, documentId);
        Instant now = clock.instant();
        document.setDeletedAt(now);
        document.setUpdatedAt(now);
        documentMapper.updateById(document);
        knowledgeService.enqueueCleanupJob(owner, CLEANUP_TARGET_PREFIX + documentId, now);
    }

    private KnowledgeDocumentEntity lockManagedDocument(String owner, String baseId, String documentId) {
        knowledgeService.requireManageableBase(owner, baseId);
        KnowledgeDocumentEntity document = documentMapper.lockActiveById(documentId);
        if (document == null || !baseId.equals(document.getKnowledgeBaseId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
        }
        return document;
    }

    public DownloadedSource downloadSource(
            String ownerId, String baseId, String documentId, String versionId) {
        return queryService.downloadSource(ownerId, baseId, documentId, versionId);
    }

    private String requireMediaType(String safeFilename) {
        String mediaType = documentParserService.resolveMediaType(safeFilename);
        if (mediaType == null) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "document_type_unsupported");
        }
        return mediaType;
    }

    private KnowledgeImportResponse checkIdempotentReplay(
            String owner, String baseId, ImportPayload payload) {
        KnowledgeRequestEntity existing = requestMapper.findByKey(
                owner, payload.operation(), payload.idempotencyKey());
        if (existing == null) {
            return null;
        }
        if (!payload.requestHash().equals(existing.getRequestFingerprint())) {
            throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
        }
        return new KnowledgeImportResponse(
                existing.getDocumentId(),
                existing.getVersionId(),
                DocumentState.QUEUED,
                statusUrl(baseId, existing.getDocumentId()));
    }

    private void checkOwnerQuota(String ownerId, long additionalBytes, int additionalDocs) {
        long activeDocs = documentMapper.countActiveByOwnerId(ownerId);
        if (activeDocs + additionalDocs > MAX_OWNER_DOCUMENTS) {
            throw new DomainException(
                    HttpStatus.TOO_MANY_REQUESTS, "knowledge_document_quota_exceeded");
        }
        long usedBytes = sourceMapper.sumBytesByOwnerId(ownerId);
        if (usedBytes + additionalBytes > MAX_OWNER_STORAGE_BYTES) {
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
        String sourceId = Ids.newId(SOURCE_ID_PREFIX);
        String storageKey = buildSourceStorageKey(owner, sourceId, sha256);
        objectStorageService.putBytes(storageKey, content, mediaType);
        UploadedSource uploaded = new UploadedSource(
                sourceId, storageKey, safeFilename, mediaType, content.length, sha256, now);
        boolean cleanupRegistered = registerRollbackCleanup(sourceId, storageKey);
        try {
            insertSourceRow(owner, uploaded);
        } catch (RuntimeException | Error ex) {
            if (!cleanupRegistered) {
                deleteUploadedObjectQuietly(storageKey);
            }
            throw ex;
        }
        return sourceId;
    }

    private boolean registerRollbackCleanup(String sourceId, String storageKey) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return false;
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        cleanupUploadedObjectAfterCompletion(status, sourceId, storageKey);
                    }
                });
        return true;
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
        } catch (Exception ex) {
            log.warn(
                    "knowledge_source_rollback_cleanup_failed object_key={} error={}",
                    storageKey,
                    ex.getMessage(),
                    ex);
        }
    }

    private static void validateReplaceableDocument(KnowledgeDocumentEntity document, String baseId) {
        if (document == null
                || !baseId.equals(document.getKnowledgeBaseId())
                || document.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
        }
        if (document.getPendingVersionId() != null) {
            throw new DomainException(HttpStatus.CONFLICT, "document_update_in_progress");
        }
    }

    private void insertDocumentAndVersionAndJob(VersionWriteSpec spec) {
        KnowledgeDocumentEntity document = new KnowledgeDocumentEntity();
        document.setId(spec.documentId());
        document.setOwnerId(spec.ownerId());
        document.setKnowledgeBaseId(spec.baseId());
        document.setTitle(spec.payload().normalizedTitle());
        document.setActiveVersionId(null);
        document.setPendingVersionId(spec.versionId());
        document.setCreatedAt(spec.createdAt());
        document.setUpdatedAt(spec.createdAt());
        documentMapper.insert(document);

        insertVersionAndEnqueue(spec);
    }

    private void appendVersionAndJob(KnowledgeDocumentEntity document, VersionWriteSpec spec) {
        insertVersion(spec);
        document.setPendingVersionId(spec.versionId());
        document.setUpdatedAt(spec.createdAt());
        documentMapper.updateById(document);

        knowledgeService.enqueueIndexJob(spec.ownerId(), KnowledgeJobKind.INGEST, spec.versionId(), spec.createdAt());
        recordIdempotentRequest(spec);
    }

    private void insertVersionAndEnqueue(VersionWriteSpec spec) {
        insertVersion(spec);
        knowledgeService.enqueueIndexJob(spec.ownerId(), KnowledgeJobKind.INGEST, spec.versionId(), spec.createdAt());
        recordIdempotentRequest(spec);
    }

    private void insertVersion(VersionWriteSpec spec) {
        KnowledgeDocumentVersionEntity version = new KnowledgeDocumentVersionEntity();
        version.setId(spec.versionId());
        version.setDocumentId(spec.documentId());
        version.setOwnerId(spec.ownerId());
        version.setSourceId(spec.sourceId());
        version.setSourceText(spec.payload().normalizedText());
        version.setContentSha256(spec.payload().digest());
        version.setEmbeddingProfileId(embeddingClient.profileId());
        version.setStatus(DocumentState.QUEUED);
        version.setErrorCode(null);
        version.setWarnings(List.of());
        version.setChunkCount(0);
        version.setCreatedAt(spec.createdAt());
        version.setCompletedAt(null);
        versionMapper.insert(version);
    }

    private void recordIdempotentRequest(VersionWriteSpec spec) {
        KnowledgeRequestEntity request = new KnowledgeRequestEntity();
        request.setOwnerId(spec.ownerId());
        request.setOperation(spec.payload().operation());
        request.setIdempotencyKey(spec.payload().idempotencyKey());
        request.setRequestFingerprint(spec.payload().requestHash());
        request.setDocumentId(spec.documentId());
        request.setVersionId(spec.versionId());
        request.setCreatedAt(spec.createdAt());
        requestMapper.insertRequest(request);
    }

    private static String statusUrl(String baseId, String documentId) {
        return STATUS_URL_PREFIX + baseId + "/documents/" + documentId;
    }

    private static String normalizeTextContent(String text) {
        if (text == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "document_text_invalid");
        }
        String normalized = Normalizer.normalize(text.trim(), Normalizer.Form.NFC);
        if (normalized.isEmpty() || normalized.length() > KnowledgeModels.MAX_TEXT_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "document_text_invalid");
        }
        return normalized;
    }

    private static String normalizeFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "document_type_unsupported");
        }
        String replaced = filename.replace('\\', '/');
        int lastSlashIndex = replaced.lastIndexOf('/');
        String base = lastSlashIndex >= 0 ? replaced.substring(lastSlashIndex + 1) : replaced;
        String normalized = Normalizer.normalize(base.trim(), Normalizer.Form.NFC);
        if (normalized.isEmpty() || normalized.length() > MAX_FILENAME_LENGTH) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "document_type_unsupported");
        }
        return normalized;
    }

    private static String validateRequestKey(String requestKey) {
        if (requestKey == null || requestKey.trim().isEmpty()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_required");
        }
        String key = requestKey.trim();
        if (key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_invalid");
        }
        return key;
    }

    private static String canonicalRequestHash(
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
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
