package com.athena.knowledge.model;

import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.VisibilityScope;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.enums.TextBlockKind;

/**
 * 知识库领域模型与 HTTP 请求/响应 DTO 集合。
 */
public final class KnowledgeModels {

    private KnowledgeModels() {
    }

    public static final int MAX_PROJECT_KNOWLEDGE_BASES = 20;
    public static final int MAX_ORIGINAL_BYTES = 20 * 1024 * 1024;
    public static final int MAX_TEXT_LENGTH = 1_000_000;
    public static final int MAX_PAGE_SIZE = 100;

    /**
     * 知识片段在原始资料中的定位信息。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ChunkLocator(
            ChunkLocatorKind kind,
            Integer page,
            Integer startLine,
            Integer endLine,
            String heading,
            String sheet,
            String cellRange,
            Integer slide,
            String shape,
            String mediaId) {

        public ChunkLocator {
            if (kind == null) {
                kind = ChunkLocatorKind.TEXT;
            }
        }

        public ChunkLocator(ChunkLocatorKind kind) {
            this(kind, null, null, null, null, null, null, null, null, null);
        }

        public static ChunkLocator markdown(int startLine, int endLine, String heading) {
            return new ChunkLocator(ChunkLocatorKind.MARKDOWN, null, startLine, endLine, heading, null, null, null,
                    null, null);
        }

        public static ChunkLocator pdfPage(int page) {
            return new ChunkLocator(ChunkLocatorKind.PDF, page, null, null, null, null, null, null, null, null);
        }

        public static ChunkLocator officeSheet(String sheet, String cellRange) {
            return new ChunkLocator(ChunkLocatorKind.XLSX, null, null, null, null, sheet, cellRange, null, null, null);
        }

        public static ChunkLocator ocr(Integer page, String mediaId) {
            return new ChunkLocator(ChunkLocatorKind.OCR, page, null, null, null, null, null, null, null, mediaId);
        }
    }

    /**
     * 解析器输出的有序文本块。
     */
    public record TextBlock(String text, ChunkLocator locator, TextBlockKind kind) {
        public TextBlock {
            if (kind == null) {
                kind = TextBlockKind.TEXT;
            }
        }

        public TextBlock(String text, ChunkLocator locator) {
            this(text, locator, TextBlockKind.TEXT);
        }
    }

    /**
     * 解析结果（有序文本块与告警列表）。
     */
    public record ParsedDocument(List<TextBlock> blocks, List<String> warnings) {
        public ParsedDocument(List<TextBlock> blocks) {
            this(blocks, List.of());
        }
    }

    /**
     * 检索命中的领域片段。
     */
    public record SearchHit(
            String chunkId,
            String documentId,
            String versionId,
            String title,
            String text,
            List<ChunkLocator> locators,
            List<String> channels,
            double rank,
            int chunkOrdinal,
            List<String> chunkIds,
            String knowledgeBaseId) {

        public SearchHit withRanking(double score, List<String> contributingChannels) {
            return new SearchHit(chunkId, documentId, versionId, title, text, locators,
                    contributingChannels, score, chunkOrdinal, chunkIds, knowledgeBaseId);
        }
    }

    /**
     * 混合检索结果（命中片段、生效检索通道与降级原因）。
     */
    public record SearchResult(
            List<SearchHit> hits, List<String> channels, List<String> degradedReasons) {
    }

    /**
     * 可见性授权请求项。
     */
    public record VisibilityGrantRequest(
            @jakarta.validation.constraints.NotNull GrantTargetType targetType,
            @NotBlank @Size(min = 1, max = 64) String targetId,
            Boolean includeSubdepartments) {

        public VisibilityGrantInput toInput() {
            return new VisibilityGrantInput(
                    targetType,
                    targetId,
                    Boolean.TRUE.equals(includeSubdepartments));
        }
    }

    /**
     * 可见性授权响应项。
     */
    public record VisibilityGrantResponse(
            String id,
            GrantTargetType targetType,
            String targetId,
            boolean includeSubdepartments,
            Instant createdAt) {

        public static VisibilityGrantResponse fromDomain(VisibilityGrant g) {
            return new VisibilityGrantResponse(
                    g.id(),
                    g.targetType(),
                    g.targetId(),
                    g.includeSubdepartments(),
                    g.createdAt());
        }
    }

