package com.athena.knowledge.service;

import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.entity.KnowledgeSourceEntity;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper.VersionSourceMeta;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionChunkListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionChunkResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionResponse;
import com.athena.knowledge.service.KnowledgeDocumentService.DownloadedSource;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class KnowledgeDocumentQueryService {

    private final KnowledgeService knowledgeService;
    private final KnowledgeSourceMapper sourceMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentVersionMapper versionMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final ObjectStorageService objectStorageService;

    @Autowired
    public KnowledgeDocumentQueryService(
            KnowledgeService knowledgeService,
            KnowledgeSourceMapper sourceMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeDocumentVersionMapper versionMapper,
            KnowledgeChunkMapper chunkMapper,
            ObjectStorageService objectStorageService) {
        this.knowledgeService = knowledgeService;
        this.sourceMapper = sourceMapper;
        this.documentMapper = documentMapper;
        this.versionMapper = versionMapper;
        this.chunkMapper = chunkMapper;
        this.objectStorageService = objectStorageService;
    }

    public KnowledgeDocumentQueryService(
            KnowledgeService knowledgeService,
            KnowledgeSourceMapper sourceMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeDocumentVersionMapper versionMapper,
            ObjectStorageService objectStorageService) {
        this(knowledgeService, sourceMapper, documentMapper, versionMapper, null, objectStorageService);
    }

    public KnowledgeDocumentListResponse listDocuments(
            String ownerId, String baseId, int page, int pageSize) {
        return listDocuments(ownerId, baseId, page, pageSize, null, null);
    }

    public KnowledgeDocumentListResponse listDocuments(
            String ownerId, String baseId, int page, int pageSize, String query, String status) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        knowledgeService.requireViewableBase(owner, baseId);
        if (page < 1 || pageSize < 1 || pageSize > KnowledgeModels.MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        String queryPattern = KnowledgeService.buildLikePattern(query);
        List<String> statuses = resolveStatusFilter(status);
        long total = documentMapper.countVisibleDocuments(owner, baseId, queryPattern, statuses);
        List<KnowledgeDocumentEntity> docs = total == 0L
                ? List.of()
                : documentMapper.listVisibleDocuments(
                        owner, baseId, queryPattern, statuses, (page - 1) * pageSize, pageSize);
        Map<String, KnowledgeDocumentVersionEntity> latestMap = loadLatestVersions(docs);
        Map<String, VersionSourceMeta> sourceMetaMap = loadSourceMeta(
                latestMap.values().stream().map(KnowledgeDocumentVersionEntity::getId).toList());
        List<KnowledgeDocumentResponse> items = docs.stream()
                .map(d -> {
                    KnowledgeDocumentVersionEntity latest = latestMap.get(d.getId());
                    KnowledgeVersionResponse versionResponse = latest != null
                            ? toVersionResponse(latest, sourceMetaMap.get(latest.getId()))
                            : null;
                    return KnowledgeDocumentResponse.fromEntity(d, versionResponse);
                })
                .toList();
        return new KnowledgeDocumentListResponse(items, page, pageSize, total);
    }

    public KnowledgeDocumentResponse getDocument(
            String ownerId, String baseId, String documentId) {
        KnowledgeDocumentEntity doc = requireVisibleDocument(ownerId, baseId, documentId, "document_not_found");
        Map<String, KnowledgeDocumentVersionEntity> latest = loadLatestVersions(List.of(doc));
        KnowledgeDocumentVersionEntity latestVersion = latest.get(doc.getId());
        Map<String, VersionSourceMeta> sourceMetaMap = latestVersion != null
                ? loadSourceMeta(List.of(latestVersion.getId()))
                : Map.of();
        KnowledgeVersionResponse versionResponse = latestVersion != null
                ? toVersionResponse(latestVersion, sourceMetaMap.get(latestVersion.getId()))
                : null;
        return KnowledgeDocumentResponse.fromEntity(doc, versionResponse);
    }

    @SuppressWarnings("null")
    public List<KnowledgeVersionResponse> listVersions(
            String ownerId, String baseId, String documentId) {
        requireVisibleDocument(ownerId, baseId, documentId, "document_not_found");
        List<KnowledgeDocumentVersionEntity> versions = versionMapper.selectList(
                new LambdaQueryWrapper<KnowledgeDocumentVersionEntity>()
                        .eq(KnowledgeDocumentVersionEntity::getDocumentId, documentId)
                        .orderByDesc(KnowledgeDocumentVersionEntity::getCreatedAt)
                        .orderByDesc(KnowledgeDocumentVersionEntity::getId));
        Map<String, VersionSourceMeta> sourceMetaMap = loadSourceMeta(
                versions.stream().map(KnowledgeDocumentVersionEntity::getId).toList());
        return versions.stream()
                .map(v -> toVersionResponse(v, sourceMetaMap.get(v.getId())))
                .toList();
    }

    @SuppressWarnings("null")
    public KnowledgeVersionChunkListResponse listVersionChunks(
            String ownerId, String baseId, String documentId, String versionId, int page, int pageSize) {
        requireVisibleDocument(ownerId, baseId, documentId, "document_not_found");
        if (page < 1 || pageSize < 1 || pageSize > KnowledgeModels.MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        KnowledgeDocumentVersionEntity version = versionMapper.selectOne(
                new LambdaQueryWrapper<KnowledgeDocumentVersionEntity>()
                        .eq(KnowledgeDocumentVersionEntity::getId, versionId)
                        .eq(KnowledgeDocumentVersionEntity::getDocumentId, documentId));
        if (version == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "version_not_found");
        }
        if (chunkMapper == null) {
            return new KnowledgeVersionChunkListResponse(List.of(), page, pageSize, 0L);
        }
        long total = chunkMapper.countByVersionId(versionId);
        List<ChunkProjection> rows = total == 0L
                ? List.of()
                : chunkMapper.listVersionChunksPage(versionId, (page - 1) * pageSize, pageSize);
        List<KnowledgeVersionChunkResponse> items = rows.stream()
                .map(c -> new KnowledgeVersionChunkResponse(
                        c.id(),
                        c.ordinal() != null ? c.ordinal() : 0,
                        c.content(),
                        c.locator()))
                .toList();
        return new KnowledgeVersionChunkListResponse(items, page, pageSize, total);
    }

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

    public Map<String, KnowledgeDocumentVersionEntity> loadLatestVersions(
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

    private Map<String, VersionSourceMeta> loadSourceMeta(List<String> versionIds) {
        if (versionIds == null || versionIds.isEmpty()) {
            return Map.of();
        }
        List<VersionSourceMeta> rows = versionMapper.findSourceMetaByVersionIds(versionIds);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        return rows.stream().collect(Collectors.toMap(
                VersionSourceMeta::versionId,
                Function.identity(),
                (a, b) -> a));
    }

    private static KnowledgeVersionResponse toVersionResponse(
            KnowledgeDocumentVersionEntity version, VersionSourceMeta meta) {
        if (meta == null) {
            return KnowledgeVersionResponse.fromEntity(version);
        }
        return KnowledgeVersionResponse.fromEntity(
                version,
                meta.sourceKind(),
                meta.sourceFilename(),
                meta.sourceMimeType(),
                meta.sourceSizeBytes());
    }

    private static List<String> resolveStatusFilter(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return List.of();
        }
        return switch (rawStatus.trim().toLowerCase(Locale.ROOT)) {
            case "in_progress" -> List.of("queued", "processing");
            case "queued", "processing", "ready", "failed" -> List.of(rawStatus.trim().toLowerCase(Locale.ROOT));
            default -> throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_document_status");
        };
    }

    private KnowledgeDocumentEntity requireVisibleDocument(
            String ownerId, String baseId, String documentId, String notFoundCode) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        knowledgeService.requireViewableBase(owner, baseId);
        KnowledgeDocumentEntity doc = documentMapper.findVisibleDocument(owner, baseId, documentId);
        if (doc == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, notFoundCode);
        }
        return doc;
    }
}
