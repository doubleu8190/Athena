package com.athena.subagent.model;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.BuiltinToolIds;
import com.athena.subagent.enums.AvailableToolSourceType;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantDto;
import com.athena.access.model.AccessModels.VisibilityGrantRequestDto;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import com.athena.subagent.entity.SubagentEntity;

/**
 * Subagent 模块领域常量与 HTTP 请求/响应 DTO 集合。
 */
public final class SubagentModels {

        private SubagentModels() {
        }

        public static final String DISPATCH_SUBAGENTS_TOOL_ID = "builtin_dispatch_subagents";
        public static final String DISPATCH_SUBAGENTS_FUNCTION_NAME = "dispatch_subagents";
        public static final Set<String> FORBIDDEN_TOOL_IDS = Set.of(DISPATCH_SUBAGENTS_TOOL_ID,
                        DISPATCH_SUBAGENTS_FUNCTION_NAME);
        public static final Set<String> RESERVED_SUBAGENT_SLUGS = Set.of("main", "default", "system", "subagent");
        public static final Pattern SUBAGENT_SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{1,62}[a-z0-9]$");

        public static final int MAX_SUBAGENT_NAME_LENGTH = 100;
        public static final int MAX_SUBAGENT_DESCRIPTION_LENGTH = 1000;
        public static final int MAX_SUBAGENT_SYSTEM_PROMPT_LENGTH = 32_000;
        public static final int MAX_SUBAGENT_ALLOWED_TOOLS = 100;
        public static final int MIN_SUBAGENT_MAX_LLM_REQUESTS = 1;
        public static final int MAX_SUBAGENT_MAX_LLM_REQUESTS = 50;
        public static final int MIN_SUBAGENT_TIMEOUT_SECONDS = 10;
        public static final int MAX_SUBAGENT_TIMEOUT_SECONDS = 1800;
        public static final int MAX_SUBAGENT_MODEL_PROFILE_ID_LENGTH = 64;
        public static final int MAX_SUBAGENT_TOOL_ID_LENGTH = 128;
        public static final int MAX_SUBAGENT_DEPTH = 4;
        public static final int MAX_SUBAGENTS_PER_ROUND = 5;
        public static final int MAX_SUBAGENTS_PER_RUN = 10;

        public static int resolveMaxSubagentDepth(com.athena.common.policy.CapabilityPolicy policy) {
                if (policy == null) {
                        return MAX_SUBAGENT_DEPTH;
                }
                if (policy.toolPolicy().deniedTools().contains(DISPATCH_SUBAGENTS_TOOL_ID)
                                || policy.toolPolicy().deniedTools().contains(DISPATCH_SUBAGENTS_FUNCTION_NAME)) {
                        return 0;
                }
                int budgetDriven = Math.max(1, policy.budget().maxSupersteps() / 8);
                return Math.min(MAX_SUBAGENT_DEPTH, budgetDriven);
        }
        public static final String ERROR_SUBAGENT_ROUND_LIMIT_EXCEEDED = "subagent_round_dispatch_limit_exceeded";
        public static final String ERROR_SUBAGENT_TOTAL_LIMIT_EXCEEDED = "subagent_total_dispatch_limit_exceeded";

        public record SubagentResponse(
                        String id,
                        String slug,
                        String name,
                        String description,
                        String systemPrompt,
                        String modelProfileId,
                        List<String> allowedToolIds,
                        boolean enabled,
                        VisibilityScope visibilityScope,
                        String ownerDepartmentId,
                        List<VisibilityGrantDto> visibilityGrants,
                        Integer maxLlmRequests,
                        Integer timeoutSeconds,
                        int version,
                        String createdBy,
                        Instant createdAt,
                        Instant updatedAt) {

                public static SubagentResponse fromEntity(
                                SubagentEntity e, List<VisibilityGrant> grants) {
                        return new SubagentResponse(
                                        e.getId(),
                                        e.getSlug(),
                                        e.getName(),
                                        e.getDescription(),
                                        e.getSystemPrompt(),
                                        e.getModelProfileId(),
                                        e.getAllowedToolIds() != null
                                                        ? e.getAllowedToolIds().stream()
                                                                        .filter(id -> !BuiltinToolIds.isDefaultSubagentTool(id))
                                                                        .toList()
                                                        : List.of(),
                                        Boolean.TRUE.equals(e.getEnabled()),
                                        e.getVisibilityScope(),
                                        e.getOwnerDepartmentId(),
                                        grants != null
                                                        ? grants.stream().map(VisibilityGrantDto::fromDomain).toList()
                                                        : List.of(),
                                        e.getMaxLlmRequests(),
                                        e.getTimeoutSeconds(),
                                        e.getVersion() != null ? e.getVersion() : 1,
                                        e.getCreatedBy(),
                                        e.getCreatedAt(),
                                        e.getUpdatedAt());
                }
        }

        public record SubagentListResponse(
                        List<SubagentResponse> items, long total, int offset, int limit) {
        }

        public record SubagentCreateRequest(
                        @NotNull String slug,
                        @NotNull String name,
                        @NotNull String description,
                        @NotNull String systemPrompt,
                        String modelProfileId,
                        List<String> allowedToolIds,
                        Boolean enabled,
                        Integer maxLlmRequests,
                        Integer timeoutSeconds,
                        VisibilityScope visibilityScope,
                        String ownerDepartmentId,
                        List<VisibilityGrantRequestDto> visibilityGrants) {
        }

        public record SubagentUpdateRequest(
                        @NotNull Integer version,
                        String slug,
                        String name,
                        String description,
                        String systemPrompt,
                        String modelProfileId,
                        List<String> allowedToolIds,
                        Integer maxLlmRequests,
                        Integer timeoutSeconds,
                        VisibilityScope visibilityScope,
                        String ownerDepartmentId,
                        List<VisibilityGrantRequestDto> visibilityGrants) {
        }

        public record SubagentEnabledRequest(@NotNull Boolean enabled) {
        }

        public record AvailableToolItemResponse(
                        String toolId,
                        String name,
                        String description,
                        AvailableToolSourceType sourceType,
                        boolean requiresApproval,
                        String serverId,
                        String serverName) {
        }

        public record AvailableToolGroupResponse(
                        String groupKey, String label, List<AvailableToolItemResponse> items) {
        }

        public record SubagentAvailableToolsResponse(List<AvailableToolGroupResponse> groups) {
        }
}
