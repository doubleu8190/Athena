package com.athena.knowledge.service;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.DocumentState;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBasePatchRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeImportResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeSearchHit;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionResponse;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.model.KnowledgeModels.VisibilityGrantRequest;
import com.athena.llm.client.TokenCounter;
import com.athena.project.service.ProjectService;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.entity.KnowledgeJobEntity;
import com.athena.knowledge.entity.KnowledgeRequestEntity;
import com.athena.knowledge.entity.KnowledgeSourceEntity;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeRequestMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.mapper.ProjectKnowledgeBaseMapper;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.knowledge.pipeline.DocumentParserService;

/**
 * 知识库目录、文档生命周期、混合检索与项目绑定应用服务。
 */
@Service
public class KnowledgeService {

    public static final int MAX_OWNER_DOCUMENTS = 1000;
    public static final long MAX_OWNER_STORAGE_BYTES = 1024L * 1024L * 1024L;
    public static final int MAX_SEARCH_BASES = 20;
    public static final int CHANNEL_CANDIDATE_LIMIT = 40;

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper();

    private final KnowledgeBaseMapper baseMapper;
    private final KnowledgeSourceMapper sourceMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentVersionMapper versionMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final KnowledgeJobMapper jobMapper;
    private final KnowledgeRequestMapper requestMapper;
    private final ProjectKnowledgeBaseMapper projectKnowledgeMapper;
    private final AccessPolicyService accessPolicyService;
    private final ProjectService projectService;
    private final ObjectStorageService objectStorageService;
    private final DocumentParserService documentParserService;
    private final ChineseTokenizer tokenizer;
    private final RemoteEmbeddingClient embeddingClient;
    private final TokenCounter tokenCounter;
    private final double semanticMinScore;
    private final Clock clock;

    @Autowired
    public KnowledgeService(
            KnowledgeBaseMapper baseMapper,
            KnowledgeSourceMapper sourceMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeDocumentVersionMapper versionMapper,
            KnowledgeChunkMapper chunkMapper,
            KnowledgeJobMapper jobMapper,
            KnowledgeRequestMapper requestMapper,
            ProjectKnowledgeBaseMapper projectKnowledgeMapper,
            AccessPolicyService accessPolicyService,
            ProjectService projectService,
            ObjectStorageService objectStorageService,
            DocumentParserService documentParserService,
            ChineseTokenizer tokenizer,
            RemoteEmbeddingClient embeddingClient,
            TokenCounter tokenCounter,
            AthenaProperties properties) {
        this(
                baseMapper,
                sourceMapper,
                documentMapper,
                versionMapper,
                chunkMapper,
                jobMapper,
                requestMapper,
                projectKnowledgeMapper,
                accessPolicyService,
                projectService,
                objectStorageService,
                documentParserService,
                tokenizer,
                embeddingClient,
                tokenCounter,
                properties != null && properties.getWorkers() != null
                        ? properties.getWorkers().getKnowledge().getSemanticMinScore()
                        : KnowledgeModels.DEFAULT_SEMANTIC_MIN_SCORE,
                Clock.systemUTC());
    }

    KnowledgeService(
            KnowledgeBaseMapper baseMapper,
            KnowledgeSourceMapper sourceMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeDocumentVersionMapper versionMapper,
            KnowledgeChunkMapper chunkMapper,
            KnowledgeJobMapper jobMapper,
            KnowledgeRequestMapper requestMapper,
            ProjectKnowledgeBaseMapper projectKnowledgeMapper,
            AccessPolicyService accessPolicyService,
            ProjectService projectService,
            ObjectStorageService objectStorageService,
            DocumentParserService documentParserService,
            ChineseTokenizer tokenizer,
            RemoteEmbeddingClient embeddingClient,
            TokenCounter tokenCounter,
            double semanticMinScore,
            Clock clock) {
        this.baseMapper = baseMapper;
        this.sourceMapper = sourceMapper;
        this.documentMapper = documentMapper;
        this.versionMapper = versionMapper;
        this.chunkMapper = chunkMapper;
        this.jobMapper = jobMapper;
        this.requestMapper = requestMapper;
        this.projectKnowledgeMapper = projectKnowledgeMapper;
        this.accessPolicyService = accessPolicyService;
        this.projectService = projectService;
        this.objectStorageService = objectStorageService;
        this.documentParserService = documentParserService;
        this.tokenizer = tokenizer;
        this.embeddingClient = embeddingClient;
        this.tokenCounter = tokenCounter;
        this.semanticMinScore = semanticMinScore;
        this.clock = clock;
    }

    // =========================================================================
    // 1. 知识库目录 CRUD（三层权限隔离）
    // =========================================================================

    /**
     * 创建知识库并按统一权限引擎校验可见层级、归属部门与默认授权。
     */
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeBaseResponse createBase(String ownerId, KnowledgeBaseRequest req) {
        String owner = requireText(ownerId, "owner_id_required");
        String name = cleanText(req.name(), 120, "knowledge_base_name_invalid");
        String description =
                req.description() != null
                        ? cleanText(req.description(), 500, "knowledge_base_description_invalid")
                        : null;

        List<VisibilityGrantInput> grantInputs =
                req.visibilityGrants() == null
                        ? null
                        : req.visibilityGrants().stream().map(VisibilityGrantRequest::toInput).toList();
        ResolvedVisibilityConfig resolved =
                accessPolicyService.resolveAndValidateVisibility(
                        owner,
                        ResourceType.KNOWLEDGE_BASE,
                        req.resolvedScope(),
                        req.ownerDepartmentId(),
                        grantInputs,
                        true,
                        null,
                        false);

        Instant now = clock.instant();
        KnowledgeBaseEntity entity = new KnowledgeBaseEntity();
        entity.setId(Ids.newId("kb"));
        entity.setOwnerId(owner);
        entity.setName(name);
        entity.setDescription(description);
        entity.setVisibilityScope(resolved.visibilityScope().value());
        entity.setOwnerDepartmentId(resolved.ownerDepartmentId());
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setDeletedTime(null);
        baseMapper.insert(entity);

        List<VisibilityGrant> savedGrants = List.of();
        if (resolved.grants() != null) {
            savedGrants =
                    accessPolicyService.replaceResourceGrants(
                            ResourceType.KNOWLEDGE_BASE, entity.getId(), resolved.grants());
        }
        return KnowledgeBaseResponse.fromEntity(entity, savedGrants);
    }

