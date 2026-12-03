package com.athena.knowledge.model;

import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.model.GrantTargetType;
import com.athena.access.model.VisibilityScope;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.JsonValue;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;

/**
 * 知识库领域模型与 HTTP 请求/响应 DTO 集合。
 */
public final class KnowledgeModels {

    private KnowledgeModels() {}

    public static final int MAX_PROJECT_KNOWLEDGE_BASES = 20;
    public static final int MAX_ORIGINAL_BYTES = 20 * 1024 * 1024;
    public static final int MAX_TEXT_LENGTH = 1_000_000;
    public static final int MAX_PAGE_SIZE = 100;
    public static final int DEFAULT_CONTEXT_BUDGET = 4000;
    public static final double DEFAULT_SEMANTIC_MIN_SCORE = 0.35;

    /**
     * 文档版本处理状态枚举。
     */
    public enum DocumentState {
        QUEUED("queued"),
        PROCESSING("processing"),
        READY("ready"),
        FAILED("failed");

        private final String value;

        DocumentState(String value) {
            this.value = value;
        }

        @JsonValue
        public String value() {
            return value;
        }

        public static DocumentState fromValue(String raw) {
            for (DocumentState s : values()) {
                if (s.value.equals(raw)) {
                    return s;
                }
            }
            return QUEUED;
        }
    }

    /**
     * 知识片段在原始资料中的定位信息。
     */
    public record ChunkLocator(
            String kind,
            Integer page,
            Integer startLine,
            Integer endLine,
            String heading,
            String sheet,
            String cellRange,
            Integer slide,
            String shape,
            String mediaId) {

        public ChunkLocator(String kind) {
            this(kind, null, null, null, null, null, null, null, null, null);
        }

        public static ChunkLocator textLine(int startLine, int endLine) {
            return new ChunkLocator("text", null, startLine, endLine, null, null, null, null, null, null);
        }

        public static ChunkLocator markdown(int startLine, int endLine, String heading) {
            return new ChunkLocator("markdown", null, startLine, endLine, heading, null, null, null, null, null);
        }

        public static ChunkLocator pdfPage(int page) {
            return new ChunkLocator("pdf", page, null, null, null, null, null, null, null, null);
        }

        public static ChunkLocator officeSheet(String sheet, String cellRange) {
            return new ChunkLocator("xlsx", null, null, null, null, sheet, cellRange, null, null, null);
        }

        public static ChunkLocator pptSlide(int slide, String shape) {
            return new ChunkLocator("pptx", null, null, null, null, null, null, slide, shape, null);
        }

        public static ChunkLocator ocr(Integer page, String mediaId) {
            return new ChunkLocator("ocr", page, null, null, null, null, null, null, null, mediaId);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("kind", kind);
            map.put("page", page);
            map.put("start_line", startLine);
            map.put("end_line", endLine);
            map.put("heading", heading);
            map.put("sheet", sheet);
            map.put("cell_range", cellRange);
            map.put("slide", slide);
            map.put("shape", shape);
            map.put("media_id", mediaId);
            return map;
        }

        public static ChunkLocator fromMap(Map<String, Object> map) {
            if (map == null || map.isEmpty()) {
                return new ChunkLocator("text");
            }
            return new ChunkLocator(
                    strVal(map.get("kind"), "text"),
                    intVal(map.get("page")),
                    intVal(map.get("start_line")),
                    intVal(map.get("end_line")),
                    strVal(map.get("heading"), null),
                    strVal(map.get("sheet"), null),
                    strVal(map.get("cell_range"), null),
                    intVal(map.get("slide")),
                    strVal(map.get("shape"), null),
                    strVal(map.get("media_id"), null));
        }

        private static String strVal(Object raw, String fallback) {
            return raw instanceof String s ? s : fallback;
        }

        private static Integer intVal(Object raw) {
            return raw instanceof Number n ? n.intValue() : null;
        }
    }

    /**
     * 解析器输出的有序文本块。
     */
    public record TextBlock(String text, ChunkLocator locator, String kind) {
        public TextBlock(String text, ChunkLocator locator) {
            this(text, locator, "text");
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
            List<SearchHit> hits, List<String> channels, List<String> degradedReasons) {}

    /**
     * 可见性授权请求项。
     */
    public record VisibilityGrantRequest(
            @NotBlank String targetType,
            @NotBlank @Size(min = 1, max = 64) String targetId,
            Boolean includeSubdepartments) {

        public VisibilityGrantInput toInput() {
            return new VisibilityGrantInput(
                    GrantTargetType.fromValue(targetType),
                    targetId,
                    Boolean.TRUE.equals(includeSubdepartments));
        }
    }

