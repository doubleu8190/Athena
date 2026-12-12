package com.athena.skill.model;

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
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Skill 模块领域常量、内部模型与 HTTP 请求/响应 DTO 集合。
 */
public final class SkillModels {

    private SkillModels() {}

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

    public static final String SKILL_LOAD_TOOL_ID = "builtin_skill_load";
    public static final String SKILL_READ_RESOURCE_TOOL_ID = "builtin_skill_read_resource";
    public static final String SKILL_EXECUTE_TOOL_ID = "builtin_skill_execute";

    public static final String SCOPE_COMPANY = "company";
    public static final String SCOPE_DEPARTMENT = "department";
    public static final String SCOPE_PERSONAL = "personal";

    public static final String FORMAT_MARKDOWN = "markdown";
    public static final String FORMAT_PACKAGE = "package";

    // ---------------- 内部不可变领域模型 ----------------

    public record SkillDraft(String name, String description, String guide, String slug) {}

    public record SkillScriptDefinition(
            String path, String label, String purpose, Map<String, Object> parameters) {}

    public record PackageResource(String path, long sizeBytes, String sha256, boolean text) {}

    public record ValidatedSkillPackage(
            String slug,
            String name,
            String description,
            String guide,
            List<String> dependencies,
            List<SkillScriptDefinition> scripts,
            List<PackageResource> files,
            Map<String, Object> manifestMap,
            String packageSha256,
            long zipSizeBytes,
            long uncompressedSizeBytes) {}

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
            boolean markerApplies) {}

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
            pythonImplementation =
                    (pythonImplementation == null || pythonImplementation.isBlank())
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

    public record SkillPackageResourceResponse(
            String path, long sizeBytes, String sha256, boolean text) {}

    public record SkillScriptResponse(
            String path, String label, String purpose, Map<String, Object> parameters) {}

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
            Map<String, Object> manifest =
                    entity.getManifest() != null ? entity.getManifest() : Map.of();
            String slug = asString(manifest.get("slug"), "");
            String name = asString(manifest.get("name"), "");
            String description = asString(manifest.get("description"), "");
            List<String> dependencies =
                    entity.getDependencyRequirements() != null
                            ? entity.getDependencyRequirements()
                            : List.of();
            List<SkillScriptResponse> scripts = extractScripts(manifest);
            List<SkillPackageResourceResponse> files = extractFiles(manifest);
            return new SkillVersionResponse(
                    entity.getId(),
                    entity.getSkillId(),
                    entity.getOrdinal() != null ? entity.getOrdinal() : 1,
                    entity.getLabel(),
                    slug,
                    name,
                    description,
                    entity.getGuide(),
                    dependencies,
                    entity.getDependencyCheck(),
                    scripts,
                    files,
                    entity.getPackageSha256(),
                    entity.getCreatedAt());
        }
    }

    public record SkillSummaryResponse(
            String id,
            String slug,
            VisibilityScope scope,
            String name,
            String description,
            String currentVersionId,
            String currentVersionLabel,
            boolean enabled,
            boolean scriptRequiresApproval,
            int revision,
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
            Map<String, Object> manifest =
                    currentVersion != null && currentVersion.getManifest() != null
                            ? currentVersion.getManifest()
                            : Map.of();
            String name = asString(manifest.get("name"), skill.getSlug());
            String description = asString(manifest.get("description"), "");
            List<SkillScriptResponse> scripts = extractScripts(manifest);
            return new SkillSummaryResponse(
                    skill.getId(),
                    skill.getSlug(),
                    skill.getScope(),
                    name,
                    description,
                    skill.getCurrentVersionId(),
                    currentVersion != null ? currentVersion.getLabel() : null,
                    Boolean.TRUE.equals(skill.getEnabled()),
                    Boolean.TRUE.equals(skill.getScriptRequiresApproval()),
                    skill.getRevision() != null ? skill.getRevision() : 1,
                    skill.getUpdatedAt(),
                    currentVersion != null ? currentVersion.getDependencyCheck() : null,
                    skill.getOwnerDepartmentId(),
                    grants != null
                            ? grants.stream().map(VisibilityGrantDto::fromDomain).toList()
                            : List.of(),
                    skill.getFormat(),
                    !scripts.isEmpty(),
                    Boolean.TRUE.equals(skill.getFeatured()),
                    skill.getStarterPrompt());
        }
    }

    public record SkillAdminDetailsResponse(
            String id,
            String slug,
            VisibilityScope scope,
            String name,
            String description,
            String currentVersionId,
            String currentVersionLabel,
            boolean enabled,
            boolean scriptRequiresApproval,
            int revision,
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
                    summary.scope(),
                    summary.name(),
                    summary.description(),
                    summary.currentVersionId(),
                    summary.currentVersionLabel(),
                    summary.enabled(),
                    summary.scriptRequiresApproval(),
                    summary.revision(),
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

    public record SkillListResponse(List<SkillSummaryResponse> items) {}

    public record SkillVersionListResponse(
            List<SkillVersionResponse> items, long total, int page, int pageSize) {}

    public record SkillMarkdownParseResponse(String name, String description, String guide) {}

    public record SkillConfigurationRequest(
            @NotNull @Min(1) Integer expectedRevision,
            @NotBlank @Size(max = 128) String currentVersionId,
            @NotNull Boolean enabled,
            @NotNull Boolean scriptRequiresApproval,
            List<VisibilityGrantRequestDto> visibilityGrants,
            Boolean featured,
            String starterPrompt) {}

    public record AdminSkillMarkdownCreateRequest(
            @NotNull String name,
            @NotNull String description,
            @NotNull String guide,
            VisibilityScope scope,
            String ownerDepartmentId,
            List<VisibilityGrantRequestDto> visibilityGrants,
            String slug,
            Boolean enabled,
            Boolean featured,
            String starterPrompt) {}

    public record AdminSkillMarkdownVersionRequest(
            @NotNull String name,
            @NotNull String description,
            @NotNull String guide,
            @NotNull @Min(1) Integer expectedRevision,
            String label,
            Boolean activate) {}

    public record SkillPersonalCreateRequest(
            @NotNull String name, @NotNull String description, @NotNull String guide) {}

    public record SkillPersonalVersionRequest(
            @NotNull String name,
            @NotNull String description,
            @NotNull String guide,
            @NotNull @Min(1) Integer expectedRevision) {}

    public record SkillPersonalToggleRequest(
            @NotNull Boolean enabled, @NotNull @Min(1) Integer expectedRevision) {}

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
                    e.getToolCallRecordId(),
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

    // ---------------- 辅助解析 ----------------

    @SuppressWarnings("unchecked")
    public static List<SkillScriptResponse> extractScripts(Map<String, Object> manifest) {
        if (manifest == null || !(manifest.get("scripts") instanceof List<?> rawList)) {
            return List.of();
        }
        return rawList.stream()
                .filter(Map.class::isInstance)
                .map(item -> {
                    Map<String, Object> m = (Map<String, Object>) item;
                    return new SkillScriptResponse(
                            asString(m.get("path"), ""),
                            asString(m.get("label"), ""),
                            asString(m.get("purpose"), ""),
                            m.get("parameters") instanceof Map<?, ?> p
                                    ? (Map<String, Object>) p
                                    : Map.of());
                })
                .toList();
    }

    @SuppressWarnings("unchecked")
    public static List<SkillPackageResourceResponse> extractFiles(Map<String, Object> manifest) {
        if (manifest == null || !(manifest.get("files") instanceof List<?> rawList)) {
            return List.of();
        }
        return rawList.stream()
                .filter(Map.class::isInstance)
                .map(item -> {
                    Map<String, Object> m = (Map<String, Object>) item;
                    long size = m.get("size_bytes") instanceof Number n ? n.longValue() : 0L;
                    boolean text = Boolean.TRUE.equals(m.get("text"));
                    return new SkillPackageResourceResponse(
                            asString(m.get("path"), ""),
                            size,
                            asString(m.get("sha256"), ""),
                            text);
                })
                .toList();
    }

    private static String asString(Object obj, String fallback) {
        return obj instanceof String s ? s : fallback;
    }
}
