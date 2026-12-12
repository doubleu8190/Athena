package com.athena.systemprompt.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.enums.SystemPromptKind;

/**
 * 管理员系统提示词 HTTP DTO 模型。
 */
public final class SystemPromptModels {

    private SystemPromptModels() {}

    public static final int MAX_SYSTEM_PROMPT_CONTENT_CHARACTERS = 100_000;

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record SystemPromptSaveRequest(
            @NotNull(message = "system_prompt_invalid")
                    @Size(max = MAX_SYSTEM_PROMPT_CONTENT_CHARACTERS)
                    String content,
            @NotBlank(message = "system_prompt_version_invalid")
                    @Size(min = 1, max = 128)
                    String expectedCurrentVersionId) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record SystemPromptRestoreRequest(
            @NotBlank(message = "system_prompt_version_invalid")
                    @Size(min = 1, max = 128)
                    String sourceVersionId,
            @NotBlank(message = "system_prompt_version_invalid")
                    @Size(min = 1, max = 128)
                    String expectedCurrentVersionId) {}

    public record SystemPromptVersionResponse(
            String id,
            SystemPromptKind kind,
            String content,
            String createdBy,
            Instant createdAt,
            String restoredFromVersionId) {

        public static SystemPromptVersionResponse fromEntity(SystemPromptVersionEntity entity) {
            return new SystemPromptVersionResponse(
                    entity.getId(),
                    entity.getKind(),
                    entity.getContent(),
                    entity.getCreatedBy(),
                    entity.getCreatedAt(),
                    entity.getRestoredFromVersionId());
        }
    }

    public record SystemPromptVersionSummary(
            String id,
            SystemPromptKind kind,
            String createdBy,
            Instant createdAt,
            String restoredFromVersionId) {

        public static SystemPromptVersionSummary fromEntity(SystemPromptVersionEntity entity) {
            return new SystemPromptVersionSummary(
                    entity.getId(),
                    entity.getKind(),
                    entity.getCreatedBy(),
                    entity.getCreatedAt(),
                    entity.getRestoredFromVersionId());
        }
    }

    public record SystemPromptVersionListResponse(
            List<SystemPromptVersionSummary> items, int page, int pageSize, long total) {}
}