    /**
     * 创建知识库请求。
     */
    public record KnowledgeBaseRequest(
            @NotBlank @Size(min = 1, max = 120) String name,
            @Size(max = 500) String description,
            VisibilityScope visibilityScope,
            @Size(min = 1, max = 64) String ownerDepartmentId,
            @Valid List<VisibilityGrantRequest> visibilityGrants) {

        public VisibilityScope resolvedScope() {
            return visibilityScope != null ? visibilityScope : VisibilityScope.PERSONAL;
        }
    }

    /**
     * 更新知识库请求（显式区分字段未传递与传 null）。
     */
    public static class KnowledgeBasePatchRequest {
        @Size(min = 1, max = 120)
        private String name;

        @Size(max = 500)
        private String description;

        private VisibilityScope visibilityScope;
        private boolean visibilityScopeSet;

        @Size(min = 1, max = 64)
        private String ownerDepartmentId;

        private boolean ownerDepartmentIdSet;

        @Valid
        private List<VisibilityGrantRequest> visibilityGrants;

        private boolean visibilityGrantsSet;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }

        public VisibilityScope getVisibilityScope() {
            return visibilityScope;
        }

        @JsonSetter("visibility_scope")
        public void setVisibilityScope(VisibilityScope visibilityScope) {
            this.visibilityScope = visibilityScope;
            this.visibilityScopeSet = true;
        }

        public boolean isVisibilityScopeSet() {
            return visibilityScopeSet;
        }

        public String getOwnerDepartmentId() {
            return ownerDepartmentId;
        }

        @JsonSetter("owner_department_id")
        public void setOwnerDepartmentId(String ownerDepartmentId) {
            this.ownerDepartmentId = ownerDepartmentId;
            this.ownerDepartmentIdSet = true;
        }

        public boolean isOwnerDepartmentIdSet() {
            return ownerDepartmentIdSet;
        }

        public List<VisibilityGrantRequest> getVisibilityGrants() {
            return visibilityGrants;
        }

        @JsonSetter("visibility_grants")
        public void setVisibilityGrants(List<VisibilityGrantRequest> visibilityGrants) {
            this.visibilityGrants = visibilityGrants;
            this.visibilityGrantsSet = true;
        }

