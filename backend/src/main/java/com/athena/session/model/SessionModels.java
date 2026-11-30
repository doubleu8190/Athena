package com.athena.session.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import com.athena.session.entity.SessionEntity;

/**
 * 会话管理 HTTP DTO 模型。
 */
public final class SessionModels {

    private SessionModels() {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record SessionCreateRequest(String title, String projectId) {}

    /**
     * 修改标题或项目绑定请求：通过 setter 追踪显式传入字段，显式 null 表示清空标题或解绑项目。
     */
    @JsonIgnoreProperties(ignoreUnknown = false)
    public static final class SessionUpdateRequest {

        private String title;
        private String projectId;

        @JsonIgnore
        private final Set<String> suppliedFields = new HashSet<>();

        public String getTitle() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
            this.suppliedFields.add("title");
        }

        public String getProjectId() {
            return projectId;
        }

        public void setProjectId(String projectId) {
            this.projectId = projectId;
            this.suppliedFields.add("project_id");
        }

        public boolean hasField(String fieldName) {
            return suppliedFields.contains(fieldName);
        }

        public boolean hasAnyField() {
            return !suppliedFields.isEmpty();
        }
    }

    public record SessionResponse(
            String id, String title, String projectId, Instant createdAt, Instant updatedAt) {

        public static SessionResponse fromEntity(SessionEntity entity) {
            return new SessionResponse(
                    entity.getId(),
                    entity.getTitle(),
                    entity.getProjectId(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt());
        }
    }

    public record SessionListResponse(
            List<SessionResponse> items, long total, int page, int pageSize) {}
}
