package com.athena.session.model;

import com.athena.session.entity.SessionEntity;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.io.IOException;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.lang.Nullable;

/**
 * 会话管理 HTTP DTO 模型。
 */
public final class SessionModels {

    private SessionModels() {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record SessionCreateRequest(
            @Nullable String title,
            @Nullable String projectId,
            @Nullable String graphVersionId) {

        public SessionCreateRequest(@Nullable String title, @Nullable String projectId) {
            this(title, projectId, null);
        }
    }

    /**
     * 修改标题或项目绑定请求：使用 Optional 表达三态语义（未传为 null，显式 null 为 Optional.empty()，非空值为 Optional.of(v)）。
     */
    @JsonDeserialize(using = SessionUpdateRequestDeserializer.class)
    public record SessionUpdateRequest(Optional<String> title, Optional<String> projectId) {

        public boolean hasAnyField() {
            return title != null || projectId != null;
        }
    }

    static final class SessionUpdateRequestDeserializer extends StdDeserializer<SessionUpdateRequest> {

        private static final List<Object> KNOWN_FIELDS = List.of("title", "project_id");

        SessionUpdateRequestDeserializer() {
            super(SessionUpdateRequest.class);
        }

        @Override
        public SessionUpdateRequest deserialize(JsonParser p, DeserializationContext ctxt)
                throws IOException {
            JsonNode root = p.readValueAsTree();
            if (root == null || !root.isObject()) {
                return (SessionUpdateRequest) ctxt.handleUnexpectedToken(SessionUpdateRequest.class, p);
            }
            Optional<String> title = null;
            Optional<String> projectId = null;
            Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                if ("title".equals(key)) {
                    title = readOptionalString(val, ctxt);
                } else if ("project_id".equals(key)) {
                    projectId = readOptionalString(val, ctxt);
                } else {
                    throw UnrecognizedPropertyException.from(
                            p, SessionUpdateRequest.class, key, KNOWN_FIELDS);
                }
            }
            return new SessionUpdateRequest(title, projectId);
        }

        private static Optional<String> readOptionalString(
                JsonNode node, DeserializationContext ctxt) throws IOException {
            if (node == null || node.isNull()) {
                return Optional.empty();
            }
            return Optional.of(ctxt.readTreeAsValue(node, String.class));
        }
    }

    public record SessionWorkflowSummary(
            String graphId, String graphVersionId, String slug, String name) {}

    public record SessionResponse(
            String id,
            @Nullable String title,
            @Nullable String projectId,
            Instant createdAt,
            Instant updatedAt,
            @Nullable String threadId,
            @Nullable String activeBranchId,
            @Nullable SessionWorkflowSummary workflow) {

        public SessionResponse(
                String id,
                @Nullable String title,
                @Nullable String projectId,
                Instant createdAt,
                Instant updatedAt) {
            this(id, title, projectId, createdAt, updatedAt, null, null, null);
        }

        public SessionResponse(
                String id,
                @Nullable String title,
                @Nullable String projectId,
                Instant createdAt,
                Instant updatedAt,
                @Nullable String threadId,
                @Nullable String activeBranchId) {
            this(id, title, projectId, createdAt, updatedAt, threadId, activeBranchId, null);
        }

        public static SessionResponse fromEntity(SessionEntity entity) {
            return new SessionResponse(
                    entity.getId(),
                    entity.getTitle(),
                    entity.getProjectId(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt(),
                    null,
                    null,
                    null);
        }

        public static SessionResponse fromEntity(
                SessionEntity entity, @Nullable String threadId, @Nullable String activeBranchId) {
            return fromEntity(entity, threadId, activeBranchId, null);
        }

        public static SessionResponse fromEntity(
                SessionEntity entity,
                @Nullable String threadId,
                @Nullable String activeBranchId,
                @Nullable SessionWorkflowSummary workflow) {
            return new SessionResponse(
                    entity.getId(),
                    entity.getTitle(),
                    entity.getProjectId(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt(),
                    threadId,
                    activeBranchId,
                    workflow);
        }
    }

    public record SessionListResponse(
            List<SessionResponse> items, long total, int page, int pageSize) {}
}