        public boolean isVisibilityGrantsSet() {
            return visibilityGrantsSet;
        }
    }

    /**
     * 知识库响应 DTO。
     */
    public record KnowledgeBaseResponse(
            String id,
            String name,
            String description,
            VisibilityScope visibilityScope,
            String ownerDepartmentId,
            List<VisibilityGrantResponse> visibilityGrants,
            Instant createdAt,
            Instant updatedAt,
            long documentCount) {

        public static KnowledgeBaseResponse fromEntity(
                KnowledgeBaseEntity entity, List<VisibilityGrant> grants) {
            return fromEntity(entity, grants, 0L);
        }

        public static KnowledgeBaseResponse fromEntity(
                KnowledgeBaseEntity entity, List<VisibilityGrant> grants, long documentCount) {
            List<VisibilityGrantResponse> grantList = grants == null
                    ? List.of()
                    : grants.stream().map(VisibilityGrantResponse::fromDomain).toList();
            return new KnowledgeBaseResponse(
                    entity.getId(),
                    entity.getName(),
                    entity.getDescription(),
                    entity.getVisibilityScope(),
                    entity.getOwnerDepartmentId(),
                    grantList,
                    entity.getCreatedAt(),
                    entity.getUpdatedAt(),
                    documentCount);
        }
    }

    /**
     * 知识库分页列表响应。
     */
    public record KnowledgeBaseListResponse(
            List<KnowledgeBaseResponse> items, int page, int pageSize, long total) {
    }

    /**
     * 文本文档导入/替换请求。
     */
    public record KnowledgeTextRequest(
            @NotBlank @Size(min = 1, max = 255) String title,
            @NotBlank @Size(min = 1, max = MAX_TEXT_LENGTH) String text) {
    }

    /**
     * 文档标题更新请求。
     */
    public record KnowledgeDocumentPatchRequest(
            @NotBlank @Size(min = 1, max = 255) String title) {
    }

    /**
     * 文档版本响应 DTO。
     */
    public record KnowledgeVersionResponse(
            String id,
            String documentId,
            DocumentState status,
            String errorCode,
            List<String> warnings,
            int chunkCount,
            Instant createdAt,
            Instant completedAt,
            String sourceKind,
            String sourceFilename,
            String sourceMimeType,
            Integer sourceSizeBytes) {

        public static KnowledgeVersionResponse fromEntity(KnowledgeDocumentVersionEntity e) {
            boolean isFile = e.getSourceId() != null;
            return fromEntity(
                    e,
                    isFile ? "file" : "text",
                    null,
                    isFile ? null : "text/plain; charset=utf-8",
                    null);
        }

        public static KnowledgeVersionResponse fromEntity(
                KnowledgeDocumentVersionEntity e,
                String sourceKind,
                String sourceFilename,
                String sourceMimeType,
                Integer sourceSizeBytes) {
            return new KnowledgeVersionResponse(
                    e.getId(),
                    e.getDocumentId(),
                    e.getStatus(),
                    e.getErrorCode(),
                    e.getWarnings() != null ? e.getWarnings() : List.of(),
                    e.getChunkCount() != null ? e.getChunkCount() : 0,
                    e.getCreatedAt(),
                    e.getCompletedAt(),
                    sourceKind,
                    sourceFilename,
                    sourceMimeType,
                    sourceSizeBytes);
        }
    }

    /**
     * 文档响应 DTO。
     */
    public record KnowledgeDocumentResponse(
            String id,
            String knowledgeBaseId,
            String title,
            String activeVersionId,
            String pendingVersionId,
            Instant createdAt,
            Instant updatedAt,
            KnowledgeVersionResponse latestVersion) {

        public static KnowledgeDocumentResponse fromEntity(
                KnowledgeDocumentEntity e, KnowledgeDocumentVersionEntity latestVersion) {
            return fromEntity(e, latestVersion != null ? KnowledgeVersionResponse.fromEntity(latestVersion) : null);
        }

        public static KnowledgeDocumentResponse fromEntity(
                KnowledgeDocumentEntity e, KnowledgeVersionResponse latestVersion) {
            return new KnowledgeDocumentResponse(
                    e.getId(),
                    e.getKnowledgeBaseId(),
                    e.getTitle(),
                    e.getActiveVersionId(),
                    e.getPendingVersionId(),
                    e.getCreatedAt(),
                    e.getUpdatedAt(),
                    latestVersion);
        }
    }

    /**
     * 文档分页列表响应。
     */
    public record KnowledgeDocumentListResponse(
            List<KnowledgeDocumentResponse> items, int page, int pageSize, long total) {
    }

    /**
     * 文档版本分片响应 DTO。
     */
    public record KnowledgeVersionChunkResponse(
            String id, int ordinal, String content, ChunkLocator locator) {
    }

    /**
     * 文档版本分片分页列表响应 DTO。
     */
    public record KnowledgeVersionChunkListResponse(
            List<KnowledgeVersionChunkResponse> items, int page, int pageSize, long total) {
    }

    /**
     * 文档异步导入受理响应（202 Accepted）。
     */
    public record KnowledgeImportResponse(
            String documentId, String versionId, DocumentState status, String statusUrl) {
    }

    /**
     * 知识库检索请求。
     */
    public record KnowledgeSearchRequest(
            @NotBlank @Size(min = 1, max = 4000) String query,
            @Min(1) @Max(20) Integer limit) {

        public int resolvedLimit() {
            return limit != null ? limit : 8;
        }
    }

    /**
     * 知识库检索命中响应 DTO。
     */
    public record KnowledgeSearchHit(
            String chunkId,
            List<String> chunkIds,
            String documentId,
            String versionId,
            String title,
            String text,
            List<ChunkLocator> locators,
            List<String> channels) {

        public static KnowledgeSearchHit fromDomain(SearchHit hit) {
            List<String> ids = hit.chunkIds() != null && !hit.chunkIds().isEmpty()
                    ? hit.chunkIds()
                    : List.of(hit.chunkId());
            List<ChunkLocator> locators = hit.locators() == null ? List.of() : List.copyOf(hit.locators());
            return new KnowledgeSearchHit(
                    hit.chunkId(),
                    ids,
                    hit.documentId(),
                    hit.versionId(),
                    hit.title(),
                    hit.text(),
                    locators,
                    hit.channels() != null ? hit.channels() : List.of());
        }
    }

    /**
     * 知识库检索响应 DTO。
     */
    public record KnowledgeSearchResponse(
            List<KnowledgeSearchHit> hits, List<String> channels, List<String> degradedReasons) {
    }
}