    /**
     * 分页列出当前用户全部可读知识库（支持按可见层级与归属部门筛选）。
     */
    public KnowledgeBaseListResponse listBases(
            String ownerId,
            int page,
            int pageSize,
            String visibilityScope,
            String ownerDepartmentId) {
        String owner = requireText(ownerId, "owner_id_required");
        if (page < 1 || pageSize < 1 || pageSize > KnowledgeModels.MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        LambdaQueryWrapper<KnowledgeBaseEntity> qw =
                new LambdaQueryWrapper<KnowledgeBaseEntity>().isNull(KnowledgeBaseEntity::getDeletedTime);
        if (visibilityScope != null && !visibilityScope.isBlank()) {
            qw.eq(KnowledgeBaseEntity::getVisibilityScope, VisibilityScope.fromValue(visibilityScope).value());
        }
        if (ownerDepartmentId != null && !ownerDepartmentId.isBlank()) {
            qw.eq(KnowledgeBaseEntity::getOwnerDepartmentId, ownerDepartmentId.trim());
        }
        qw.orderByDesc(KnowledgeBaseEntity::getUpdatedAt).orderByDesc(KnowledgeBaseEntity::getId);

        List<KnowledgeBaseEntity> allCandidates = baseMapper.selectList(qw);
        List<KnowledgeBaseEntity> readable = filterReadableBases(owner, allCandidates);

        int fromIndex = Math.min((page - 1) * pageSize, readable.size());
        int toIndex = Math.min(fromIndex + pageSize, readable.size());
        List<KnowledgeBaseEntity> paged = readable.subList(fromIndex, toIndex);
        List<String> ids = paged.stream().map(KnowledgeBaseEntity::getId).toList();
        Map<String, List<VisibilityGrant>> grantsMap =
                ids.isEmpty()
                        ? Map.of()
                        : accessPolicyService.listGrantsForResources(ResourceType.KNOWLEDGE_BASE, ids);

        List<KnowledgeBaseResponse> items =
                paged.stream()
                        .map(
                                e ->
                                        KnowledgeBaseResponse.fromEntity(
                                                e, grantsMap.getOrDefault(e.getId(), List.of())))
                        .toList();
        return new KnowledgeBaseListResponse(items, page, pageSize);
    }

    /**
     * 读取单个可读知识库详情（不可读一律抛 404 防探测）。
     */
    public KnowledgeBaseResponse getBase(String ownerId, String baseId) {
        KnowledgeBaseEntity base = requireReadableBase(ownerId, baseId);
        List<VisibilityGrant> grants =
                accessPolicyService.listGrants(ResourceType.KNOWLEDGE_BASE, base.getId());
        return KnowledgeBaseResponse.fromEntity(base, grants);
    }

    /**
     * 更新知识库名称、说明或可见性配置（不可读 404，可读无管理权 403）。
     */
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeBaseResponse updateBase(
            String ownerId, String baseId, KnowledgeBasePatchRequest req) {
        String owner = requireText(ownerId, "owner_id_required");
        boolean hasVisibilityPatch =
                req.isVisibilityScopeSet()
                        || req.isOwnerDepartmentIdSet()
                        || req.isVisibilityGrantsSet();
        if (req.getName() == null && req.getDescription() == null && !hasVisibilityPatch) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_base_patch_empty");
        }
        if (req.isVisibilityScopeSet() && req.getVisibilityScope() == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_scope_invalid");
        }

        // 先鉴权再加行锁，保持与既有控制面一致的 404/403 边界
        requireManageableBase(owner, baseId);
        KnowledgeBaseEntity current = baseMapper.lockActiveById(baseId);
        if (current == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "knowledge_base_not_found");
        }

        String nextName =
                req.getName() != null
                        ? cleanText(req.getName(), 120, "knowledge_base_name_invalid")
                        : current.getName();
        String nextDescription =
                req.getDescription() != null
                        ? cleanText(req.getDescription(), 500, "knowledge_base_description_invalid")
                        : current.getDescription();

        current.setName(nextName);
        current.setDescription(nextDescription);
        current.setUpdatedAt(clock.instant());

        if (!hasVisibilityPatch) {
            baseMapper.updateById(current);
            List<VisibilityGrant> grants =
                    accessPolicyService.listGrants(ResourceType.KNOWLEDGE_BASE, baseId);
            return KnowledgeBaseResponse.fromEntity(current, grants);
        }

        VisibilityScope targetScope =
                req.isVisibilityScopeSet()
                        ? VisibilityScope.fromValue(req.getVisibilityScope())
                        : VisibilityScope.fromValue(current.getVisibilityScope());
        String targetDept;
        if (!req.isOwnerDepartmentIdSet()) {
            targetDept =
                    targetScope == VisibilityScope.DEPARTMENT
                            ? current.getOwnerDepartmentId()
                            : null;
        } else {
            targetDept = req.getOwnerDepartmentId();
        }
        List<VisibilityGrantInput> explicitGrants =
                !req.isVisibilityGrantsSet() || req.getVisibilityGrants() == null
                        ? null
                        : req.getVisibilityGrants().stream()
                                .map(VisibilityGrantRequest::toInput)
                                .toList();

        ResolvedVisibilityConfig resolved =
                accessPolicyService.resolveAndValidateVisibility(
                        owner,
                        ResourceType.KNOWLEDGE_BASE,
                        targetScope,
                        targetDept,
                        explicitGrants,
                        false,
                        toAccessTarget(current),
                        !req.isVisibilityGrantsSet());

        current.setVisibilityScope(resolved.visibilityScope().value());
        current.setOwnerDepartmentId(resolved.ownerDepartmentId());
        baseMapper.updateById(current);

