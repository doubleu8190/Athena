package com.athena.project.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import com.athena.project.entity.ProjectEntity;

/**
 * 项目管理 HTTP DTO 模型。
 */
public final class ProjectModels {

    private ProjectModels() {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record ProjectCreateRequest(
            @NotNull(message = "project_name_invalid") String name,
            String description,
            String instructions,
            List<String> defaultSkillIds) {}

    /**
     * 局部更新项目请求：通过 setter 追踪显式传入的字段集合，区分未传与显式传 null。
     */
    @JsonIgnoreProperties(ignoreUnknown = false)
    public static final class ProjectUpdateRequest {

        private String name;
        private String description;
        private String instructions;
        private List<String> defaultSkillIds;

        @JsonIgnore
        private final Set<String> suppliedFields = new HashSet<>();

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
            this.suppliedFields.add("name");
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
            this.suppliedFields.add("description");
        }

        public String getInstructions() {
            return instructions;
        }

        public void setInstructions(String instructions) {
            this.instructions = instructions;
            this.suppliedFields.add("instructions");
        }

        public List<String> getDefaultSkillIds() {
            return defaultSkillIds;
        }

        public void setDefaultSkillIds(List<String> defaultSkillIds) {
            this.defaultSkillIds = defaultSkillIds;
            this.suppliedFields.add("default_skill_ids");
        }

        public boolean hasField(String fieldName) {
            return suppliedFields.contains(fieldName);
        }

        public boolean hasAnyField() {
            return !suppliedFields.isEmpty();
        }
    }

    public record ProjectResponse(
            String id,
            String name,
            String description,
            String instructions,
            List<String> defaultSkillIds,
            Instant createdAt,
            Instant updatedAt) {

        public static ProjectResponse fromEntity(ProjectEntity entity) {
            return new ProjectResponse(
                    entity.getId(),
                    entity.getName(),
                    entity.getDescription(),
                    entity.getInstructions(),
                    entity.getDefaultSkillIds() != null ? entity.getDefaultSkillIds() : List.of(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt());
        }
    }

    public record ProjectListResponse(
            List<ProjectResponse> items, long total, int page, int pageSize) {}
}
