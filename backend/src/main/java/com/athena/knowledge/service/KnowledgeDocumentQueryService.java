package com.athena.knowledge.service;

import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.entity.KnowledgeSourceEntity;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionResponse;
import com.athena.knowledge.service.KnowledgeDocumentService.DownloadedSource;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
    private final ObjectStorageService objectStorageService;

    @Autowired
    public KnowledgeDocumentQueryService(
            KnowledgeService knowledgeService,
            KnowledgeSourceMapper sourceMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeDocumentVersionMapper versionMapper,
            ObjectStorageService objectStorageService) {
        this.knowledgeService = knowledgeService;
        this.sourceMapper = sourceMapper;
        this.documentMapper = documentMapper;
        this.versionMapper = versionMapper;
        this.objectStorageService = objectStorageService;
    }

    public KnowledgeDocumentListResponse listDocuments(
            String ownerId, String baseId, int page, int pageSize) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        knowledgeService.requireViewableBase(owner, baseId);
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

    public KnowledgeDocumentResponse getDocument(
            String ownerId, String baseId, String documentId) {
        KnowledgeDocumentEntity doc = requireVisibleDocument(ownerId, baseId, documentId, "document_not_found");
        Map<String, KnowledgeDocumentVersionEntity> latest = loadLatestVersions(List.of(doc));
        return KnowledgeDocumentResponse.fromEntity(doc, latest.get(doc.getId()));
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
        return versions.stream().map(KnowledgeVersionResponse::fromEntity).toList();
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
