package com.athena.project.model;

import com.athena.project.entity.ProjectEntity;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
     * 局部更新项目请求：使用 Optional 表达三态语义（未传为 null，显式 null 为 Optional.empty()，非空值为 Optional.of(v)）。
     */
    @JsonDeserialize(using = ProjectUpdateRequestDeserializer.class)
    public record ProjectUpdateRequest(
            Optional<String> name,
            Optional<String> description,
            Optional<String> instructions,
            Optional<List<String>> defaultSkillIds) {

        public boolean hasAnyField() {
            return name != null
                    || description != null
                    || instructions != null
                    || defaultSkillIds != null;
        }
    }

    static final class ProjectUpdateRequestDeserializer extends StdDeserializer<ProjectUpdateRequest> {

        private static final List<Object> KNOWN_FIELDS =
                List.of("name", "description", "instructions", "default_skill_ids");

        ProjectUpdateRequestDeserializer() {
            super(ProjectUpdateRequest.class);
        }

        @Override
        public ProjectUpdateRequest deserialize(JsonParser p, DeserializationContext ctxt)
                throws IOException {
            JsonNode root = p.readValueAsTree();
            if (root == null || !root.isObject()) {
                return (ProjectUpdateRequest) ctxt.handleUnexpectedToken(ProjectUpdateRequest.class, p);
            }
            Optional<String> name = null;
            Optional<String> description = null;
            Optional<String> instructions = null;
            Optional<List<String>> defaultSkillIds = null;
            JavaType stringListType =
                    ctxt.getTypeFactory().constructCollectionType(List.class, String.class);
            Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                switch (key) {
                    case "name" -> name = readOptionalString(val, ctxt);
                    case "description" -> description = readOptionalString(val, ctxt);
                    case "instructions" -> instructions = readOptionalString(val, ctxt);
                    case "default_skill_ids" -> defaultSkillIds =
                            val == null || val.isNull()
                                    ? Optional.empty()
                                    : Optional.of(ctxt.readTreeAsValue(val, stringListType));
                    default -> throw UnrecognizedPropertyException.from(
                            p, ProjectUpdateRequest.class, key, KNOWN_FIELDS);
                }
            }
            return new ProjectUpdateRequest(name, description, instructions, defaultSkillIds);
        }

        private static Optional<String> readOptionalString(
                JsonNode node, DeserializationContext ctxt) throws IOException {
            if (node == null || node.isNull()) {
                return Optional.empty();
            }
            return Optional.of(ctxt.readTreeAsValue(node, String.class));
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
