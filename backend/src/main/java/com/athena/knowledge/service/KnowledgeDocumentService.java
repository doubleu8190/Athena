package com.athena.knowledge.service;

import com.athena.common.Ids;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.entity.KnowledgeSourceEntity;
import com.athena.knowledge.enums.DocumentState;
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
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 知识库文档导入、版本替换、重试、列表查询与原件下载服务。
 */
@Service
public class KnowledgeDocumentService {

        public static final int MAX_OWNER_DOCUMENTS = 1000;
        public static final long MAX_OWNER_STORAGE_BYTES = 1024L * 1024L * 1024L;

        private final KnowledgeService knowledgeService;
        private final KnowledgeSourceMapper sourceMapper;
        private final KnowledgeDocumentMapper documentMapper;
        private final KnowledgeDocumentVersionMapper versionMapper;
        private final ObjectStorageService objectStorageService;
        private final DocumentParserService documentParserService;
        private final RemoteEmbeddingClient embeddingClient;
        private final Clock clock;
        private final KnowledgeDocumentPersistenceSupport persistence;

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
                        Clock clock) {
                this.knowledgeService = knowledgeService;
                this.sourceMapper = sourceMapper;
                this.documentMapper = documentMapper;
                this.versionMapper = versionMapper;
                this.objectStorageService = objectStorageService;
                this.documentParserService = documentParserService;
                this.embeddingClient = embeddingClient;
                this.clock = clock;
                this.persistence = new KnowledgeDocumentPersistenceSupport(
                                sourceMapper,
                                documentMapper,
                                versionMapper,
                                jobMapper,
                                requestMapper,
                                objectStorageService,
                                embeddingClient);
        }

        /**
         * 幂等创建文本文档并入队后台向量化任务。
         */
        @Transactional(rollbackFor = Exception.class)
        public KnowledgeImportResponse createTextDocument(
                        String ownerId, String baseId, String title, String text, String requestKey) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireManageableBase(owner, baseId);
                String normalizedTitle = KnowledgeService.cleanText(title, 255, "document_title_invalid");
                String normalizedText = KnowledgeDocumentPersistenceSupport.normalizeTextContent(text);
                String key = KnowledgeDocumentPersistenceSupport.validateRequestKey(requestKey);
                String digest = KnowledgeService.sha256Hex(normalizedText.getBytes(StandardCharsets.UTF_8));
                String requestHash = KnowledgeDocumentPersistenceSupport.canonicalRequestHash(
                                "create", baseId, normalizedTitle, null, null, "text", digest);

                KnowledgeImportResponse replay = persistence.checkIdempotentReplay(
                                owner, baseId, KnowledgeRequestOperation.CREATE, key, requestHash);
                if (replay != null) {
                        return replay;
                }
                persistence.checkOwnerQuota(owner, 0, 1);

                Instant now = clock.instant();
                String docId = Ids.newId("kdoc");
                String verId = Ids.newId("kver");
                persistence.insertDocumentAndVersionAndJob(
                                owner,
                                baseId,
                                docId,
                                verId,
                                normalizedTitle,
                                null,
                                normalizedText,
                                digest,
                                KnowledgeRequestOperation.CREATE,
                                key,
                                requestHash,
                                now);
                return new KnowledgeImportResponse(
                                docId, verId, DocumentState.QUEUED,
                                KnowledgeDocumentPersistenceSupport.statusUrl(baseId, docId));
        }

        /**
         * 幂等上传文件创建文档：先无锁预检重放与配额，再写 MinIO knowledge/ 前缀，最后原子落库。
         */
        @Transactional(rollbackFor = Exception.class)
        public KnowledgeImportResponse createFileDocument(
                        String ownerId,
                        String baseId,
                        String title,
                        String filename,
                        byte[] content,
                        String requestKey) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireManageableBase(owner, baseId);
                String normalizedTitle = KnowledgeService.cleanText(title, 255, "document_title_invalid");
                String safeFilename = KnowledgeDocumentPersistenceSupport.normalizeFilename(filename);
                documentParserService.validateUpload(safeFilename, content);
                String mediaType = requireMediaType(safeFilename);
                String key = KnowledgeDocumentPersistenceSupport.validateRequestKey(requestKey);
                String sha256 = KnowledgeService.sha256Hex(content);
                String requestHash = KnowledgeDocumentPersistenceSupport.canonicalRequestHash(
                                "create", baseId, normalizedTitle, safeFilename, mediaType, "file", sha256);

                // 先检查幂等重放与配额，避免写入孤儿对象到 MinIO
                KnowledgeImportResponse replay = persistence.checkIdempotentReplay(
                                owner, baseId, KnowledgeRequestOperation.CREATE, key, requestHash);
                if (replay != null) {
                        return replay;
                }
                persistence.checkOwnerQuota(owner, content.length, 1);

                Instant now = clock.instant();
                String sourceId = persistence.storeFileSource(owner, safeFilename, mediaType, content, sha256, now);
                String docId = Ids.newId("kdoc");
                String verId = Ids.newId("kver");
                persistence.insertDocumentAndVersionAndJob(
                                owner,
                                baseId,
                                docId,
                                verId,
                                normalizedTitle,
                                sourceId,
                                null,
                                sha256,
                                KnowledgeRequestOperation.CREATE,
                                key,
                                requestHash,
                                now);
                return new KnowledgeImportResponse(
                                docId, verId, DocumentState.QUEUED,
                                KnowledgeDocumentPersistenceSupport.statusUrl(baseId, docId));
        }

        /**
         * 幂等替换文本文档新版本（pending_version_id 存在时返回 409 document_update_in_progress）。
         */
        @Transactional(rollbackFor = Exception.class)
        public KnowledgeImportResponse replaceTextDocument(
                        String ownerId, String baseId, String documentId, String text, String requestKey) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireManageableBase(owner, baseId);
                String normalizedText = KnowledgeDocumentPersistenceSupport.normalizeTextContent(text);
                String key = KnowledgeDocumentPersistenceSupport.validateRequestKey(requestKey);
                String digest = KnowledgeService.sha256Hex(normalizedText.getBytes(StandardCharsets.UTF_8));
                String requestHash = KnowledgeDocumentPersistenceSupport.canonicalRequestHash(
                                "replace", baseId + "/" + documentId, null, null, null, "text", digest);

                KnowledgeImportResponse replay = persistence.checkIdempotentReplay(
                                owner, baseId, KnowledgeRequestOperation.REPLACE, key, requestHash);
                if (replay != null) {
                        return replay;
                }

                KnowledgeDocumentEntity doc = persistence.lockVisibleDocumentForReplace(baseId, documentId);
                Instant now = clock.instant();
                String verId = Ids.newId("kver");
                persistence.appendVersionAndJob(
                                owner, doc, verId, null, normalizedText, digest,
                                KnowledgeRequestOperation.REPLACE, key, requestHash, now);
                return new KnowledgeImportResponse(
                                doc.getId(), verId, DocumentState.QUEUED,
                                KnowledgeDocumentPersistenceSupport.statusUrl(baseId, doc.getId()));
        }

        /**
         * 幂等上传文件替换文档新版本。
         */
        @Transactional(rollbackFor = Exception.class)
        public KnowledgeImportResponse replaceFileDocument(
                        String ownerId,
                        String baseId,
                        String documentId,
                        String filename,
                        byte[] content,
                        String requestKey) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireManageableBase(owner, baseId);
                String safeFilename = KnowledgeDocumentPersistenceSupport.normalizeFilename(filename);
                documentParserService.validateUpload(safeFilename, content);
                String mediaType = requireMediaType(safeFilename);
                String key = KnowledgeDocumentPersistenceSupport.validateRequestKey(requestKey);
                String sha256 = KnowledgeService.sha256Hex(content);
                String requestHash = KnowledgeDocumentPersistenceSupport.canonicalRequestHash(
                                "replace",
                                baseId + "/" + documentId,
                                null,
                                safeFilename,
                                mediaType,
                                "file",
                                sha256);

                KnowledgeImportResponse replay = persistence.checkIdempotentReplay(
                                owner, baseId, KnowledgeRequestOperation.REPLACE, key, requestHash);
                if (replay != null) {
                        return replay;
                }

                KnowledgeDocumentEntity doc = persistence.lockVisibleDocumentForReplace(baseId, documentId);
                persistence.checkOwnerQuota(owner, content.length, 0);

                Instant now = clock.instant();
                String sourceId = persistence.storeFileSource(owner, safeFilename, mediaType, content, sha256, now);
                String verId = Ids.newId("kver");
                persistence.appendVersionAndJob(
                                owner, doc, verId, sourceId, null, sha256,
                                KnowledgeRequestOperation.REPLACE, key, requestHash, now);
                return new KnowledgeImportResponse(
                                doc.getId(), verId, DocumentState.QUEUED,
                                KnowledgeDocumentPersistenceSupport.statusUrl(baseId, doc.getId()));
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
                Map<String, KnowledgeDocumentVersionEntity> latestMap = persistence.loadLatestVersions(docs);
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
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireReadableBase(owner, baseId);
                KnowledgeDocumentEntity doc = documentMapper.findVisibleDocument(owner, baseId, documentId);
                if (doc == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
                }
                Map<String, KnowledgeDocumentVersionEntity> latest = persistence.loadLatestVersions(List.of(doc));
                return KnowledgeDocumentResponse.fromEntity(doc, latest.get(doc.getId()));
        }

        /**
         * 列出文档全部历史版本（按创建时间倒序）。
         */
        @SuppressWarnings("null")
        public List<KnowledgeVersionResponse> listVersions(
                        String ownerId, String baseId, String documentId) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireReadableBase(owner, baseId);
                KnowledgeDocumentEntity doc = documentMapper.findVisibleDocument(owner, baseId, documentId);
                if (doc == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
                }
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
                knowledgeService.requireManageableBase(owner, baseId);

                KnowledgeDocumentEntity doc = documentMapper.lockActiveById(documentId);
                if (doc == null || !baseId.equals(doc.getKnowledgeBaseId())) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
                }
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

                persistence.enqueueIngestJob(owner, version.getId(), now);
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
                knowledgeService.requireManageableBase(owner, baseId);

                KnowledgeDocumentEntity doc = documentMapper.lockActiveById(documentId);
                if (doc == null || !baseId.equals(doc.getKnowledgeBaseId())) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
                }
                doc.setTitle(normalized);
                doc.setUpdatedAt(clock.instant());
                documentMapper.updateById(doc);
                if (doc.getActiveVersionId() != null) {
                        knowledgeService.enqueueIndexJob(owner, "reindex", doc.getActiveVersionId(), clock.instant());
                }
                Map<String, KnowledgeDocumentVersionEntity> latest = persistence.loadLatestVersions(List.of(doc));
                return KnowledgeDocumentResponse.fromEntity(doc, latest.get(doc.getId()));
        }

        /**
         * 软删除文档并投递异步原件清理任务。
         */
        @Transactional(rollbackFor = Exception.class)
        public void deleteDocument(String ownerId, String baseId, String documentId) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireManageableBase(owner, baseId);

                KnowledgeDocumentEntity doc = documentMapper.lockActiveById(documentId);
                if (doc == null || !baseId.equals(doc.getKnowledgeBaseId())) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
                }
                Instant now = clock.instant();
                doc.setDeletedAt(now);
                doc.setUpdatedAt(now);
                documentMapper.updateById(doc);
                knowledgeService.enqueueCleanupJob(owner, "doc:" + documentId, now);
        }

        /**
         * 鉴权下载指定版本的原文或上传原件字节。
         */
        @SuppressWarnings("null")
        public DownloadedSource downloadSource(
                        String ownerId, String baseId, String documentId, String versionId) {
                String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
                knowledgeService.requireReadableBase(owner, baseId);
                KnowledgeDocumentEntity doc = documentMapper.findVisibleDocument(owner, baseId, documentId);
                if (doc == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "source_not_found");
                }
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
}
