package com.athena.skill.model;

import com.athena.common.BuiltinToolIds;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.VisibilityScope;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillDependencyCheckStatus;
import com.athena.skill.enums.SkillExecutionStatus;
import com.athena.skill.enums.SkillFormat;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Skill 模块领域常量、内部模型与 HTTP 请求/响应 DTO 集合。
 */
public final class SkillModels {

        private SkillModels() {
        }

        public static final long MAX_PACKAGE_ZIP_BYTES = 25L * 1024 * 1024;
        public static final long MAX_PACKAGE_UNCOMPRESSED_BYTES = 100L * 1024 * 1024;
        public static final long MAX_PACKAGE_FILE_BYTES = 25L * 1024 * 1024;
        public static final int MAX_PACKAGE_FILES = 500;
        public static final int MAX_GUIDE_CHARACTERS = 100_000;
        public static final int MAX_SKILL_NAME_CHARACTERS = 120;
        public static final int MAX_SKILL_DESCRIPTION_CHARACTERS = 1_000;
        public static final int MAX_SKILL_STARTER_PROMPT_CHARACTERS = 500;
        public static final int MAX_VERSION_LABEL_CHARACTERS = 64;
        public static final long MAX_PERSONAL_MARKDOWN_BYTES = 1024L * 1024;

        public static final String SKILL_LOAD_TOOL_ID = BuiltinToolIds.SKILL_LOAD_TOOL_ID;
        public static final String SKILL_READ_RESOURCE_TOOL_ID = BuiltinToolIds.SKILL_READ_RESOURCE_TOOL_ID;
        public static final String SKILL_EXECUTE_TOOL_ID = BuiltinToolIds.SKILL_EXECUTE_TOOL_ID;

        public static final String SCOPE_COMPANY = "company";
        public static final String SCOPE_DEPARTMENT = "department";
        public static final String SCOPE_PERSONAL = "personal";

        public static final String FORMAT_MARKDOWN = "markdown";
        public static final String FORMAT_PACKAGE = "package";

        // ---------------- 内部不可变领域模型 ----------------

        public record SkillDraft(String name, String description, String guide, String slug) {
        }

        public record SkillScriptDefinition(
                        String path, String label, String purpose, Map<String, Object> parameters) {
        }

        public record PackageResource(String path, long sizeBytes, String sha256, boolean text) {
        }

        public record ValidatedSkillPackage(
                        String slug,
                        String name,
                        String description,
                        String guide,
                        List<String> dependencies,
                        List<SkillScriptDefinition> scripts,
                        List<PackageResource> files,
                        SkillManifest manifest,
                        String packageSha256,
                        long zipSizeBytes,
                        long uncompressedSizeBytes) {
        }

        // ---------------- HTTP DTO ----------------

        public record VisibilityGrantDto(
                        String id,
                        GrantTargetType targetType,
                        String targetId,
                        boolean includeSubdepartments,
                        Instant createdAt) {

                public static VisibilityGrantDto fromDomain(VisibilityGrant grant) {
                        return new VisibilityGrantDto(
                                        grant.id(),
                                        grant.targetType(),
                                        grant.targetId(),
                                        grant.includeSubdepartments(),
                                        grant.createdAt());
                }
        }