        List<VisibilityGrant> grants;
        if (resolved.grants() != null) {
            grants =
                    accessPolicyService.replaceResourceGrants(
                            ResourceType.KNOWLEDGE_BASE, baseId, resolved.grants());
        } else {
            grants = accessPolicyService.listGrants(ResourceType.KNOWLEDGE_BASE, baseId);
        }
        return KnowledgeBaseResponse.fromEntity(current, grants);
    }

    /**
     * 软删除知识库并登记异步物理清理任务。
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteBase(String ownerId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        requireManageableBase(owner, baseId);
        KnowledgeBaseEntity locked = baseMapper.lockActiveById(baseId);
        if (locked == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "knowledge_base_not_found");
        }
        Instant now = clock.instant();
        locked.setDeletedTime(now);
        locked.setUpdatedAt(now);
        baseMapper.updateById(locked);
        // 清理原有授权记录并投递后台 cleanup 任务回收 MinIO 原件
        accessPolicyService.replaceResourceGrants(ResourceType.KNOWLEDGE_BASE, baseId, List.of());
        enqueueCleanupJob(owner, baseId, now);
    }

    // =========================================================================
    // 2. 文档导入、替换、列表、版本、重试与下载
    // =========================================================================

    /**
     * 幂等创建文本文档并入队后台向量化任务。
     */
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeImportResponse createTextDocument(
            String ownerId, String baseId, String title, String text, String requestKey) {
        String owner = requireText(ownerId, "owner_id_required");
        requireManageableBase(owner, baseId);
        String normalizedTitle = cleanText(title, 255, "document_title_invalid");
        String normalizedText = normalizeTextContent(text);
        String key = validateRequestKey(requestKey);
        String digest = sha256Hex(normalizedText.getBytes(StandardCharsets.UTF_8));
        String requestHash =
                canonicalRequestHash("create", baseId, normalizedTitle, null, null, "text", digest);

        KnowledgeRequestEntity existing = requestMapper.findByKey(owner, "create", key);
        if (existing != null) {
            if (!requestHash.equals(existing.getRequestHash())) {
                throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
            }
            return new KnowledgeImportResponse(
                    existing.getDocumentId(),
                    existing.getVersionId(),
                    DocumentState.QUEUED,
                    statusUrl(baseId, existing.getDocumentId()));
        }

        checkOwnerQuota(owner, 0, 1);

        Instant now = clock.instant();
        String docId = Ids.newId("kdoc");
        String verId = Ids.newId("kver");
        insertDocumentAndVersionAndJob(
                owner,
                baseId,
                docId,
                verId,
                normalizedTitle,
                null,
                normalizedText,
                digest,
                "create",
                key,
                requestHash,
                now);
        return new KnowledgeImportResponse(
                docId, verId, DocumentState.QUEUED, statusUrl(baseId, docId));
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
        String owner = requireText(ownerId, "owner_id_required");
        requireManageableBase(owner, baseId);
        String normalizedTitle = cleanText(title, 255, "document_title_invalid");
        String safeFilename = normalizeFilename(filename);
        documentParserService.validateUpload(safeFilename, content);
        String mediaType = documentParserService.resolveMediaType(safeFilename);
        if (mediaType == null) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "document_type_unsupported");
        }
        String key = validateRequestKey(requestKey);
        String sha256 = sha256Hex(content);
        String requestHash =
                canonicalRequestHash(
                        "create", baseId, normalizedTitle, safeFilename, mediaType, "file", sha256);

        // 先检查幂等重放与配额，避免写入孤儿对象到 MinIO
        KnowledgeRequestEntity existing = requestMapper.findByKey(owner, "create", key);
        if (existing != null) {
            if (!requestHash.equals(existing.getRequestHash())) {
                throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
            }
            return new KnowledgeImportResponse(
                    existing.getDocumentId(),
                    existing.getVersionId(),
                    DocumentState.QUEUED,
                    statusUrl(baseId, existing.getDocumentId()));
        }
        checkOwnerQuota(owner, content.length, 1);

        String sourceId = Ids.newId("ksrc");
        String ownerScope = sha256Hex(owner.getBytes(StandardCharsets.UTF_8));
        String storageKey =
                "knowledge/" + ownerScope + "/" + sourceId + "/" + sha256.substring(0, 2) + "/" + sha256;
        objectStorageService.putBytes(storageKey, content, mediaType);

        Instant now = clock.instant();
        KnowledgeSourceEntity src = new KnowledgeSourceEntity();
        src.setId(sourceId);
        src.setOwnerId(owner);
        src.setStorageKey(storageKey);
        src.setFilename(safeFilename);
        src.setMediaType(mediaType);
        src.setSizeBytes(content.length);
        src.setSha256(sha256);
        src.setCreatedAt(now);
        sourceMapper.insert(src);

        String docId = Ids.newId("kdoc");
        String verId = Ids.newId("kver");
        insertDocumentAndVersionAndJob(
                owner,
                baseId,
                docId,
                verId,
                normalizedTitle,
                sourceId,
                null,
                sha256,
                "create",
                key,
                requestHash,
                now);
        return new KnowledgeImportResponse(
                docId, verId, DocumentState.QUEUED, statusUrl(baseId, docId));
    }

    /**
     * 幂等替换文本文档新版本（pending_version_id 存在时返回 409 document_update_in_progress）。
     */
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeImportResponse replaceTextDocument(
            String ownerId, String baseId, String documentId, String text, String requestKey) {
        String owner = requireText(ownerId, "owner_id_required");
        requireManageableBase(owner, baseId);
        String normalizedText = normalizeTextContent(text);
        String key = validateRequestKey(requestKey);
        String digest = sha256Hex(normalizedText.getBytes(StandardCharsets.UTF_8));
        String requestHash =
                canonicalRequestHash(
                        "replace", baseId + "/" + documentId, null, null, null, "text", digest);

        KnowledgeRequestEntity existing = requestMapper.findByKey(owner, "replace", key);
        if (existing != null) {
            if (!requestHash.equals(existing.getRequestHash())) {
                throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
            }
            return new KnowledgeImportResponse(
                    existing.getDocumentId(),
                    existing.getVersionId(),
                    DocumentState.QUEUED,
                    statusUrl(baseId, existing.getDocumentId()));
        }

        KnowledgeDocumentEntity doc = lockVisibleDocumentForReplace(owner, baseId, documentId);
        Instant now = clock.instant();
        String verId = Ids.newId("kver");
        appendVersionAndJob(
                owner, doc, verId, null, normalizedText, digest, "replace", key, requestHash, now);
        return new KnowledgeImportResponse(
                doc.getId(), verId, DocumentState.QUEUED, statusUrl(baseId, doc.getId()));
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
        String owner = requireText(ownerId, "owner_id_required");
        requireManageableBase(owner, baseId);
        String safeFilename = normalizeFilename(filename);
        documentParserService.validateUpload(safeFilename, content);
        String mediaType = documentParserService.resolveMediaType(safeFilename);
        if (mediaType == null) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "document_type_unsupported");
        }
        String key = validateRequestKey(requestKey);
        String sha256 = sha256Hex(content);
        String requestHash =
                canonicalRequestHash(
                        "replace",
                        baseId + "/" + documentId,
                        null,
                        safeFilename,
                        mediaType,
                        "file",
                        sha256);

        KnowledgeRequestEntity existing = requestMapper.findByKey(owner, "replace", key);
        if (existing != null) {
            if (!requestHash.equals(existing.getRequestHash())) {
                throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
            }
            return new KnowledgeImportResponse(
                    existing.getDocumentId(),
                    existing.getVersionId(),
                    DocumentState.QUEUED,
                    statusUrl(baseId, existing.getDocumentId()));
        }

        KnowledgeDocumentEntity doc = lockVisibleDocumentForReplace(owner, baseId, documentId);
        checkOwnerQuota(owner, content.length, 0);

        String sourceId = Ids.newId("ksrc");
        String ownerScope = sha256Hex(owner.getBytes(StandardCharsets.UTF_8));
        String storageKey =
                "knowledge/" + ownerScope + "/" + sourceId + "/" + sha256.substring(0, 2) + "/" + sha256;
        objectStorageService.putBytes(storageKey, content, mediaType);

        Instant now = clock.instant();
        KnowledgeSourceEntity src = new KnowledgeSourceEntity();
        src.setId(sourceId);
        src.setOwnerId(owner);
        src.setStorageKey(storageKey);
        src.setFilename(safeFilename);
        src.setMediaType(mediaType);
        src.setSizeBytes(content.length);
        src.setSha256(sha256);
        src.setCreatedAt(now);
        sourceMapper.insert(src);

        String verId = Ids.newId("kver");
        appendVersionAndJob(
                owner, doc, verId, sourceId, null, sha256, "replace", key, requestHash, now);
        return new KnowledgeImportResponse(
                doc.getId(), verId, DocumentState.QUEUED, statusUrl(baseId, doc.getId()));
    }

    /**
     * 分页列出知识库文档并装配最新摘要版本。
     */
    public KnowledgeDocumentListResponse listDocuments(
            String ownerId, String baseId, int page, int pageSize) {
        String owner = requireText(ownerId, "owner_id_required");
        requireReadableBase(owner, baseId);
        if (page < 1 || pageSize < 1 || pageSize > KnowledgeModels.MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        List<KnowledgeDocumentEntity> docs =
                documentMapper.listVisibleDocuments(
                        owner, baseId, (page - 1) * pageSize, pageSize);
        Map<String, KnowledgeDocumentVersionEntity> latestMap = loadLatestVersions(docs);
        List<KnowledgeDocumentResponse> items =
                docs.stream()
                        .map(d -> KnowledgeDocumentResponse.fromEntity(d, latestMap.get(d.getId())))
                        .toList();
        return new KnowledgeDocumentListResponse(items, page, pageSize);
    }

    /**
     * 读取单个文档详情与最新版本状态。
     */
    public KnowledgeDocumentResponse getDocument(
            String ownerId, String baseId, String documentId) {
        String owner = requireText(ownerId, "owner_id_required");
        requireReadableBase(owner, baseId);
        KnowledgeDocumentEntity doc = documentMapper.findVisibleDocument(owner, baseId, documentId);
        if (doc == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
        }
        Map<String, KnowledgeDocumentVersionEntity> latest = loadLatestVersions(List.of(doc));
        return KnowledgeDocumentResponse.fromEntity(doc, latest.get(doc.getId()));
    }

    /**
     * 列出文档全部历史版本（按创建时间倒序）。
     */
    public List<KnowledgeVersionResponse> listVersions(
            String ownerId, String baseId, String documentId) {
        String owner = requireText(ownerId, "owner_id_required");
        requireReadableBase(owner, baseId);
        KnowledgeDocumentEntity doc = documentMapper.findVisibleDocument(owner, baseId, documentId);
        if (doc == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
        }
        List<KnowledgeDocumentVersionEntity> versions =
                versionMapper.selectList(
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
        String owner = requireText(ownerId, "owner_id_required");
        requireManageableBase(owner, baseId);

        KnowledgeDocumentEntity doc = documentMapper.lockActiveById(documentId);
        if (doc == null || !baseId.equals(doc.getKnowledgeBaseId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
        }
        if (doc.getPendingVersionId() != null) {
            throw new DomainException(HttpStatus.CONFLICT, "document_update_in_progress");
        }
        KnowledgeDocumentVersionEntity version =
                versionMapper.lockByIdAndDocumentId(versionId, documentId);
        if (version == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "version_not_found");
        }
        if (!DocumentState.FAILED.value().equals(version.getState())) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "version_retry_not_allowed");
        }

        Instant now = clock.instant();
        version.setState(DocumentState.QUEUED.value());
        version.setErrorCode(null);
        version.setWarnings(List.of());
        version.setChunkCount(0);
        version.setCompletedAt(null);
        version.setProfileId(embeddingClient.profileId());
        versionMapper.updateById(version);

        doc.setPendingVersionId(version.getId());
        doc.setUpdatedAt(now);
        documentMapper.updateById(doc);

        enqueueIngestJob(owner, version.getId(), now);
        return KnowledgeVersionResponse.fromEntity(version);
    }

    /**
     * 重命名文档标题。
     */
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeDocumentResponse renameDocument(
            String ownerId, String baseId, String documentId, String title) {
        String owner = requireText(ownerId, "owner_id_required");
        String normalized = cleanText(title, 255, "document_title_invalid");
        requireManageableBase(owner, baseId);

        KnowledgeDocumentEntity doc = documentMapper.lockActiveById(documentId);
        if (doc == null || !baseId.equals(doc.getKnowledgeBaseId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
        }
        doc.setTitle(normalized);
        doc.setUpdatedAt(clock.instant());
        documentMapper.updateById(doc);
        Map<String, KnowledgeDocumentVersionEntity> latest = loadLatestVersions(List.of(doc));
        return KnowledgeDocumentResponse.fromEntity(doc, latest.get(doc.getId()));
    }

    /**
     * 软删除文档并投递异步原件清理任务。
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteDocument(String ownerId, String baseId, String documentId) {
        String owner = requireText(ownerId, "owner_id_required");
        requireManageableBase(owner, baseId);

        KnowledgeDocumentEntity doc = documentMapper.lockActiveById(documentId);
        if (doc == null || !baseId.equals(doc.getKnowledgeBaseId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "document_not_found");
        }
        Instant now = clock.instant();
        doc.setDeletedTime(now);
        doc.setUpdatedAt(now);
        documentMapper.updateById(doc);
        enqueueCleanupJob(owner, "doc:" + documentId, now);
    }

    /**
     * 鉴权下载指定版本的原文或上传原件字节。
     */
    public DownloadedSource downloadSource(
            String ownerId, String baseId, String documentId, String versionId) {
        String owner = requireText(ownerId, "owner_id_required");
        requireReadableBase(owner, baseId);
        KnowledgeDocumentEntity doc = documentMapper.findVisibleDocument(owner, baseId, documentId);
        if (doc == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "source_not_found");
        }
        KnowledgeDocumentVersionEntity version =
                versionMapper.selectOne(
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
        if (src == null || src.getStorageKey() == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "source_not_found");
        }
        byte[] bytes =
                objectStorageService.getBytes(
                        src.getStorageKey(), KnowledgeModels.MAX_ORIGINAL_BYTES);
        return new DownloadedSource(src.getFilename(), src.getMediaType(), bytes);
    }

    public record DownloadedSource(String filename, String mediaType, byte[] content) {}

    /**
     * 读取单个知识片段详情。
     */
    public KnowledgeSearchHit getChunk(String ownerId, String baseId, String chunkId) {
        String owner = requireText(ownerId, "owner_id_required");
        requireReadableBase(owner, baseId);
        ChunkProjection row = chunkMapper.getVisibleChunk(owner, baseId, chunkId);
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "chunk_not_found");
        }
        SearchHit hit = toSearchHit(row, List.of());
        return KnowledgeSearchHit.fromDomain(hit);
    }

    // =========================================================================
    // 3. 混合检索（全文 + pgvector HNSW 语义 + RRF 融合 + 邻接合并 + 上下文预算）
    // =========================================================================

    /**
     * 在指定知识库集合内执行关键词与语义双路混合检索。
     */
    public SearchResult search(
            String ownerId,
            List<String> baseIds,
            String query,
            int limit,
            int contextBudget,
            boolean skipAccessCheck) {
        String owner = requireText(ownerId, "owner_id_required");
        String normalizedQuery = query != null ? query.trim() : "";
        if (normalizedQuery.isEmpty()
                || normalizedQuery.length() > 4000
                || limit < 1
                || limit > 20
                || contextBudget < 1
                || contextBudget > 20_000) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "search_request_invalid");
        }
        if (baseIds == null || baseIds.isEmpty() || baseIds.size() > MAX_SEARCH_BASES) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_base_ids_invalid");
        }

        if (!skipAccessCheck) {
            Set<String> readable = filterReadableBaseIds(owner, baseIds);
            if (!readable.containsAll(baseIds)) {
                throw new DomainException(HttpStatus.NOT_FOUND, "knowledge_base_not_found");
            }
        }

        String profileId = embeddingClient.profileId();

        // 并行触发关键词检索分支与远程 Embedding 语义检索分支
        CompletableFuture<BranchOutcome> keywordFuture =
                CompletableFuture.supplyAsync(
                        () -> runKeywordBranch(owner, baseIds, normalizedQuery));
        CompletableFuture<BranchOutcome> semanticFuture =
                CompletableFuture.supplyAsync(
                        () -> runSemanticBranch(owner, baseIds, normalizedQuery, profileId));

        BranchOutcome keywordOutcome;
        BranchOutcome semanticOutcome;
        try {
            keywordOutcome = keywordFuture.join();
            semanticOutcome = semanticFuture.join();
        } catch (CompletionException ce) {
            throw new DomainException(
                    HttpStatus.SERVICE_UNAVAILABLE, "knowledge_search_unavailable");
        }

        List<String> channels = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        Map<String, SearchHit> ranked = new LinkedHashMap<>();
        Map<String, Double> rrfScores = new HashMap<>();

        if (keywordOutcome.errorReason() != null) {
            degraded.add(keywordOutcome.errorReason());
        } else {
            channels.add("keyword");
            accumulateRrf(keywordOutcome.hits(), "keyword", ranked, rrfScores);
        }

        if (semanticOutcome.errorReason() != null) {
            degraded.add(semanticOutcome.errorReason());
        } else {
            channels.add("semantic");
            accumulateRrf(semanticOutcome.hits(), "semantic", ranked, rrfScores);
        }
        if (semanticOutcome.profileDegraded()) {
            degraded.add("semantic_profile_incompatible");
        }

        if (channels.isEmpty()) {
            throw new DomainException(
                    HttpStatus.SERVICE_UNAVAILABLE, "knowledge_search_unavailable");
        }

        List<SearchHit> ordered = new ArrayList<>(ranked.values());
        ordered.sort(
                Comparator.comparingDouble((SearchHit h) -> -rrfScores.getOrDefault(h.chunkId(), 0.0))
                        .thenComparing(SearchHit::documentId)
                        .thenComparingInt(SearchHit::chunkOrdinal));

        List<SearchHit> merged = mergeAdjacentHits(ordered, rrfScores);
        List<SearchHit> bounded = applyContextBudget(merged, contextBudget);

        // 最终过滤仍处于有效版本且未删除文档的片段，防止并发替换/删除导致脏读
        if (!bounded.isEmpty()) {
            List<String> candidateIds = bounded.stream().map(SearchHit::chunkId).toList();
            Set<String> activeIds =
                    Set.copyOf(chunkMapper.filterActiveChunkIds(owner, candidateIds));
            bounded = bounded.stream().filter(h -> activeIds.contains(h.chunkId())).toList();
        }

        List<SearchHit> finalHits =
                bounded.size() > limit ? bounded.subList(0, limit) : bounded;
        List<String> dedupedDegraded = List.copyOf(new LinkedHashSet<>(degraded));
        return new SearchResult(finalHits, List.copyOf(channels), dedupedDegraded);
    }

    private record BranchOutcome(
            List<SearchHit> hits, String errorReason, boolean profileDegraded) {}

    private BranchOutcome runKeywordBranch(
            String owner, List<String> baseIds, String query) {
        try {
            List<String> tokens = tokenizer.tokenize(query);
            String tsQuery = tokenizer.buildTsQuery(tokens);
            if (tsQuery.isEmpty()) {
                return new BranchOutcome(List.of(), null, false);
            }
            List<ChunkProjection> rows =
                    chunkMapper.searchKeyword(owner, baseIds, tsQuery, CHANNEL_CANDIDATE_LIMIT);
            List<SearchHit> hits =
                    rows.stream().map(r -> toSearchHit(r, List.of("keyword"))).toList();
            return new BranchOutcome(hits, null, false);
        } catch (Exception e) {
            return new BranchOutcome(List.of(), "keyword_search_unavailable", false);
        }
    }

    private BranchOutcome runSemanticBranch(
            String owner, List<String> baseIds, String query, String profileId) {
        if (!embeddingClient.isConfigured()) {
            return new BranchOutcome(List.of(), "semantic_unavailable", false);
        }
        float[] vector;
        try {
            List<float[]> vectors = embeddingClient.embed(List.of(query));
            if (vectors.size() != 1 || vectors.get(0).length != embeddingClient.getDimensions()) {
                return new BranchOutcome(List.of(), "embedding_profile_mismatch", false);
            }
            vector = vectors.get(0);
        } catch (Exception e) {
            return new BranchOutcome(List.of(), "semantic_unavailable", false);
        }

        try {
            String literal = RemoteEmbeddingClient.toPgVectorLiteral(vector);
            Double maxDistance = semanticMinScore > 0.0 ? (1.0 - semanticMinScore) : null;
            boolean hasIncompatible =
                    chunkMapper.hasIncompatibleProfile(owner, baseIds, profileId) != null;

            List<ChunkProjection> rows =
                    executeSemanticQuery(
                            owner, baseIds, literal, CHANNEL_CANDIDATE_LIMIT, profileId, maxDistance);
            if (hasIncompatible && rows.isEmpty()) {
                if (semanticMinScore > 0.0) {
                    List<ChunkProjection> probe =
                            executeSemanticQuery(owner, baseIds, literal, 1, profileId, null);
                    if (!probe.isEmpty()) {
                        return new BranchOutcome(List.of(), null, true);
                    }
                }
                return new BranchOutcome(List.of(), "semantic_profile_incompatible", false);
            }

            List<SearchHit> hits =
                    rows.stream().map(r -> toSearchHit(r, List.of("semantic"))).toList();
            return new BranchOutcome(hits, null, hasIncompatible);
        } catch (Exception e) {
            return new BranchOutcome(List.of(), "semantic_search_unavailable", false);
        }
    }

    @Transactional(readOnly = true)
    protected List<ChunkProjection> executeSemanticQuery(
            String owner,
            List<String> baseIds,
            String vectorLiteral,
            int limit,
            String profileId,
            Double maxDistance) {
        // 仅在 PostgreSQL 事务局部开启 HNSW 迭代扫描（在测试/非 PG 环境忽略该 SET LOCAL 失败）
        try {
            chunkMapper.enableHnswIterativeScan();
        } catch (Exception ignored) {
            // 非 PostgreSQL 方言或 mock 环境无需中止检索
        }
        return chunkMapper.searchSemantic(
                owner, baseIds, vectorLiteral, limit, profileId, maxDistance);
    }

    // =========================================================================
    // 4. 项目知识库绑定与 Agent 默认检索范围解析
    // =========================================================================

    /**
     * 列出当前用户项目关联且仍具实时可读权限的知识库列表。
     */
    public List<KnowledgeBaseResponse> listProjectBases(String ownerId, String projectId) {
        String owner = requireText(ownerId, "owner_id_required");
        projectService.get(owner, projectId);
        List<KnowledgeBaseEntity> bound = projectKnowledgeMapper.listProjectBases(owner, projectId);
        if (bound.isEmpty()) {
            return List.of();
        }
        List<KnowledgeBaseEntity> readable = filterReadableBases(owner, bound);
        List<String> ids = readable.stream().map(KnowledgeBaseEntity::getId).toList();
        Map<String, List<VisibilityGrant>> grantsMap =
                ids.isEmpty()
                        ? Map.of()
                        : accessPolicyService.listGrantsForResources(ResourceType.KNOWLEDGE_BASE, ids);
        return readable.stream()
                .map(
                        b ->
                                KnowledgeBaseResponse.fromEntity(
                                        b, grantsMap.getOrDefault(b.getId(), List.of())))
                .toList();
    }

    /**
     * 幂等绑定个人项目与当前用户可读的任意层级知识库（上限 20）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void bindProjectBase(String ownerId, String projectId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        projectService.get(owner, projectId);
        requireReadableBase(owner, baseId);

        if (projectKnowledgeMapper.existsBinding(projectId, baseId) > 0) {
            return;
        }
        long count = projectKnowledgeMapper.countProjectBases(owner, projectId);
        if (count >= KnowledgeModels.MAX_PROJECT_KNOWLEDGE_BASES) {
            throw new DomainException(HttpStatus.CONFLICT, "project_knowledge_limit_reached");
        }
        projectKnowledgeMapper.insertBinding(projectId, baseId, owner, clock.instant());
    }

    /**
     * 幂等解除项目与知识库关联。
     */
    @Transactional(rollbackFor = Exception.class)
    public void unbindProjectBase(String ownerId, String projectId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        projectService.get(owner, projectId);
        projectKnowledgeMapper.deleteBinding(owner, projectId, baseId);
    }

    /**
     * 解析 Agent builtin_knowledge_search 的实际检索知识库范围：
     * - requestedBaseIds != null 且为空 []：显式关闭知识库检索，返回 Optional.empty()；
     * - requestedBaseIds != null 且非空：按权限过滤后返回；
     * - requestedBaseIds == null：返回项目绑定库 ∪ 用户可读的部门库与公司公共库（按项目>部门>公司优先级去重，上限 20）。
     */
    public Optional<List<String>> resolveSearchableBaseIds(
            String ownerId, String projectId, List<String> requestedBaseIds) {
        String owner = requireText(ownerId, "owner_id_required");
        if (requestedBaseIds != null) {
            if (requestedBaseIds.isEmpty()) {
                return Optional.empty();
            }
            List<String> deduped = List.copyOf(new LinkedHashSet<>(requestedBaseIds));
            if (deduped.size() > MAX_SEARCH_BASES) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_scope_unavailable");
            }
            Set<String> readable = filterReadableBaseIds(owner, deduped);
            List<String> effective = deduped.stream().filter(readable::contains).toList();
            return effective.isEmpty() ? Optional.empty() : Optional.of(effective);
        }

        Set<String> ordered = new LinkedHashSet<>();
        // 1. 项目绑定库优先
        if (projectId != null && !projectId.isBlank()) {
            try {
                for (KnowledgeBaseResponse b : listProjectBases(owner, projectId)) {
                    ordered.add(b.id());
                }
            } catch (DomainException ignored) {
                // 项目不存在或无权时跳过项目库
            }
        }
        // 2. 合并当前用户可读的部门库与公司公共库（不自动混入未绑项目的个人库）
        List<KnowledgeBaseEntity> sharedCandidates =
                baseMapper.selectList(
                        new LambdaQueryWrapper<KnowledgeBaseEntity>()
                                .isNull(KnowledgeBaseEntity::getDeletedTime)
                                .in(
                                        KnowledgeBaseEntity::getVisibilityScope,
                                        List.of(
                                                VisibilityScope.DEPARTMENT.value(),
                                                VisibilityScope.COMPANY.value()))
                                .orderByDesc(KnowledgeBaseEntity::getUpdatedAt));
        List<KnowledgeBaseEntity> readableShared = filterReadableBases(owner, sharedCandidates);
        // 部门库优先于公司库
        for (KnowledgeBaseEntity kb : readableShared) {
            if (VisibilityScope.DEPARTMENT.value().equals(kb.getVisibilityScope())) {
                ordered.add(kb.getId());
            }
        }
        for (KnowledgeBaseEntity kb : readableShared) {
            if (VisibilityScope.COMPANY.value().equals(kb.getVisibilityScope())) {
                ordered.add(kb.getId());
            }
        }
        if (ordered.isEmpty()) {
            return Optional.empty();
        }
        List<String> result = new ArrayList<>(ordered);
        if (result.size() > MAX_SEARCH_BASES) {
            result = result.subList(0, MAX_SEARCH_BASES);
        }
        return Optional.of(Collections.unmodifiableList(result));
    }

    // =========================================================================
    // 内部辅助方法
    // =========================================================================

    private KnowledgeBaseEntity requireReadableBase(String ownerId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        KnowledgeBaseEntity base =
                baseMapper.selectOne(
                        new LambdaQueryWrapper<KnowledgeBaseEntity>()
                                .eq(KnowledgeBaseEntity::getId, baseId)
                                .isNull(KnowledgeBaseEntity::getDeletedTime));
        accessPolicyService.requireReadableOrNotFound(
                owner, base != null ? toAccessTarget(base) : null, "knowledge_base_not_found");
        return base;
    }

    private void requireManageableBase(String ownerId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        KnowledgeBaseEntity base =
                baseMapper.selectOne(
                        new LambdaQueryWrapper<KnowledgeBaseEntity>()
                                .eq(KnowledgeBaseEntity::getId, baseId)
                                .isNull(KnowledgeBaseEntity::getDeletedTime));
        accessPolicyService.requireManageable(
                owner, base != null ? toAccessTarget(base) : null, "knowledge_base_not_found");
    }

    private List<KnowledgeBaseEntity> filterReadableBases(
            String ownerId, List<KnowledgeBaseEntity> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<ResourceAccessTarget> targets =
                candidates.stream().map(KnowledgeService::toAccessTarget).toList();
        List<ResourceAccessTarget> readableTargets =
                accessPolicyService.filterReadableTargets(
                        ownerId, ResourceType.KNOWLEDGE_BASE, targets);
        Set<String> readableIds = new LinkedHashSet<>();
        for (ResourceAccessTarget t : readableTargets) {
            readableIds.add(t.resourceId());
        }
        return candidates.stream().filter(b -> readableIds.contains(b.getId())).toList();
    }

    private Set<String> filterReadableBaseIds(String ownerId, List<String> baseIds) {
        if (baseIds == null || baseIds.isEmpty()) {
            return Set.of();
        }
        List<KnowledgeBaseEntity> bases =
                baseMapper.selectList(
                        new LambdaQueryWrapper<KnowledgeBaseEntity>()
                                .in(KnowledgeBaseEntity::getId, baseIds)
                                .isNull(KnowledgeBaseEntity::getDeletedTime));
        List<KnowledgeBaseEntity> readable = filterReadableBases(ownerId, bases);
        Set<String> ids = new LinkedHashSet<>();
        for (KnowledgeBaseEntity b : readable) {
            ids.add(b.getId());
        }
        return ids;
    }

    private static ResourceAccessTarget toAccessTarget(KnowledgeBaseEntity entity) {
        return new ResourceAccessTarget(
                ResourceType.KNOWLEDGE_BASE,
                entity.getId(),
                VisibilityScope.fromValue(entity.getVisibilityScope()),
                entity.getOwnerId(),
                entity.getOwnerDepartmentId());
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

    private KnowledgeDocumentEntity lockVisibleDocumentForReplace(
            String ownerId, String baseId, String documentId) {
        KnowledgeDocumentEntity doc = documentMapper.lockActiveById(documentId);
        if (doc == null || !baseId.equals(doc.getKnowledgeBaseId())) {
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
            String operation,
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

    private void appendVersionAndJob(
            String owner,
            KnowledgeDocumentEntity doc,
            String verId,
            String sourceId,
            String sourceText,
            String contentHash,
            String operation,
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
        version.setContentHash(contentHash);
        version.setProfileId(embeddingClient.profileId());
        version.setState(DocumentState.QUEUED.value());
        version.setErrorCode(null);
        version.setWarnings(List.of());
        version.setChunkCount(0);
        version.setCreatedAt(now);
        version.setCompletedAt(null);
        versionMapper.insert(version);
    }

    private void enqueueIngestJob(String ownerId, String versionId, Instant now) {
        KnowledgeJobEntity job = new KnowledgeJobEntity();
        job.setId(Ids.newId("kjob"));
        job.setOwnerId(ownerId);
        job.setKind("ingest");
        job.setTargetId(versionId);
        job.setState("queued");
        job.setAttempt(0);
        job.setFencingToken(0);
        job.setNextAttemptAt(now);
        job.setCreatedAt(now);
        job.setUpdatedAt(now);
        jobMapper.insert(job);
    }

    private void enqueueCleanupJob(String ownerId, String targetId, Instant now) {
        KnowledgeJobEntity job = new KnowledgeJobEntity();
        job.setId(Ids.newId("kjob"));
        job.setOwnerId(ownerId);
        job.setKind("cleanup");
        job.setTargetId(targetId);
        job.setState("queued");
        job.setAttempt(0);
        job.setFencingToken(0);
        job.setNextAttemptAt(now);
        job.setCreatedAt(now);
        job.setUpdatedAt(now);
        jobMapper.insert(job);
    }

    private void recordIdempotentRequest(
            String owner,
            String operation,
            String requestKey,
            String requestHash,
            String docId,
            String verId,
            Instant now) {
        KnowledgeRequestEntity req = new KnowledgeRequestEntity();
        req.setOwnerId(owner);
        req.setOperation(operation);
        req.setRequestKey(requestKey);
        req.setRequestHash(requestHash);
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
        List<KnowledgeDocumentVersionEntity> all =
                versionMapper.selectList(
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

    private static void accumulateRrf(
            List<SearchHit> hits,
            String channel,
            Map<String, SearchHit> ranked,
            Map<String, Double> scores) {
        for (int i = 0; i < hits.size(); i++) {
            SearchHit hit = hits.get(i);
            int position = i + 1;
            SearchHit previous = ranked.get(hit.chunkId());
            if (previous != null) {
                Set<String> mergedChannels = new LinkedHashSet<>(previous.channels());
                mergedChannels.add(channel);
                ranked.put(
                        hit.chunkId(),
                        new SearchHit(
                                previous.chunkId(),
                                previous.documentId(),
                                previous.versionId(),
                                previous.title(),
                                previous.text(),
                                previous.locators(),
                                List.copyOf(mergedChannels),
                                previous.rank(),
                                previous.chunkOrdinal(),
                                previous.chunkIds(),
                                previous.knowledgeBaseId()));
            } else {
                ranked.put(hit.chunkId(), hit);
            }
            scores.merge(hit.chunkId(), 1.0 / (60 + position), Double::sum);
        }
    }

    private static List<SearchHit> mergeAdjacentHits(
            List<SearchHit> hits, Map<String, Double> scores) {
        Map<String, List<SearchHit>> byDocVer = new LinkedHashMap<>();
        for (SearchHit hit : hits) {
            byDocVer.computeIfAbsent(hit.documentId() + ":" + hit.versionId(), k -> new ArrayList<>())
                    .add(hit);
        }
        List<SearchHit> merged = new ArrayList<>();
        for (List<SearchHit> group : byDocVer.values()) {
            group.sort(Comparator.comparingInt(SearchHit::chunkOrdinal));
            SearchHit current = null;
            double currentScore = 0.0;
            for (SearchHit hit : group) {
                double score = scores.getOrDefault(hit.chunkId(), 0.0);
                if (current != null && hit.chunkOrdinal() == current.chunkOrdinal() + 1) {
                    List<ChunkLocator> locs = new ArrayList<>(current.locators());
                    locs.addAll(hit.locators());
                    Set<String> chans = new LinkedHashSet<>(current.channels());
                    chans.addAll(hit.channels());
                    List<String> cids = new ArrayList<>(current.chunkIds());
                    cids.addAll(hit.chunkIds());
                    currentScore = Math.max(currentScore, score);
                    current =
                            new SearchHit(
                                    current.chunkId(),
                                    current.documentId(),
                                    current.versionId(),
                                    current.title(),
                                    current.text() + "\n" + hit.text(),
                                    List.copyOf(locs),
                                    List.copyOf(chans),
                                    currentScore,
                                    hit.chunkOrdinal(),
                                    List.copyOf(cids),
                                    current.knowledgeBaseId());
                } else {
                    if (current != null) {
                        merged.add(current);
                    }
                    List<String> cids =
                            hit.chunkIds() != null && !hit.chunkIds().isEmpty()
                                    ? hit.chunkIds()
                                    : List.of(hit.chunkId());
                    currentScore = score;
                    current =
                            new SearchHit(
                                    hit.chunkId(),
                                    hit.documentId(),
                                    hit.versionId(),
                                    hit.title(),
                                    hit.text(),
                                    hit.locators(),
                                    hit.channels(),
                                    currentScore,
                                    hit.chunkOrdinal(),
                                    cids,
                                    hit.knowledgeBaseId());
                }
            }
            if (current != null) {
                merged.add(current);
            }
        }
        merged.sort(
                Comparator.comparingDouble((SearchHit h) -> -h.rank())
                        .thenComparing(SearchHit::documentId)
                        .thenComparingInt(SearchHit::chunkOrdinal));
        return merged;
    }

    private List<SearchHit> applyContextBudget(List<SearchHit> hits, int budget) {
        int remaining = budget;
        List<SearchHit> result = new ArrayList<>();
        for (SearchHit hit : hits) {
            int tokens = countTokens(hit.text());
            if (tokens <= remaining) {
                result.add(hit);
                remaining -= tokens;
                if (remaining == 0) {
                    break;
                }
            } else if (remaining > 0) {
                int prefixLen = largestTokenPrefix(hit.text(), remaining);
                if (prefixLen > 0) {
                    result.add(
                            new SearchHit(
                                    hit.chunkId(),
                                    hit.documentId(),
                                    hit.versionId(),
                                    hit.title(),
                                    hit.text().substring(0, prefixLen),
                                    hit.locators(),
                                    hit.channels(),
                                    hit.rank(),
                                    hit.chunkOrdinal(),
                                    hit.chunkIds(),
                                    hit.knowledgeBaseId()));
                }
                break;
            } else {
                break;
            }
        }
        return result;
    }

    private int largestTokenPrefix(String text, int budget) {
        int low = 0;
        int high = text.length();
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (countTokens(text.substring(0, mid)) <= budget) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low;
    }

    private int countTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return tokenCounter != null ? tokenCounter.countTokens(text) : text.length();
    }

    private static SearchHit toSearchHit(ChunkProjection row, List<String> channels) {
        ChunkLocator locator = ChunkLocator.fromMap(row.getLocator());
        return new SearchHit(
                row.getId(),
                row.getDocumentId(),
                row.getVersionId(),
                row.getTitle(),
                row.getContent(),
                List.of(locator),
                channels,
                0.0,
                row.getOrdinal() != null ? row.getOrdinal() : 0,
                List.of(row.getId()),
                row.getKnowledgeBaseId());
    }

    private static String statusUrl(String baseId, String docId) {
        return "/api/v1/knowledge-bases/" + baseId + "/documents/" + docId;
    }

    private static String requireText(String value, String code) {
        if (value == null || value.trim().isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code);
        }
        return Normalizer.normalize(value.trim(), Normalizer.Form.NFC);
    }

    private static String cleanText(String value, int maxLen, String code) {
        if (value == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code);
        }
        String normalized = value.trim();
        if (normalized.isEmpty() || normalized.length() > maxLen) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code);
        }
        for (int i = 0; i < normalized.length(); i++) {
            if (Character.getType(normalized.charAt(i)) == Character.CONTROL) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code);
            }
        }
        return normalized;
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

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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
        payload.put("content_hash", contentHash);
        payload.put("filename", filename);
        payload.put("media_type", mediaType);
        payload.put("operation", operation);
        payload.put("source_kind", sourceKind);
        payload.put("target_id", targetId);
        payload.put("title", title);
        try {
            String json = CANONICAL_MAPPER.writeValueAsString(payload);
            return sha256Hex(json.getBytes(StandardCharsets.UTF_8));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