    /**
     * 可见性授权响应项。
     */
    public record VisibilityGrantResponse(
            String id,
            String targetType,
            String targetId,
            boolean includeSubdepartments,
            Instant createdAt) {

        public static VisibilityGrantResponse fromDomain(VisibilityGrant g) {
            return new VisibilityGrantResponse(
                    g.id(),
                    g.targetType().value(),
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
            String visibilityScope,
            @Size(min = 1, max = 64) String ownerDepartmentId,
            @Valid List<VisibilityGrantRequest> visibilityGrants) {

        public VisibilityScope resolvedScope() {
            if (visibilityScope == null || visibilityScope.isBlank()) {
                return VisibilityScope.PERSONAL;
            }
            return VisibilityScope.fromValue(visibilityScope);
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

        private String visibilityScope;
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

        public String getVisibilityScope() {
            return visibilityScope;
        }

        @JsonSetter("visibility_scope")
        public void setVisibilityScope(String visibilityScope) {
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
            String visibilityScope,
            String ownerDepartmentId,
            List<VisibilityGrantResponse> visibilityGrants,
            Instant createdAt,
            Instant updatedAt) {

        public static KnowledgeBaseResponse fromEntity(
                KnowledgeBaseEntity entity, List<VisibilityGrant> grants) {
            List<VisibilityGrantResponse> grantList =
                    grants == null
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
                    entity.getUpdatedAt());
        }
    }

    /**
     * 知识库分页列表响应。
     */
    public record KnowledgeBaseListResponse(
            List<KnowledgeBaseResponse> items, int page, int pageSize) {}

    /**
     * 文本文档导入/替换请求。
     */
    public record KnowledgeTextRequest(
            @NotBlank @Size(min = 1, max = 255) String title,
            @NotBlank @Size(min = 1, max = MAX_TEXT_LENGTH) String text) {}

    /**
     * 文档标题更新请求。
     */
    public record KnowledgeDocumentPatchRequest(
            @NotBlank @Size(min = 1, max = 255) String title) {}

    /**
     * 文档版本响应 DTO。
     */
    public record KnowledgeVersionResponse(
            String id,
            String documentId,
            DocumentState state,
            String errorCode,
            List<String> warnings,
            int chunkCount,
            Instant createdAt,
            Instant completedAt) {

        public static KnowledgeVersionResponse fromEntity(KnowledgeDocumentVersionEntity e) {
            return new KnowledgeVersionResponse(
                    e.getId(),
                    e.getDocumentId(),
                    DocumentState.fromValue(e.getState()),
                    e.getErrorCode(),
                    e.getWarnings() != null ? e.getWarnings() : List.of(),
                    e.getChunkCount() != null ? e.getChunkCount() : 0,
                    e.getCreatedAt(),
                    e.getCompletedAt());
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
            return new KnowledgeDocumentResponse(
                    e.getId(),
                    e.getKnowledgeBaseId(),
                    e.getTitle(),
                    e.getActiveVersionId(),
                    e.getPendingVersionId(),
                    e.getCreatedAt(),
                    e.getUpdatedAt(),
                    latestVersion != null
                            ? KnowledgeVersionResponse.fromEntity(latestVersion)
                            : null);
        }
    }

    /**
     * 文档分页列表响应。
     */
    public record KnowledgeDocumentListResponse(
            List<KnowledgeDocumentResponse> items, int page, int pageSize) {}

    /**
     * 文档异步导入受理响应（202 Accepted）。
     */
    public record KnowledgeImportResponse(
            String documentId, String versionId, DocumentState state, String statusUrl) {}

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
            List<Map<String, Object>> locators,
            List<String> channels) {

        public static KnowledgeSearchHit fromDomain(SearchHit hit) {
            List<String> ids =
                    hit.chunkIds() != null && !hit.chunkIds().isEmpty()
                            ? hit.chunkIds()
                            : List.of(hit.chunkId());
            List<Map<String, Object>> locatorMaps =
                    hit.locators() == null
                            ? List.of()
                            : hit.locators().stream().map(ChunkLocator::toMap).toList();
            return new KnowledgeSearchHit(
                    hit.chunkId(),
                    ids,
                    hit.documentId(),
                    hit.versionId(),
                    hit.title(),
                    hit.text(),
                    locatorMaps,
                    hit.channels() != null ? hit.channels() : List.of());
        }
    }

    /**
     * 知识库检索响应 DTO。
     */
    public record KnowledgeSearchResponse(
            List<KnowledgeSearchHit> hits, List<String> channels, List<String> degradedReasons) {}
}