        public record VisibilityGrantRequestDto(
                        @NotNull GrantTargetType targetType,
                        @NotBlank String targetId,
                        Boolean includeSubdepartments) {

                public VisibilityGrantInput toDomain() {
                        return new VisibilityGrantInput(
                                        targetType,
                                        targetId,
                                        Boolean.TRUE.equals(includeSubdepartments));
                }
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
        public record SkillDependencyItemResponse(
                        String requirement,
                        String packageName,
                        boolean satisfied,
                        String installedVersion,
                        String detailCode,
                        boolean markerApplies) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
        public record SkillDependencyCheckResponse(
                        SkillDependencyCheckStatus status,
                        String pythonVersion,
                        String pythonImplementation,
                        Instant checkedAt,
                        List<SkillDependencyItemResponse> items) {

                public SkillDependencyCheckResponse {
                        status = status != null ? status : SkillDependencyCheckStatus.SATISFIED;
                        pythonVersion = (pythonVersion == null || pythonVersion.isBlank()) ? "unknown" : pythonVersion;
                        pythonImplementation = (pythonImplementation == null || pythonImplementation.isBlank())
                                        ? "CPython"
                                        : pythonImplementation;
                        checkedAt = checkedAt != null ? checkedAt : Instant.now();
                        items = items != null ? List.copyOf(items) : List.of();
                }

                public static SkillDependencyCheckResponse defaultSatisfied(Instant now) {
                        return new SkillDependencyCheckResponse(
                                        SkillDependencyCheckStatus.SATISFIED,
                                        "3.12",
                                        "CPython",
                                        now != null ? now : Instant.now(),
                                        List.of());
                }
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
        public record SkillPackageResourceResponse(
                        String path, long sizeBytes, String sha256, boolean text) {

                public SkillPackageResourceResponse {
                        path = path != null ? path : "";
                        sha256 = sha256 != null ? sha256 : "";
                }
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
        public record SkillScriptResponse(
                        String path, String label, String purpose, Map<String, Object> parameters) {

                public SkillScriptResponse {
                        path = path != null ? path : "";
                        label = label != null ? label : "";
                        purpose = purpose != null ? purpose : "";
                        parameters = parameters != null
                                        ? Collections.unmodifiableMap(new LinkedHashMap<>(parameters))
                                        : Map.of();
                }
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
        public record SkillManifest(
                        int version,
                        String slug,
                        String name,
                        String description,
                        List<String> dependencies,
                        String guide,
                        List<SkillScriptResponse> scripts,
                        List<SkillPackageResourceResponse> files) {

                public SkillManifest {
                        version = version > 0 ? version : 1;
                        slug = slug != null ? slug : "";
                        name = name != null ? name : "";
                        description = description != null ? description : "";
                        dependencies = dependencies != null ? List.copyOf(dependencies) : List.of();
                        guide = guide != null ? guide : "";
                        scripts = scripts != null ? List.copyOf(scripts) : List.of();
                        files = files != null ? List.copyOf(files) : List.of();
                }

                public static SkillManifest empty() {
                        return new SkillManifest(1, "", "", "", List.of(), "", List.of(), List.of());
                }
        }

        public record SkillVersionResponse(
                        String id,
                        String skillId,
                        int ordinal,
                        String label,
                        String slug,
                        String name,
                        String description,
                        String guide,
                        List<String> dependencies,
                        SkillDependencyCheckResponse dependencyCheck,
                        List<SkillScriptResponse> scripts,
                        List<SkillPackageResourceResponse> files,
                        String packageSha256,
                        Instant createdAt) {

                public static SkillVersionResponse fromEntity(SkillVersionEntity entity) {
                        SkillManifest manifest = entity.getManifest() != null ? entity.getManifest()
                                        : SkillManifest.empty();
                        List<String> dependencies = entity.getDependencyRequirements() != null
                                        ? entity.getDependencyRequirements()
                                        : List.of();
                        return new SkillVersionResponse(
                                        entity.getId(),
                                        entity.getSkillId(),
                                        entity.getOrdinal() != null ? entity.getOrdinal() : 1,
                                        entity.getLabel(),
                                        manifest.slug(),
                                        manifest.name(),
                                        manifest.description(),
                                        entity.getGuide(),
                                        dependencies,
                                        entity.getDependencyCheck(),
                                        manifest.scripts(),
                                        manifest.files(),
                                        entity.getPackageSha256(),
                                        entity.getCreatedAt());
                }
        }

        public record SkillSummaryResponse(
                        String id,
                        String slug,
                        VisibilityScope visibilityScope,
                        String name,
                        String description,
                        String currentVersionId,
                        String currentVersionLabel,
                        boolean enabled,
                        boolean scriptRequiresApproval,
                        int version,
                        Instant updatedAt,
                        SkillDependencyCheckResponse dependencyCheck,
                        String ownerDepartmentId,
                        List<VisibilityGrantDto> visibilityGrants,
                        SkillFormat format,
                        boolean hasScripts,
                        boolean featured,
                        String starterPrompt) {

                public static SkillSummaryResponse from(
                                SkillEntity skill,
                                SkillVersionEntity currentVersion,
                                List<VisibilityGrant> grants) {
                        SkillManifest manifest = currentVersion != null && currentVersion.getManifest() != null
                                        ? currentVersion.getManifest()
                                        : SkillManifest.empty();
                        String name = !manifest.name().isEmpty() ? manifest.name() : skill.getSlug();
                        return new SkillSummaryResponse(
                                        skill.getId(),
                                        skill.getSlug(),
                                        skill.getVisibilityScope(),
                                        name,
                                        manifest.description(),
                                        skill.getCurrentVersionId(),
                                        currentVersion != null ? currentVersion.getLabel() : null,
                                        Boolean.TRUE.equals(skill.getEnabled()),
                                        Boolean.TRUE.equals(skill.getScriptRequiresApproval()),
                                        skill.getVersion() != null ? skill.getVersion() : 1,
                                        skill.getUpdatedAt(),
                                        currentVersion != null ? currentVersion.getDependencyCheck() : null,
                                        skill.getOwnerDepartmentId(),
                                        grants != null
                                                        ? grants.stream().map(VisibilityGrantDto::fromDomain).toList()
                                                        : List.of(),
                                        skill.getFormat(),
                                        !manifest.scripts().isEmpty(),
                                        Boolean.TRUE.equals(skill.getFeatured()),
                                        skill.getStarterPrompt());
                }
        }

        public record SkillAdminDetailsResponse(
                        String id,
                        String slug,
                        VisibilityScope visibilityScope,
                        String name,
                        String description,
                        String currentVersionId,
                        String currentVersionLabel,
                        boolean enabled,
                        boolean scriptRequiresApproval,
                        int version,
                        Instant updatedAt,
                        SkillDependencyCheckResponse dependencyCheck,
                        String ownerDepartmentId,
                        List<VisibilityGrantDto> visibilityGrants,
                        SkillFormat format,
                        boolean hasScripts,
                        boolean featured,
                        String starterPrompt,
                        List<SkillVersionResponse> versions) {

                public static SkillAdminDetailsResponse from(
                                SkillEntity skill,
                                SkillVersionEntity currentVersion,
                                List<VisibilityGrant> grants,
                                List<SkillVersionEntity> versions) {
                        SkillSummaryResponse summary = SkillSummaryResponse.from(skill, currentVersion, grants);
                        return new SkillAdminDetailsResponse(
                                        summary.id(),
                                        summary.slug(),
                                        summary.visibilityScope(),
                                        summary.name(),
                                        summary.description(),
                                        summary.currentVersionId(),
                                        summary.currentVersionLabel(),
                                        summary.enabled(),
                                        summary.scriptRequiresApproval(),
                                        summary.version(),
                                        summary.updatedAt(),
                                        summary.dependencyCheck(),
                                        summary.ownerDepartmentId(),
                                        summary.visibilityGrants(),
                                        summary.format(),
                                        summary.hasScripts(),
                                        summary.featured(),
                                        summary.starterPrompt(),
                                        versions.stream().map(SkillVersionResponse::fromEntity).toList());
                }
        }

        public record SkillListResponse(List<SkillSummaryResponse> items) {
        }

        public record SkillVersionListResponse(
                        List<SkillVersionResponse> items, long total, int page, int pageSize) {
        }

        public record SkillMarkdownParseResponse(String name, String description, String guide) {
        }

        @JsonDeserialize(using = SkillConfigurationRequestDeserializer.class)
        public record SkillConfigurationRequest(
                        @NotNull @Min(1) Integer expectedVersion,
                        @NotBlank @Size(max = 128) String currentVersionId,
                        @NotNull Boolean enabled,
                        @NotNull Boolean scriptRequiresApproval,
                        List<VisibilityGrantRequestDto> visibilityGrants,
                        Boolean featured,
                        String starterPrompt,
                        boolean starterPromptPresent) {

                public SkillConfigurationRequest(
                                Integer expectedVersion,
                                String currentVersionId,
                                Boolean enabled,
                                Boolean scriptRequiresApproval,
                                List<VisibilityGrantRequestDto> visibilityGrants,
                                Boolean featured,
                                String starterPrompt) {
                        this(
                                        expectedVersion,
                                        currentVersionId,
                                        enabled,
                                        scriptRequiresApproval,
                                        visibilityGrants,
                                        featured,
                                        starterPrompt,
                                        starterPrompt != null);
                }
        }

        static final class SkillConfigurationRequestDeserializer
                        extends StdDeserializer<SkillConfigurationRequest> {

                SkillConfigurationRequestDeserializer() {
                        super(SkillConfigurationRequest.class);
                }

                @Override
                public SkillConfigurationRequest deserialize(
                                JsonParser p, DeserializationContext ctxt) throws IOException {
                        JsonNode node = p.getCodec().readTree(p);
                        if (node == null || !node.isObject()) {
                                return (SkillConfigurationRequest) ctxt.handleUnexpectedToken(
                                                SkillConfigurationRequest.class, p);
                        }
                        ObjectMapper mapper = (ObjectMapper) p.getCodec();
                        Integer expectedVersion = readNullable(node, "expected_version", mapper, Integer.class);
                        String currentVersionId = readNullable(node, "current_version_id", mapper, String.class);
                        Boolean enabled = readNullable(node, "enabled", mapper, Boolean.class);
                        Boolean scriptRequiresApproval = readNullable(node, "script_requires_approval", mapper,
                                        Boolean.class);
                        List<VisibilityGrantRequestDto> visibilityGrants = null;
                        if (node.has("visibility_grants") && !node.get("visibility_grants").isNull()) {
                                visibilityGrants = mapper
                                                .readerFor(new TypeReference<List<VisibilityGrantRequestDto>>() {
                                                })
                                                .readValue(node.get("visibility_grants"));
                        }
                        Boolean featured = readNullable(node, "featured", mapper, Boolean.class);
                        boolean starterPromptPresent = node.has("starter_prompt");
                        String starterPrompt = starterPromptPresent
                                        ? readNullable(node, "starter_prompt", mapper, String.class)
                                        : null;
                        return new SkillConfigurationRequest(
                                        expectedVersion,
                                        currentVersionId,
                                        enabled,
                                        scriptRequiresApproval,
                                        visibilityGrants,
                                        featured,
                                        starterPrompt,
                                        starterPromptPresent);
                }

                private static <T> T readNullable(
                                JsonNode root, String field, ObjectMapper mapper, Class<T> type)
                                throws JsonProcessingException {
                        if (!root.has(field) || root.get(field).isNull()) {
                                return null;
                        }
                        return mapper.treeToValue(root.get(field), type);
                }
        }

        public record AdminSkillMarkdownCreateRequest(
                        @NotNull String name,
                        @NotNull String description,
                        @NotNull String guide,
                        VisibilityScope visibilityScope,
                        String ownerDepartmentId,
                        List<VisibilityGrantRequestDto> visibilityGrants,
                        String slug,
                        Boolean enabled,
                        Boolean featured,
                        String starterPrompt) {
        }

        public record AdminSkillMarkdownVersionRequest(
                        @NotNull String name,
                        @NotNull String description,
                        @NotNull String guide,
                        @NotNull @Min(1) Integer expectedVersion,
                        String label,
                        Boolean activate) {
        }

        public record SkillPersonalCreateRequest(
                        @NotNull String name, @NotNull String description, @NotNull String guide) {
        }

        public record SkillPersonalVersionRequest(
                        @NotNull String name,
                        @NotNull String description,
                        @NotNull String guide,
                        @NotNull @Min(1) Integer expectedVersion) {
        }

        public record SkillPersonalToggleRequest(
                        @NotNull Boolean enabled, @NotNull @Min(1) Integer expectedVersion) {
        }

        public record SkillExecutionResponse(
                        String id,
                        String runId,
                        String sessionId,
                        String callId,
                        String skillId,
                        String skillVersionId,
                        String scriptPath,
                        List<String> inputFileIds,
                        String pythonVersion,
                        SkillDependencyCheckResponse dependencyCheck,
                        SkillExecutionStatus status,
                        boolean logAvailable,
                        boolean logTruncated,
                        String logErrorCode,
                        String errorCode,
                        String cleanupErrorCode,
                        List<SavedArtifactInfo> resultArtifacts,
                        Instant createdAt,
                        Instant finishedAt) {

                public static SkillExecutionResponse fromEntity(SkillExecutionEntity e) {
                        return new SkillExecutionResponse(
                                        e.getId(),
                                        e.getRunId(),
                                        e.getSessionId(),
                                        e.getToolCallId(),
                                        e.getSkillId(),
                                        e.getSkillVersionId(),
                                        e.getScriptPath(),
                                        e.getInputFileIds() != null ? e.getInputFileIds() : List.of(),
                                        e.getPythonVersion(),
                                        e.getDependencyCheck(),
                                        e.getStatus(),
                                        e.getLogObjectKey() != null && !e.getLogObjectKey().isBlank(),
                                        Boolean.TRUE.equals(e.getLogTruncated()),
                                        e.getLogErrorCode(),
                                        e.getErrorCode(),
                                        e.getCleanupErrorCode(),
                                        e.getResultArtifacts() != null ? e.getResultArtifacts() : List.of(),
                                        e.getCreatedAt(),
                                        e.getFinishedAt());
                }
        }

}
