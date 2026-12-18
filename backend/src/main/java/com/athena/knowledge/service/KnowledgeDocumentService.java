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
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionResponse;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 知识库文档导入、版本替换、重试、列表查询与原件下载服务。
 */
@Service
public class KnowledgeDocumentService {

        public static final int MAX_OWNER_DOCUMENTS = 1000;
        public static final long MAX_OWNER_STORAGE_BYTES = 1024L * 1024L * 1024L;

        private static final Logger log = LoggerFactory.getLogger(KnowledgeDocumentService.class);
        private static final ObjectMapper CANONICAL_MAPPER = JacksonConfig.sharedJsonMapper();

        private final KnowledgeService knowledgeService;
        private final KnowledgeSourceMapper sourceMapper;
        private final KnowledgeDocumentMapper documentMapper;
        private final KnowledgeDocumentVersionMapper versionMapper;
        private final KnowledgeRequestMapper requestMapper;
        private final ObjectStorageService objectStorageService;
        private final DocumentParserService documentParserService;
        private final RemoteEmbeddingClient embeddingClient;
        private TransactionTemplate transactionTemplate;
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
                this.transactionTemplate = transactionTemplate;
                this.clock = clock;
        }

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
                        Clock clock) {
                this(
                                knowledgeService,
                                sourceMapper,
                                documentMapper,
                                versionMapper,
                                jobMapper,
                                requestMapper,
                                objectStorageService,
                                documentParserService,
                                embeddingClient,
                                null,
                                clock);
        }

        @Autowired(required = false)
        void setTransactionTemplate(TransactionTemplate transactionTemplate) {
                if (this.transactionTemplate == null) {
                        this.transactionTemplate = transactionTemplate;
                }
        }

        /**
         * 幂等创建文本文档并入队后台向量化任务。
         */
        public KnowledgeImportResponse createTextDocument(
                        String ownerId, String baseId, String title, String text, String requestKey) {
                return importDocument(ownerId, baseId, null, title, text, null, null, requestKey);
        }

        /**
         * 幂等上传文件创建文档：校验与幂等预检在事务外执行，MinIO 上传完成后仅将落库逻辑放入数据库事务。
         */
        public KnowledgeImportResponse createFileDocument(
                        String ownerId, String baseId, String title, String filename, byte[] content, String requestKey) {
                return importDocument(ownerId, baseId, null, title, null, filename, content, requestKey);
        }

        /**
         * 幂等替换文本文档新版本（pending_version_id 存在时返回 409 document_update_in_progress）。
         */
        public KnowledgeImportResponse replaceTextDocument(
                        String ownerId, String baseId, String documentId, String text, String requestKey) {
                return importDocument(ownerId, baseId, documentId, null, text, null, null, requestKey);
        }

        /**
         * 幂等上传文件替换文档新版本。
         */
        public KnowledgeImportResponse replaceFileDocument(
                        String ownerId, String baseId, String documentId, String filename, byte[] content, String requestKey) {
                return importDocument(ownerId, baseId, documentId, null, null, filename, content, requestKey);
        }

        private KnowledgeImportResponse importDocument(
                        String ownerId,
                        String baseId,
                        String documentId,
                        String title,
                        String text,
                        String filename,
                        byte[] content,
                        String requestKey) {
                boolean isReplace = documentId != null;
                boolean isFile = filename != null || content != null;
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireManageableBase(owner, baseId);
                ImportPayload payload = prepareImportPayload(
                                baseId, documentId, title, text, filename, content, requestKey, isReplace, isFile);
                // 先检查幂等重放、替换目标与配额，避免写入孤儿对象到 MinIO
                KnowledgeImportResponse replay = checkIdempotentReplay(
                                owner, baseId, payload.op(), payload.key(), payload.requestHash());
                if (replay != null) {
                        return replay;
                }
                if (isReplace) {
                        requireReplaceableDocument(baseId, documentId);
                }
                if (!isReplace || isFile) {
                        checkOwnerQuota(owner, isFile ? content.length : 0, isReplace ? 0 : 1);
                }
                return executeImport(owner, baseId, documentId, content, isReplace, isFile, payload);
        }

        private ImportPayload prepareImportPayload(
                        String baseId, String documentId, String title, String text,
                        String filename, byte[] content, String requestKey, boolean isReplace, boolean isFile) {
                String normalizedTitle = isReplace ? null : KnowledgeService.cleanText(title, 255, "document_title_invalid");
                String normalizedText = isFile ? null : normalizeTextContent(text);
                String safeFilename = isFile ? normalizeFilename(filename) : null;
                String mediaType = isFile ? validateAndResolveMediaType(safeFilename, content) : null;
                String key = validateRequestKey(requestKey);
                byte[] digestBytes = isFile ? content : normalizedText.getBytes(StandardCharsets.UTF_8);
                String digest = KnowledgeService.sha256Hex(digestBytes);
                KnowledgeRequestOperation op = isReplace
                                ? KnowledgeRequestOperation.REPLACE : KnowledgeRequestOperation.CREATE;
                String scope = isReplace ? baseId + "/" + documentId : baseId;
                String requestHash = canonicalRequestHash(
                                isReplace ? "replace" : "create", scope,
                                normalizedTitle, safeFilename, mediaType, isFile ? "file" : "text", digest);
                return new ImportPayload(normalizedTitle, normalizedText, safeFilename, mediaType, key, digest, op, requestHash);
        }

        private String validateAndResolveMediaType(String safeFilename, byte[] content) {
                documentParserService.validateUpload(safeFilename, content);
                return requireMediaType(safeFilename);
        }

        private KnowledgeImportResponse executeImport(
                        String owner, String baseId, String documentId, byte[] content,
                        boolean isReplace, boolean isFile, ImportPayload p) {
                Instant now = clock.instant();
                UploadedSource uploaded = isFile ? uploadFileSource(owner, p, content, now) : null;
                AtomicBoolean uploadUsed = new AtomicBoolean(false);
                AtomicBoolean cleanupRegistered = new AtomicBoolean(false);
                try {
                        KnowledgeImportResponse response = executeWithTransaction(status ->
                                persistImport(
                                        owner, baseId, documentId, content, isReplace, isFile, p,
                                        uploaded, now, uploadUsed, cleanupRegistered));
                        if (uploaded != null && !uploadUsed.get()) {
                                deleteUploadedObjectQuietly(uploaded.storageKey());
                        }
                        return response;
                } catch (RuntimeException | Error ex) {
                        if (uploaded != null && !cleanupRegistered.get()) {
                                deleteUploadedObjectQuietly(uploaded.storageKey());
                        }
                        if (ex instanceof DataIntegrityViolationException) {
                                KnowledgeImportResponse replay = checkIdempotentReplay(
                                                owner, baseId, p.op(), p.key(), p.requestHash());
                                if (replay != null) {
                                        return replay;
                                }
                        }
                        throw ex;
                }
        }

        private KnowledgeImportResponse persistImport(
                        String owner,
                        String baseId,
                        String documentId,
                        byte[] content,
                        boolean isReplace,
                        boolean isFile,
                        ImportPayload p,
                        UploadedSource uploaded,
                        Instant now,
                        AtomicBoolean uploadUsed,
                        AtomicBoolean cleanupRegistered) {
                KnowledgeImportResponse replay = checkIdempotentReplay(
                                owner, baseId, p.op(), p.key(), p.requestHash());
                if (replay != null) {
                        return replay;
                }
                KnowledgeDocumentEntity existingDoc = null;
                if (isReplace) {
                        existingDoc = documentMapper.lockActiveById(documentId);
                        replay = checkIdempotentReplay(
                                        owner, baseId, p.op(), p.key(), p.requestHash());
                        if (replay != null) {
                                return replay;
                        }
                        validateReplaceableDocument(existingDoc, baseId);
                }
                if (!isReplace || isFile) {
                        checkOwnerQuota(owner, isFile ? content.length : 0, isReplace ? 0 : 1);
                }
                if (uploaded != null) {
                        uploadUsed.set(true);
                        cleanupRegistered.set(registerRollbackCleanup(
                                        uploaded.sourceId(), uploaded.storageKey()));
                        insertSourceRow(owner, uploaded);
                }
                String sourceId = uploaded != null ? uploaded.sourceId() : null;
                String verId = Ids.newId("kver");
                String docId = isReplace ? existingDoc.getId() : Ids.newId("kdoc");
                if (isReplace) {
                        appendVersionAndJob(
                                        owner, existingDoc, verId, sourceId, p.normalizedText(),
                                        p.digest(), p.op(), p.key(), p.requestHash(), now);
                } else {
                        insertDocumentAndVersionAndJob(
                                        owner, baseId, docId, verId, p.normalizedTitle(), sourceId,
                                        p.normalizedText(), p.digest(), p.op(), p.key(),
                                        p.requestHash(), now);
                }
                return new KnowledgeImportResponse(
                                docId, verId, DocumentState.QUEUED, statusUrl(baseId, docId));
        }

        private <T> T executeWithTransaction(TransactionCallback<T> action) {
                if (transactionTemplate == null) {
                        return action.doInTransaction(new SimpleTransactionStatus());
                }
                return transactionTemplate.execute(action);
        }

        private UploadedSource uploadFileSource(
                        String owner, ImportPayload p, byte[] content, Instant now) {
                String sourceId = Ids.newId("ksrc");
                String storageKey = buildSourceStorageKey(owner, sourceId, p.digest());
                objectStorageService.putBytes(storageKey, content, p.mediaType());
                return new UploadedSource(
                                sourceId,
                                storageKey,
                                p.safeFilename(),
                                p.mediaType(),
                                content.length,
                                p.digest(),
                                now);
        }

        private static String buildSourceStorageKey(String owner, String sourceId, String sha256) {
                String ownerScope = KnowledgeService.sha256Hex(owner.getBytes(StandardCharsets.UTF_8));
                return "knowledge/" + ownerScope + "/" + sourceId + "/" + sha256.substring(0, 2) + "/" + sha256;
        }

        private void insertSourceRow(String owner, UploadedSource uploaded) {
                KnowledgeSourceEntity src = new KnowledgeSourceEntity();
                src.setId(uploaded.sourceId());
                src.setOwnerId(owner);
                src.setObjectKey(uploaded.storageKey());
                src.setFilename(uploaded.safeFilename());
                src.setMimeType(uploaded.mediaType());
                src.setSizeBytes(uploaded.sizeBytes());
                src.setContentSha256(uploaded.sha256());
                src.setCreatedAt(uploaded.createdAt());
                sourceMapper.insert(src);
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

        private record ImportPayload(
                        String normalizedTitle,
                        String normalizedText,
                        String safeFilename,
                        String mediaType,
                        String key,
                        String digest,
                        KnowledgeRequestOperation op,
                        String requestHash) {
        }

        /**
         * 分页列出知识库文档并装配最新摘要版本。
         */
        public KnowledgeDocumentListResponse listDocuments(
                        String ownerId, String baseId, int page, int pageSize) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireReadableBase(owner, baseId);
                if (page < 1 || pageSize < 1 || pageSize > KnowledgeModels.MAX_PAGE_SIZE) {
                        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
                }
                List<KnowledgeDocumentEntity> docs = documentMapper.listVisibleDocuments(
                                owner, baseId, (page - 1) * pageSize, pageSize);
                Map<String, KnowledgeDocumentVersionEntity> latestMap = loadLatestVersions(docs);
                List<KnowledgeDocumentResponse> items = docs.stream()
                                .map(d -> KnowledgeDocumentResponse.fromEntity(d, latestMap.get(d.getId())))
                                .toList();
                return new KnowledgeDocumentListResponse(items, page, pageSize);
        }

        /**
         * 读取单个文档详情与最新版本状态。
         */
        public KnowledgeDocumentResponse getDocument(
                        String ownerId, String baseId, String documentId) {
                KnowledgeDocumentEntity doc = requireVisibleDocument(ownerId, baseId, documentId, "document_not_found");
                Map<String, KnowledgeDocumentVersionEntity> latest = loadLatestVersions(List.of(doc));
                return KnowledgeDocumentResponse.fromEntity(doc, latest.get(doc.getId()));
        }

        /**
         * 列出文档全部历史版本（按创建时间倒序）。
         */
        @SuppressWarnings("null")
        public List<KnowledgeVersionResponse> listVersions(
                        String ownerId, String baseId, String documentId) {
                requireVisibleDocument(ownerId, baseId, documentId, "document_not_found");
                List<KnowledgeDocumentVersionEntity> versions = versionMapper.selectList(
                                new LambdaQueryWrapper<KnowledgeDocumentVersionEntity>()
                                                .eq(KnowledgeDocumentVersionEntity::getDocumentId, documentId)
                                                .orderByDesc(KnowledgeDocumentVersionEntity::getCreatedAt)
                                                .orderByDesc(KnowledgeDocumentVersionEntity::getId));
                return versions.stream().map(KnowledgeVersionResponse::fromEntity).toList();
        }

        /**
         * 重试最新失败版本，重新入队后台处理任务。
         */
        @Transactional(rollbackFor = Exception.class)
        public KnowledgeVersionResponse retryVersion(
                        String ownerId, String baseId, String documentId, String versionId) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                KnowledgeDocumentEntity doc = lockManagedDocument(owner, baseId, documentId);
                if (doc.getPendingVersionId() != null) {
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

                doc.setPendingVersionId(version.getId());
                doc.setUpdatedAt(now);
                documentMapper.updateById(doc);

                knowledgeService.enqueueIndexJob(owner, KnowledgeJobKind.INGEST, version.getId(), now);
                return KnowledgeVersionResponse.fromEntity(version);
        }

        /**
         * 重命名文档标题。
         */
        @Transactional(rollbackFor = Exception.class)
        public KnowledgeDocumentResponse renameDocument(
                        String ownerId, String baseId, String documentId, String title) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                String normalized = KnowledgeService.cleanText(title, 255, "document_title_invalid");
                KnowledgeDocumentEntity doc = lockManagedDocument(owner, baseId, documentId);
                doc.setTitle(normalized);
                doc.setUpdatedAt(clock.instant());
                documentMapper.updateById(doc);
                if (doc.getActiveVersionId() != null) {
                        knowledgeService.enqueueIndexJob(owner, "reindex", doc.getActiveVersionId(), clock.instant());
                }
                Map<String, KnowledgeDocumentVersionEntity> latest = loadLatestVersions(List.of(doc));
                return KnowledgeDocumentResponse.fromEntity(doc, latest.get(doc.getId()));
        }

        /**
         * 软删除文档并投递异步原件清理任务。
         */
        @Transactional(rollbackFor = Exception.class)
        public void deleteDocument(String ownerId, String baseId, String documentId) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                KnowledgeDocumentEntity doc = lockManagedDocument(owner, baseId, documentId);
                Instant now = clock.instant();
                doc.setDeletedAt(now);
                doc.setUpdatedAt(now);
                documentMapper.updateById(doc);
                knowledgeService.enqueueCleanupJob(owner, "doc:" + documentId, now);
        }

        private KnowledgeDocumentEntity lockManagedDocument(String owner, String baseId, String documentId) {
                knowledgeService.requireManageableBase(owner, baseId);
                KnowledgeDocumentEntity doc = documentMapper.lockActiveById(documentId);
                if (doc == null || !baseId.equals(doc.getKnowledgeBaseId())) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
                }
                return doc;
        }

        private KnowledgeDocumentEntity requireVisibleDocument(
                        String ownerId, String baseId, String documentId, String notFoundCode) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireReadableBase(owner, baseId);
                KnowledgeDocumentEntity doc = documentMapper.findVisibleDocument(owner, baseId, documentId);
                if (doc == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, notFoundCode);
                }
                return doc;
        }

        /**
         * 鉴权下载指定版本的原文或上传原件字节。
         */
        @SuppressWarnings("null")
        public DownloadedSource downloadSource(
                        String ownerId, String baseId, String documentId, String versionId) {
                KnowledgeDocumentEntity doc = requireVisibleDocument(ownerId, baseId, documentId, "source_not_found");
                KnowledgeDocumentVersionEntity version = versionMapper.selectOne(
                                new LambdaQueryWrapper<KnowledgeDocumentVersionEntity>()
                                                .eq(KnowledgeDocumentVersionEntity::getId, versionId)
                                                .eq(KnowledgeDocumentVersionEntity::getDocumentId, documentId));
                if (version == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "source_not_found");
                }
                if (version.getSourceText() != null) {
                        return new DownloadedSource(
                                        doc.getTitle() + ".txt",
                                        "text/plain; charset=utf-8",
                                        version.getSourceText().getBytes(StandardCharsets.UTF_8));
                }
                if (version.getSourceId() == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "source_not_found");
                }
                KnowledgeSourceEntity src = sourceMapper.selectById(version.getSourceId());
                if (src == null || src.getObjectKey() == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "source_not_found");
                }
                byte[] bytes = objectStorageService.getBytes(
                                src.getObjectKey(), KnowledgeModels.MAX_ORIGINAL_BYTES);
                return new DownloadedSource(src.getFilename(), src.getMimeType(), bytes);
        }

        public record DownloadedSource(String filename, String mediaType, byte[] content) {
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
                String sourceId = Ids.newId("ksrc");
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
                } catch (Exception e) {
                        log.warn(
                                        "knowledge_source_rollback_cleanup_failed object_key={} error={}",
                                        storageKey,
                                        e.getMessage(),
                                        e);
                }
        }

        private void requireReplaceableDocument(String baseId, String documentId) {
                validateReplaceableDocument(documentMapper.selectById(documentId), baseId);
        }

        private KnowledgeDocumentEntity validateReplaceableDocument(
                        KnowledgeDocumentEntity doc, String baseId) {
                if (doc == null || !baseId.equals(doc.getKnowledgeBaseId())) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
                }
                if (doc.getDeletedAt() != null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
                }
                if (doc.getPendingVersionId() != null) {
                        throw new DomainException(HttpStatus.CONFLICT, "document_update_in_progress");
                }
                return doc;
        }

        private void insertDocumentAndVersionAndJob(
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
                knowledgeService.enqueueIndexJob(owner, KnowledgeJobKind.INGEST, verId, now);
                recordIdempotentRequest(owner, operation, requestKey, requestHash, docId, verId, now);
        }

        private void appendVersionAndJob(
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

                knowledgeService.enqueueIndexJob(owner, KnowledgeJobKind.INGEST, verId, now);
                recordIdempotentRequest(
                                owner, operation, requestKey, requestHash, doc.getId(), verId, now);
        }

        private void insertVersion(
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

        private Map<String, KnowledgeDocumentVersionEntity> loadLatestVersions(
                        List<KnowledgeDocumentEntity> docs) {
                if (docs.isEmpty()) {
                        return Map.of();
                }
                List<String> docIds = docs.stream().map(KnowledgeDocumentEntity::getId).toList();
                return versionMapper.findLatestVersions(docIds).stream()
                                .collect(Collectors.toMap(
                                                KnowledgeDocumentVersionEntity::getDocumentId,
                                                Function.identity()));
        }

        private static String statusUrl(String baseId, String docId) {
                return "/api/v1/knowledge-bases/" + baseId + "/documents/" + docId;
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
                int idx = replaced.lastIndexOf('/');
                String base = idx >= 0 ? replaced.substring(idx + 1) : replaced;
                String normalized = Normalizer.normalize(base.trim(), Normalizer.Form.NFC);
                if (normalized.isEmpty() || normalized.length() > 255) {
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
                if (key.length() > 128) {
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
                } catch (JsonProcessingException e) {
                        throw new IllegalStateException(e);
                }
        }
}
