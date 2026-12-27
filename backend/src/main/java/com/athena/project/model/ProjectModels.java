package com.athena.project.model;

import com.athena.common.PatchField;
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
     * 局部更新项目请求：使用 PatchField 显式表达三态语义（Absent 未传 / Cleared 显式清空 / Present 赋值）。
     */
    @JsonDeserialize(using = ProjectUpdateRequestDeserializer.class)
    public record ProjectUpdateRequest(
            PatchField<String> name,
            PatchField<String> description,
            PatchField<String> instructions,
            PatchField<List<String>> defaultSkillIds) {

        public ProjectUpdateRequest {
            name = PatchField.normalize(name);
            description = PatchField.normalize(description);
            instructions = PatchField.normalize(instructions);
            defaultSkillIds = PatchField.normalize(defaultSkillIds);
        }

        public boolean hasAnyField() {
            return name.isSpecified()
                    || description.isSpecified()
                    || instructions.isSpecified()
                    || defaultSkillIds.isSpecified();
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
            PatchField<String> name = PatchField.absent();
            PatchField<String> description = PatchField.absent();
            PatchField<String> instructions = PatchField.absent();
            PatchField<List<String>> defaultSkillIds = PatchField.absent();
            JavaType stringListType =
                    ctxt.getTypeFactory().constructCollectionType(List.class, String.class);
            Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                switch (key) {
                    case "name" -> name = readPatchString(val, ctxt);
                    case "description" -> description = readPatchString(val, ctxt);
                    case "instructions" -> instructions = readPatchString(val, ctxt);
                    case "default_skill_ids" -> defaultSkillIds =
                            val == null || val.isNull()
                                    ? PatchField.cleared()
                                    : PatchField.of(ctxt.readTreeAsValue(val, stringListType));
                    default -> throw UnrecognizedPropertyException.from(
                            p, ProjectUpdateRequest.class, key, KNOWN_FIELDS);
                }
            }
            return new ProjectUpdateRequest(name, description, instructions, defaultSkillIds);
        }

        private static PatchField<String> readPatchString(
                JsonNode node, DeserializationContext ctxt) throws IOException {
            if (node == null || node.isNull()) {
                return PatchField.cleared();
            }
            return PatchField.of(ctxt.readTreeAsValue(node, String.class));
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
